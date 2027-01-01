// #229 CR-001 I-3: runs scripts/seed_demo.py against the fresh E2E stack and checks the result
// through the API and the browser (docs/06-变更/CR-001-演示数据.md §4.4 item 2, §4.7).
//
// Exception to the e2e README "random suffix" rule: the script builds a FIXED manifest, so this spec
// must run on a stack that has no demo content yet. It lives in its own Playwright project
// `seed-demo` (after `chromium`, before `rate-limit`) and is ignored by `chromium`; otherwise the
// first run would find everything "already done" and the create path would go untested.
// The tests share state and run in order: dry-run → first run → data → browser → re-run → re-create
// → purge (#228: list only → delete → seed again; the stack ends with the full demo content).
// #680 adds the four typical reports T1～T4, with the same numbers as the contract samples. It also changes the SQL of
// a demo dataset and a demo datasource: nothing new may be built on those.
import { expect, test } from '@playwright/test'
import { Api, seedUser } from '../support/api'
import type { ChartDto, DatasetDto, QueryResultDto } from '../support/chart'
import { chartDataPath, dashboardCard, EAST, type DashboardDto } from '../support/dashboard'
import { getDatasource, waitForSyncSettled } from '../support/datasource'
import { EXPECTED, samplePg, uniq } from '../support/env'
import type { ReportDto, ReportResultDto, ReportTemplateDetailDto } from '../support/report'
import {
  expectedT1, expectedT2, readT1, readT2, renderReport, reportSample, reportTemplate, resultTable,
} from '../support/reportCases'
import { openReportView } from '../support/reportDesigner'
import { expectedT3, expectedT4, readT3, readT4 } from '../support/reportFormulas'
import {
  DEMO_PASSWORD, describeRun, KIND, killSeedDemo, loadManifest, resolveCols, resolveTemplate, runSeedDemo, SECRETS,
  SEED_TEST_TIMEOUT_MS, type Kind, type Manifest, type Owner, type SeedRun,
} from '../support/seed-demo'
import { uiLogin } from '../support/ui'
import { share } from '../support/visibility'
import { expectCannotRead, expectHiddenInUi, reportResource, searchList } from '../support/visibilityCases'

test.describe.configure({ mode: 'serial' })

const M: Manifest = loadManifest()
const SO = EXPECTED.sales_orders

/** Every manifest item as `{ key, kind, name }`, in manifest order (40 items). */
const ITEMS: { key: string; kind: Kind; name: string }[] = [
  ...M.users.map((u) => ({ key: u.key, kind: 'user' as const, name: u.username })),
  ...M.datasources.map((d) => ({ key: d.key, kind: 'datasource' as const, name: d.name })),
  ...M.datasets.map((d) => ({ key: d.key, kind: 'dataset' as const, name: d.name })),
  ...M.charts.map((c) => ({ key: c.key, kind: 'chart' as const, name: c.name })),
  ...M.dashboards.map((d) => ({ key: d.key, kind: 'dashboard' as const, name: d.name })),
  ...M.reports.map((r) => ({ key: r.key, kind: 'report' as const, name: r.name })),
]
const PATH: Record<Kind, string> = {
  user: '/api/users',
  datasource: '/api/datasources',
  dataset: '/api/datasets',
  chart: '/api/charts',
  dashboard: '/api/dashboards',
  report: '/api/reports',
}

/**
 * Size of the demo content as CR-001 §2 (section titles §2.2–§2.6) and §7.5 specify it, kept here as an
 * anchor independent of the script: a manifest or a run that drops an item must fail this spec.
 */
const CR_COUNTS: Record<Kind, number> = { user: 4, datasource: 2, dataset: 5, chart: 22, dashboard: 3, report: 4 }
const CR_FILTERS = 9
const keys = (prefix: string, n: number, pad = 1) =>
  Array.from({ length: n }, (_, i) => `${prefix}${String(i + 1).padStart(pad, '0')}`)
const CR_KEYS: Record<Kind, string[]> = {
  user: keys('U', 4), datasource: keys('S', 2), dataset: keys('D', 5), chart: keys('C', 22, 2), dashboard: keys('DB', 3),
  report: keys('R', 4),
}
const CR_TOTAL = Object.values(CR_COUNTS).reduce((a, b) => a + b, 0)
/** Name prefixes of the demo content (CR-001 §2.1); E2E specs other than this one never use them. */
const DEMO_USER_PREFIX = 'demo-'
const DEMO_PREFIX = '演示-'

/** Manifest key → resource ID, filled by the first real run. */
const ids: Record<string, number> = {}

let admin: Api
let adminId: number
let editorId: number

test.beforeAll(async () => {
  admin = await Api.admin()
  const me = await admin.get('/api/auth/me')
  expect(me.status()).toBe(200)
  adminId = ((await me.json()) as { id: number }).id
})

test.afterEach(() => {
  killSeedDemo()
})

test.afterAll(async () => {
  killSeedDemo()
  await admin?.dispose()
})

// ---------- helpers ----------

interface Page_<T> {
  items: T[]
  total: number
}

async function getJson<T>(api: Api, path: string): Promise<T> {
  const res = await api.get(path)
  expect(res.status(), `GET ${path}: ${await res.text()}`).toBe(200)
  return (await res.json()) as T
}

/** Items of `path?q=term` (one page of 100; the demo content has at most 22 of a kind). */
async function search<T extends Record<string, unknown>>(path: string, term: string): Promise<T[]> {
  const page = await getJson<Page_<T>>(admin, `${path}?q=${encodeURIComponent(term)}&size=100&page=1`)
  expect(page.total, `${path}?q=${term}: more than one page`).toBeLessThanOrEqual(100)
  return page.items
}

/** The single resource of a kind with this exact name and owner (the script's lookup rule, checked independently). */
async function findOne<T extends Record<string, unknown>>(kind: Kind, name: string, owner?: Owner): Promise<T> {
  const items = await search<T>(PATH[kind], name)
  const matches = items.filter((i) =>
    kind === 'user'
      ? String(i.username).toLowerCase() === name.toLowerCase()
      : i.name === name && (owner === undefined || i.ownerId === (owner === 'A' ? adminId : editorId)))
  expect(matches, `${KIND[kind]} ${name}: exactly one`).toHaveLength(1)
  return matches[0]
}

/** Totals of every resource list (all owners), to prove a run wrote nothing. */
async function totals(): Promise<Record<Kind, number>> {
  const out = {} as Record<Kind, number>
  for (const kind of Object.keys(PATH) as Kind[]) {
    out[kind] = (await getJson<Page_<unknown>>(admin, `${PATH[kind]}?size=1&page=1`)).total
  }
  return out
}

/** Resources on the stack named like demo content, per kind (independent of the manifest). */
async function demoResources(): Promise<Record<Kind, Record<string, unknown>[]>> {
  const out = {} as Record<Kind, Record<string, unknown>[]>
  for (const kind of Object.keys(PATH) as Kind[]) {
    const prefix = kind === 'user' ? DEMO_USER_PREFIX : DEMO_PREFIX
    const field = kind === 'user' ? 'username' : 'name'
    out[kind] = (await search<Record<string, unknown>>(PATH[kind], prefix))
      .filter((i) => String(i[field]).toLowerCase().startsWith(prefix))
  }
  return out
}

/** version / updatedAt (and the sync state of datasources) of every demo resource. */
async function snapshot(items = ITEMS): Promise<Record<string, unknown>> {
  const out: Record<string, unknown> = {}
  for (const item of items) {
    const body = await getJson<Record<string, unknown>>(admin, `${PATH[item.kind]}/${ids[item.key]}`)
    out[item.key] = { version: body.version, updatedAt: body.updatedAt, sync: body.sync }
  }
  return out
}

/** US-95: a demo datasource is for the two demo editors, not for all of them. */
async function expectGrantedToDemoEditors(id: number): Promise<void> {
  const access = await getJson<{ accessMode: string; grants: { username: string }[] }>(admin, `${PATH.datasource}/${id}/access`)
  expect({ mode: access.accessMode, users: access.grants.map((g) => g.username) })
    .toEqual({ mode: 'GRANTED', users: ['demo-editor', 'demo-editor2'] })
}

/** The colours and weight that each cell of a result has, by `row:column`; `{}` = none. */
function looks(result: ReportResultDto): Map<string, { color?: string; backgroundColor?: string; bold?: boolean }> {
  type Style = { color?: string; backgroundColor?: string; bold?: boolean }
  return new Map(result.cells.map((c) => {
    const { color, backgroundColor, bold } = (result.styles as Style[])[c.style]
    return [`${c.row}:${c.column}`, JSON.parse(JSON.stringify({ color, backgroundColor, bold })) as Style]
  }))
}

/** Exit code, one output line per manifest item with the given status, and no secret in the output. */
function expectRun(run: SeedRun, code: number, statusOf: (key: string) => string): void {
  // First, and without the output in the message: a leaked password must not end up in the report.
  for (const secret of SECRETS) {
    expect(run.stdout.includes(secret) || run.stderr.includes(secret), 'a password appears in the output').toBe(false)
  }
  const context = describeRun(run)
  expect(run.code, context).toBe(code)
  expect(
    run.lines.map((l) => `[${l.status}] ${l.kind} ${l.name}`),
    context,
  ).toEqual(expect.arrayContaining(ITEMS.map((i) => `[${statusOf(i.key)}] ${KIND[i.kind]} ${i.name}`)))
  expect(run.lines, context).toHaveLength(CR_TOTAL)
}

const amount = (v: unknown) => Number(v)
/** Rows `[key, measure]` as sorted `key → number` pairs, for order-independent comparison. */
const pairs = (rows: unknown[][]) =>
  rows.map(([k, v]) => [k === null ? null : String(k), amount(v)] as const)
    .sort((a, b) => String(a[0]).localeCompare(String(b[0])))
const expectedPairs = <T extends Record<string, unknown>>(rows: T[], key: keyof T) =>
  rows.map((r) => [r[key] === null ? null : String(r[key]), amount(r.amount)] as const)
    .sort((a, b) => String(a[0]).localeCompare(String(b[0])))

// ---------- tests ----------

test('#229 CR-001 §2、§7.5 脚本清单的规模与 CR 一致：4 用户、2 数据源、5 数据集、22 图表、3 仪表盘、9 筛选器、4 报表', () => {
  const count = (kind: Kind) => ITEMS.filter((i) => i.kind === kind).length
  expect(Object.fromEntries((Object.keys(CR_COUNTS) as Kind[]).map((k) => [k, count(k)]))).toEqual(CR_COUNTS)
  for (const kind of Object.keys(CR_KEYS) as Kind[]) {
    expect(ITEMS.filter((i) => i.kind === kind).map((i) => i.key).sort(), `${KIND[kind]} keys`)
      .toEqual([...CR_KEYS[kind]].sort())
  }
  expect(M.dashboards.reduce((n, d) => n + d.filters.length, 0), 'filters').toBe(CR_FILTERS)
})

test('#229 CR-001 §4.7-4 --dry-run 在没有演示数据的环境上只预检：退出码 0，40 项"将新建"，各资源数量不变', async () => {
  test.setTimeout(SEED_TEST_TIMEOUT_MS)
  // Precondition of the fixed-name exception: no demo-named resource of any kind exists yet.
  const existing = Object.fromEntries(Object.entries(await demoResources())
    .map(([kind, items]) => [kind, items.map((i) => i.username ?? i.name)]))
  expect(existing, 'seed-demo 用固定名称，只能在刚重置的 E2E 环境上跑（npm test 会先重置）')
    .toEqual({ user: [], datasource: [], dataset: [], chart: [], dashboard: [], report: [] })

  const before = await totals()
  const run = await runSeedDemo(['--dry-run'])
  expectRun(run, 0, () => '将新建')
  expect(run.stdout).toContain('（--dry-run，未写入）')
  expect(await totals()).toEqual(before)
})

test('#229 CR-001 §4.7-1 首次运行：退出码 0，清单 40 项全部新建并满足完成判据', async () => {
  test.setTimeout(SEED_TEST_TIMEOUT_MS)
  const run = await runSeedDemo()
  expectRun(run, 0, () => '新建')

  // What is on the stack now, counted by name prefix only: the anchor for "every §2 item was created".
  const created = await demoResources()
  expect(Object.fromEntries(Object.entries(created).map(([k, v]) => [k, v.length])), 'demo resources on the stack')
    .toEqual(CR_COUNTS)

  // Users: U4 is disabled right after creation.
  for (const u of M.users) {
    const user = await findOne<Record<string, unknown>>('user', u.username)
    expect(user, u.username).toMatchObject({ displayName: u.displayName, role: u.role, enabled: u.enabled })
    ids[u.key] = user.id as number
  }
  editorId = ids[M.users.find((u) => u.username === M.editorUsername)!.key]

  // Datasources: connection as listed, metadata sync succeeded.
  for (const d of M.datasources) {
    const ds = await findOne<Record<string, unknown>>('datasource', d.name, 'A')
    ids[d.key] = ds.id as number
    const detail = await getDatasource(admin, ids[d.key])
    const { key: _k, name: _n, ...conn } = d
    expect(detail, d.name).toMatchObject(conn)
    expect(detail.sync.status, `${d.name}: sync`).toBe('SUCCEEDED')
    await expectGrantedToDemoEditors(ids[d.key])
  }

  // Datasets: source, owner, field edits of D1 / D2, SQL columns.
  const fieldIds: Record<string, Record<string, number>> = {}
  for (const d of M.datasets) {
    const found = await findOne<Record<string, unknown>>('dataset', d.name, d.owner)
    ids[d.key] = found.id as number
    const detail = await getJson<DatasetDto>(admin, `${PATH.dataset}/${ids[d.key]}`)
    expect(detail, d.name).toMatchObject({ kind: d.kind, datasourceId: ids[d.datasource], description: d.description })
    if (d.kind === 'TABLE') expect(detail.source, d.name).toEqual({ schema: d.schema, table: d.table })
    if (d.columns) expect(detail.fields.map((f) => f.columnName).sort(), d.name).toEqual([...d.columns].sort())
    for (const [column, edit] of Object.entries(d.fieldEdits ?? {})) {
      expect(detail.fields.find((f) => f.columnName === column), `${d.name}.${column}`).toMatchObject(edit)
    }
    fieldIds[d.key] = Object.fromEntries(detail.fields.map((f) => [f.columnName, f.id]))
  }

  // Charts: open to every user, owner, dataset and the full spec with field IDs resolved.
  for (const c of M.charts) {
    const found = await findOne<Record<string, unknown>>('chart', c.name, c.owner)
    ids[c.key] = found.id as number
    const detail = await getJson<ChartDto>(admin, `${PATH.chart}/${ids[c.key]}`)
    const datasetId = ids[c.dataset]
    expect(detail, c.name).toMatchObject({ chartType: c.type, datasetId, description: c.description, visibility: 'ALL_USERS' })
    expect(detail.spec, `${c.name}: spec`).toMatchObject({
      specVersion: 1, chartType: c.type, datasetId, ...(resolveCols(c.spec, fieldIds[c.dataset]) as object),
    })
  }

  // Dashboards: open to every user, layout and global filters with IDs resolved.
  let filterCount = 0
  for (const d of M.dashboards) {
    const found = await findOne<Record<string, unknown>>('dashboard', d.name, d.owner)
    ids[d.key] = found.id as number
    const detail = await getJson<DashboardDto>(admin, `${PATH.dashboard}/${ids[d.key]}`)
    expect(detail, d.name).toMatchObject({ description: d.description, visibility: 'ALL_USERS' })
    expect(detail.layout, `${d.name}: layout`).toHaveLength(d.layout.length)
    expect(detail.layout, `${d.name}: layout`).toEqual(expect.arrayContaining(
      d.layout.map((l) => ({ chartId: ids[l.chart], x: l.x, y: l.y, w: l.w, h: l.h, crossFilter: null }))))
    filterCount += detail.filters.length
    expect(detail.filters, `${d.name}: filters`).toEqual(d.filters.map((f) => ({
      id: f.id, name: f.name, type: f.type, datasetId: ids[f.dataset], fieldId: fieldIds[f.dataset][f.column],
      multiple: f.multiple, excludedChartIds: f.excluded.map((k) => ids[k]), defaultValues: f.defaultValues,
    })))
  }

  expect(filterCount, 'global filters on the demo dashboards').toBe(CR_FILTERS)

  // Reports: owner, the template with the IDs resolved, and who may see them.
  for (const r of M.reports) {
    const found = await findOne<Record<string, unknown>>('report', r.name, r.owner)
    ids[r.key] = found.id as number
    const visibility = r.visibleTo.length > 0 ? 'SPECIFIC_USERS' : 'ALL_USERS'
    expect(await getJson(admin, `${PATH.report}/${ids[r.key]}`), r.name).toMatchObject({ description: r.description, visibility })
    const settings = await getJson<{ users: { userId: number }[] }>(admin, `${PATH.report}/${ids[r.key]}/visibility`)
    expect(settings.users.map((u) => u.userId), `${r.name}: users`).toEqual(r.visibleTo.map((key) => ids[key]))
    expect(await reportTemplate(admin, ids[r.key]), `${r.name}: template`)
      .toMatchObject(resolveTemplate(r.template, fieldIds, ids) as Record<string, unknown>)
  }

  // The IDs the script printed are the ones found above.
  for (const item of ITEMS) {
    const line = run.lines.find((l) => l.kind === KIND[item.kind] && l.name === item.name)
    expect(line?.id, `${item.name}: printed ID`).toBe(ids[item.key])
  }
})

test('#229 CR-001 §4.7-5 22 张图表取数都是 200，关键图表的数值与 expected.json 一致', async () => {
  const data: Record<string, QueryResultDto> = {}
  for (const key of CR_KEYS.chart) {
    expect(ids[key], `${key}: created`).toBeDefined()
    data[key] = await getJson<QueryResultDto>(admin, `${PATH.chart}/${ids[key]}/data`)
  }
  const y2025 = SO.by_year.find((r) => r.year === '2025-01-01')!
  const single = (key: string) => {
    expect(data[key].rows, `${key}: one row`).toHaveLength(1)
    return amount(data[key].rows[0][0])
  }

  expect(single('C01'), 'C01 = by_year 2025').toBe(amount(y2025.amount))
  expect(single('C18'), 'C18 (MySQL) = by_year 2025').toBe(amount(y2025.amount))
  expect(pairs(data.C03.rows), 'C03 = by_region').toEqual(expectedPairs(SO.by_region, 'region'))
  expect(pairs(data.C05.rows), 'C05 = by_channel').toEqual(expectedPairs(SO.by_channel, 'channel'))
  // C04 is a time axis: in time order, not only the same set.
  expect(data.C04.rows.map(([m, v]) => [m, amount(v)]), 'C04 = by_month')
    .toEqual(SO.by_month.map((r) => [r.month, amount(r.amount)]))
  expect(pairs(data.C19.rows), 'C19 = paid_at.by_month UTC').toEqual(expectedPairs(SO.paid_at.by_month.UTC, 'month'))
  expect(pairs(data.C20.rows), 'C20 = paid_at.by_month Asia/Shanghai')
    .toEqual(expectedPairs(SO.paid_at.by_month['Asia/Shanghai'], 'month'))
  expect(single('C21'), 'C21 = null_counts.paid_at').toBe(SO.null_counts.paid_at)
  expect(data.C22.rows.map((r) => r[1]), 'C22: only 「50% 折扣券」').toEqual(['50% 折扣券'])

  // DB1 global filter "区域" = 华东 → C03 keeps only the 华东 row.
  const db1 = M.dashboards.find((d) => d.key === 'DB1')!
  const regionFilter = db1.filters.find((f) => f.column === 'region' && !f.multiple)!
  const res = await admin.post(chartDataPath(ids.DB1, ids.C03), {
    filterValues: [{ filterId: regionFilter.id, values: [EAST] }],
  })
  expect(res.status(), await res.text()).toBe(200)
  const east = (await res.json()) as QueryResultDto
  expect(pairs(east.rows), 'DB1 华东 → C03').toEqual(expectedPairs(SO.by_region.filter((r) => r.region === EAST), 'region'))
})

test('#229 CR-001 §4.7-5 以 demo-viewer 打开 3 个仪表盘，所有图表 data-render-state=ready', async ({ page }) => {
  test.setTimeout(180_000)
  const viewer = M.users.find((u) => u.role === 'VIEWER' && u.enabled)!
  await uiLogin(page, viewer.username, DEMO_PASSWORD)
  expect(M.dashboards).toHaveLength(CR_COUNTS.dashboard)
  for (const d of M.dashboards) {
    await page.goto(`/dashboards/${ids[d.key]}`)
    await expect(page.locator('[data-test^="dashboard-chart-card-"]'), d.name).toHaveCount(d.layout.length)
    for (const item of d.layout) {
      await expect(
        dashboardCard(page, ids[item.chart]).getByTestId('chart-container'),
        `${d.name} / ${M.charts.find((c) => c.key === item.chart)!.name}`,
      ).toHaveAttribute('data-render-state', 'ready')
    }
  }
})

test('#680 四张演示报表的数值与三库核对过的样例一致，条件格式按各格的值生效', async () => {
  const viewer = await Api.login(M.users.find((u) => u.key === 'U3')!.username, DEMO_PASSWORD)
  const results: Record<string, ReportResultDto> = {}
  for (const r of M.reports) {
    results[r.key] = await renderReport(viewer, ids[r.key])
    const { rowCount, columnCount } = reportSample(`valid/${r.sample}`).expect
    expect(results[r.key], r.name).toMatchObject({ rowCount, columnCount, notices: [] })
  }
  await viewer.dispose()
  const { R1, R2, R3, R4 } = results
  const t1 = readT1(resultTable(R1), '华东 2026-06 订单明细')
  const t2 = readT2(resultTable(R2), '各区域、城市分季度销售额')
  // The title is merged here, unlike in the sample.
  const t3 = readT3(resultTable({ ...R3, cells: R3.cells.map((c) => (c.row === 1 ? { ...c, columnSpan: 1 } : c)) }), '区域经营对比')
  const t4 = readT4(resultTable(R4))
  expect(t1, 'T1').toEqual(expectedT1(EAST, '2026-06'))
  // The API gives the first day of a quarter; the page writes it as 2024 Q3.
  const quarter = (day: string) => `${day.slice(0, 4)} Q${(Number(day.slice(5, 7)) + 2) / 3}`
  expect({ ...t2, quarters: t2.quarters.map(quarter) }, 'T2').toEqual(expectedT2())
  expect(t3, 'T3').toEqual(expectedT3('2026-06'))
  expect(t4, 'T4').toEqual(expectedT4(2026))
  // The numbers written in the samples themselves (checked on PostgreSQL, MySQL and MariaDB).
  expect([t1.amount, t2.total.at(-1)]).toEqual(['103974.7', '7802233.5'])
  expect(t3.regions[EAST]).toEqual(['王 经理', '103974.7', '80159.9', '0.29709119', '0.31140247', '12'])
  expect([t4.amount, t4.orders, t4.categories['外设']]).toEqual(['1921784.6', '2732', ['1474558.5', '0.76728604']])

  const red = { color: '#C00000' }
  const green = { backgroundColor: '#C6EFCE' }
  const seen = new Set<string>()
  const check = (result: ReportResultDto, row: number, column: number, wanted: object) => {
    expect(looks(result).get(`${row}:${column}`), `row ${row}, column ${column}`).toEqual(wanted)
    seen.add(JSON.stringify(wanted))
  }
  // T2: every city in every quarter by its own value; subtotals have no condition.
  const t2Rows = resultTable(R2).matrix
  for (let row = 3; row < R2.rowCount; row++) {
    for (let column = 3; column < R2.columnCount; column++) {
      const value = t2Rows[row - 1][column - 1]!
      if (t2Rows[row - 1][1] === '小计') check(R2, row, column, { bold: true, backgroundColor: '#F2F2F2' })
      else check(R2, row, column, value !== '' && Number(value) >= 100_000 ? green : value !== '' && Number(value) < 30_000 ? red : {})
    }
  }
  expect([...seen].sort(), 'T2 shows both conditions and cells without').toEqual(
    [green, red, {}, { bold: true, backgroundColor: '#F2F2F2' }].map((s) => JSON.stringify(s)).sort())
  // T3: 华东 +29.7%, 华中 −25.2%, 华南 +0.1% and without a manager, all regions +1.6%.
  const t3Row = (region: string) => resultTable(R3).matrix.findIndex((line) => line[0] === region) + 1
  check(R3, t3Row(EAST), 5, green)
  check(R3, t3Row('华中'), 5, { ...red, bold: true })
  check(R3, t3Row('华南'), 5, {})
  check(R3, t3Row('合计'), 5, { bold: true, backgroundColor: '#F2F2F2' })
  check(R3, t3Row('华南'), 2, { backgroundColor: '#FFEB9C' })
  check(R3, t3Row(EAST), 2, {})
  // T4: January has no month before it, April fell, June rose.
  check(R4, 3, 3, {})
  check(R4, 6, 3, { ...red, bold: true })
  check(R4, 8, 3, {})
})

test('#680 以 demo-viewer 打开 4 张报表都能显示；指定给它的那张，另一名编辑者看不到', async ({ page, browser }) => {
  const restricted = M.reports.filter((r) => r.visibleTo.length > 0)
  expect(restricted.map((r) => r.visibleTo), 'one report, for demo-viewer only').toEqual([['U3']])
  const report = reportResource({ id: ids[restricted[0].key], name: restricted[0].name })
  const [viewer, other] = ['U3', 'U2'].map((key) => M.users.find((u) => u.key === key)!)

  await uiLogin(page, viewer.username, DEMO_PASSWORD)
  for (const r of M.reports) {
    const body = await openReportView(page, ids[r.key])
    await expect(page.locator('[data-test="title"]')).toContainText(r.name)
    await expect(body.locator('tbody > tr'), r.name).toHaveCount(reportSample(`valid/${r.sample}`).expect.rowCount!)
  }
  // The last one is T4: April fell by 20.0%.
  const april = page.locator('[data-testid="report-table"] td[data-row="6"][data-col="3"]')
  await expect(april).toHaveText('-20.0%')
  await expect(april).toHaveCSS('color', 'rgb(192, 0, 0)')
  await expect(april).toHaveCSS('font-weight', '700')

  await expect(await searchList(page, report), 'in the list of demo-viewer').toHaveCount(1)

  const otherApi = await Api.login(other.username, DEMO_PASSWORD)
  await expectCannotRead(other.username, otherApi, report)
  const context = await browser.newContext()
  const otherPage = await context.newPage()
  await uiLogin(otherPage, other.username, DEMO_PASSWORD)
  await expectHiddenInUi(otherPage, report)
  await openReportView(otherPage, ids.R1)
  await context.close()
  await otherApi.dispose()
})

test('#229 CR-001 §4.7-2 再运行一次：退出码 0，40 项"已做完"，没有任何写入', async () => {
  test.setTimeout(SEED_TEST_TIMEOUT_MS)
  const beforeTotals = await totals()
  const before = await snapshot()
  const run = await runSeedDemo()
  expectRun(run, 0, () => '已做完')
  expect(await totals()).toEqual(beforeTotals)
  expect(await snapshot()).toEqual(before)
})

test('#645 已有的演示图表和仪表盘被收紧后重跑（含 --dry-run）：只报告偏离清单，不改回公开，没有任何写入，退出码 1', async () => {
  test.setTimeout(SEED_TEST_TIMEOUT_MS)
  const restricted = [['charts', 'C01'], ['dashboards', 'DB1']] as const
  for (const [kind, key] of restricted) await share(admin, kind, ids[key], 'SPECIFIC_USERS', [])
  const beforeTotals = await totals()
  const before = await snapshot()

  for (const args of [['--dry-run'], []]) {
    const run = await runSeedDemo(args)
    expectRun(run, 1, (key) => (restricted.some(([, k]) => k === key) ? '偏离清单' : '已做完'))
    expect(await totals(), args.join(' ')).toEqual(beforeTotals)
    expect(await snapshot(), args.join(' ')).toEqual(before)
    for (const [kind, key] of restricted) {
      expect(await getJson(admin, `/api/${kind}/${ids[key]}/visibility`), key).toMatchObject({ visibility: 'SPECIFIC_USERS', users: [] })
    }
  }
  for (const [kind, key] of restricted) await share(admin, kind, ids[key], 'ALL_USERS', [])
})

test('#680 演示报表被改内容、收紧、取消发布、放开后重跑（含 --dry-run）：不覆盖、不公开，只报告可见范围的偏离，没有任何写入', async () => {
  test.setTimeout(SEED_TEST_TIMEOUT_MS)
  const path = `${PATH.report}/${ids.R1}`
  const { name, version, template } = await getJson<ReportTemplateDetailDto>(admin, `${path}/template`)
  template.cells.find((c) => c.id === 'c-a5')!.content = { type: 'TEXT', text: '改过的总计' }
  const edited = await admin.put(path, { name, description: '改过的说明', version, template })
  expect(edited.status(), await edited.text()).toBe(200)
  await share(admin, 'reports', ids.R2, 'SPECIFIC_USERS', [])
  await share(admin, 'reports', ids.R3, 'UNPUBLISHED', [])
  await share(admin, 'reports', ids.R4, 'ALL_USERS', [])

  const reports = () => Promise.all(M.reports.flatMap((r) => ['', '/template', '/visibility']
    .map((part) => getJson(admin, `${PATH.report}/${ids[r.key]}${part}`))))
  const before = { totals: await totals(), all: await snapshot(), reports: await reports() }
  for (const args of [['--dry-run'], []]) {
    const run = await runSeedDemo(args)
    expectRun(run, 1, (key) => (['R2', 'R3', 'R4'].includes(key) ? '偏离清单' : '已做完'))
    for (const actual of ['指定用户', '未发布', '所有登录用户']) expect(run.stdout).toContain(`可见范围是“${actual}”，清单为`)
    expect({ totals: await totals(), all: await snapshot(), reports: await reports() }, args.join(' ')).toEqual(before)
  }
})

test('#680 在只有旧演示数据（没有报表）的环境上再跑：只补建 4 张报表，原有资源没有变化', async () => {
  test.setTimeout(SEED_TEST_TIMEOUT_MS)
  for (const r of M.reports) expect((await admin.delete(`${PATH.report}/${ids[r.key]}`)).status(), r.name).toBe(204)
  const older = ITEMS.filter((i) => i.kind !== 'report')
  const beforeTotals = await totals()
  const before = await snapshot(older)
  const statusOf = (created: string) => (key: string) => (M.reports.some((r) => r.key === key) ? created : '已做完')

  const dry = await runSeedDemo(['--dry-run'])
  expectRun(dry, 0, statusOf('将新建'))
  expect(dry.stdout.match(/模板预检通过/g)).toHaveLength(CR_COUNTS.report)
  expect(await totals()).toEqual(beforeTotals)

  expectRun(await runSeedDemo(), 0, statusOf('新建'))
  expect(await totals()).toEqual({ ...beforeTotals, report: beforeTotals.report + CR_COUNTS.report })
  expect(await snapshot(older)).toEqual(before)
  for (const r of M.reports) {
    const report = await findOne<ReportDto & Record<string, unknown>>('report', r.name, r.owner)
    expect(report.id, `${r.name} is a new report`).not.toBe(ids[r.key])
    expect(report.visibility, r.name).toBe(r.visibleTo.length > 0 ? 'SPECIFIC_USERS' : 'ALL_USERS')
    ids[r.key] = report.id
  }
})

test('#680 演示数据集的 SQL、演示数据源被改过后再跑（含 --dry-run）：报偏离清单，不在它上面新建图表、仪表盘和报表，改回后补建', async () => {
  test.setTimeout(2 * SEED_TEST_TIMEOUT_MS)
  const kindOf = (key: string) => ITEMS.find((i) => i.key === key)!.kind
  const nameOf = (key: string) => ITEMS.find((i) => i.key === key)!.name
  const remove = async (...removed: string[]) => {
    for (const key of removed) expect((await admin.delete(`${PATH[kindOf(key)]}/${ids[key]}`)).status(), key).toBe(204)
  }
  const saveSql = async (sql: string) => {
    const { version } = await getJson<DatasetDto>(admin, `${PATH.dataset}/${ids.D4}`)
    const res = await admin.put(`${PATH.dataset}/${ids.D4}/sql`, { sql, version })
    expect(res.status(), await res.text()).toBe(200)
  }
  const saveTimezone = async (timezone: string) => {
    const { name, type, host, port, database, username, description, version } = await getDatasource(admin, ids.S1)
    const res = await admin.put(`${PATH.datasource}/${ids.S1}`, { name, type, host, port, database, username, description, version, timezone })
    expect(res.status(), await res.text()).toBe(200)
  }
  const viewer = M.users.find((u) => u.role === 'VIEWER' && u.enabled)!
  const viewerApi = await Api.login(viewer.username, DEMO_PASSWORD)
  const reportsOfViewer = async () =>
    (await getJson<Page_<{ name: string }>>(viewerApi, `${PATH.report}?q=${encodeURIComponent(DEMO_PREFIX)}&size=100&page=1`))
      .items.map((r) => r.name).sort()

  /**
   * --dry-run, then the real run. Both skip `skipped` for the same reason; only the real one creates `created`. The
   * rest stays exactly as it is, and the IDs of what is new are kept.
   */
  const rerun = async (skipped: string[], created: string[], deviated: string[], reason: string) => {
    const existing = ITEMS.filter((i) => !skipped.includes(i.key) && !created.includes(i.key))
    const beforeTotals = await totals()
    const before = await snapshot(existing)
    for (const [args, made] of [[['--dry-run'], '将新建'], [[], '新建']] as const) {
      const run = await runSeedDemo([...args])
      expectRun(run, 1, (key) => (skipped.includes(key) ? '跳过：依赖失败'
        : created.includes(key) ? made : deviated.includes(key) ? '偏离清单' : '已做完'))
      expect(run.stdout.split(`    - ${reason}。不在它上面新建`), describeRun(run)).toHaveLength(skipped.length + 1)
      expect(await snapshot(existing), describeRun(run)).toEqual(before)
      if (args.length > 0) expect(await totals()).toEqual(beforeTotals)
    }
    for (const key of skipped) {
      expect((await search(PATH[kindOf(key)], nameOf(key))).filter((i) => i.name === nameOf(key)), key).toEqual([])
    }
    const added = (kind: Kind) => created.filter((key) => kindOf(key) === kind).length
    expect(await totals()).toEqual(Object.fromEntries(
      Object.entries(beforeTotals).map(([kind, n]) => [kind, n + added(kind as Kind)])))
    for (const key of created) ids[key] = (await findOne<{ id: number }>(kindOf(key), nameOf(key))).id
  }

  // The SQL gives something else under the same column name, and its only chart is closed: not for everybody any more.
  const original = M.datasets.find((d) => d.key === 'D4')!.sql!
  expect(original).toContain('r.manager,')
  await saveSql(original.replace('r.manager,', "'内部编号 ' || r.region_code AS manager,"))
  await share(admin, 'charts', ids.C16, 'SPECIFIC_USERS', [])
  await remove('R1', 'R2', 'R3', 'R4', 'DB1', 'DB3', 'C21')
  await rerun(['R3', 'DB1'], ['R1', 'R2', 'R4', 'DB3', 'C21'], ['D4', 'C16'], `数据集“${nameOf('D4')}”读的数据偏离清单`)
  expect((await viewerApi.get(`${PATH.chart}/${ids.C16}/data`)).status(), nameOf('C16')).toBe(403)
  expect(await reportsOfViewer()).toEqual(['R1', 'R2', 'R4'].map(nameOf).sort())

  // The datasource is another one now (the time zone stands for its target): nothing at all is built on it.
  await saveSql(original)
  await share(admin, 'charts', ids.C16, 'ALL_USERS', [])
  await saveTimezone('Asia/Tokyo')
  await remove('R1', 'R2', 'R4', 'DB3', 'C21')
  await rerun(['R1', 'R2', 'R3', 'R4', 'DB1', 'DB3', 'C21'], [], ['S1'], `数据源“${nameOf('S1')}”偏离清单`)
  expect(await reportsOfViewer()).toEqual([])

  // Put right; blanks, a semicolon and other line ends are evened out by the server and are no deviation.
  await saveTimezone('UTC')
  await saveSql(`\n  ${original} ;\n`)
  const missing = ['R1', 'R2', 'R3', 'R4', 'DB1', 'DB3', 'C21']
  expectRun(await runSeedDemo(), 0, (key) => (missing.includes(key) ? '新建' : '已做完'))
  for (const key of missing) ids[key] = (await findOne<{ id: number }>(kindOf(key), nameOf(key))).id
  expect(await reportsOfViewer()).toEqual(M.reports.map((r) => r.name).sort())
  await viewerApi.dispose()
})

test('#229 CR-001 §4.7-6 删除 C21 后重跑：只补建 C21，退出码 0', async () => {
  test.setTimeout(SEED_TEST_TIMEOUT_MS)
  const c21 = M.charts.find((c) => c.key === 'C21')!
  const del = await admin.delete(`${PATH.chart}/${ids.C21}`)
  expect(del.status(), await del.text()).toBe(204)

  const run = await runSeedDemo()
  expectRun(run, 0, (key) => (key === 'C21' ? '新建' : '已做完'))
  const recreated = await findOne<Record<string, unknown>>('chart', c21.name, c21.owner)
  expect(recreated.id, 'C21 is a new chart').not.toBe(ids.C21)
  expect(recreated.visibility).toBe('ALL_USERS')
  await getJson<QueryResultDto>(admin, `${PATH.chart}/${recreated.id}/data`)
})

test('#492 CR-007 §6.6 收回一个演示编辑者的授权后重跑：只补这一处，其他人的授权保留，退出码 0', async () => {
  test.setTimeout(SEED_TEST_TIMEOUT_MS)
  const path = `${PATH.datasource}/${ids.S1}/access`
  const extra = await seedUser(admin, 'EDITOR', 'e2e-grant-')
  const editor2 = M.users.find((u) => u.role === 'EDITOR' && u.username !== M.editorUsername)!
  const save = async (userIds: number[]) => {
    const { version } = await getJson<{ version: number }>(admin, path)
    const res = await admin.put(path, { accessMode: 'GRANTED', userIds, version })
    expect(res.status(), await res.text()).toBe(200)
  }
  await save([ids[editor2.key], extra.id])

  const run = await runSeedDemo()
  expectRun(run, 0, (key) => (key === 'S1' ? '补做' : '已做完'))
  expect(run.stdout).toContain(`已补授权给 ${M.editorUsername}\n`)
  const access = await getJson<{ grants: { userId: number }[] }>(admin, path)
  expect(access.grants.map((g) => g.userId).sort((a, b) => a - b))
    .toEqual([editorId, ids[editor2.key], extra.id].sort((a, b) => a - b))

  expect((await admin.delete(`/api/users/${extra.id}`)).status()).toBe(204)
  await expectGrantedToDemoEditors(ids.S1)
})

// ---------- #228 CR-001 I-2: --purge (after every #229 check above; the last test seeds again) ----------

/** The kept, prefixed resource that is not in the manifest (created by the --purge --yes test). */
let stray: { id: number; name: string } | undefined

/** Every manifest item has exactly one output line `[status] kind name`; no password in the output. */
function expectPurgeRun(run: SeedRun, code: number, status: string): void {
  for (const secret of SECRETS) {
    expect(run.stdout.includes(secret) || run.stderr.includes(secret), 'a password appears in the output').toBe(false)
  }
  const context = describeRun(run)
  expect(run.code, context).toBe(code)
  const manifestLines = run.lines.filter((l) => ITEMS.some((i) => KIND[i.kind] === l.kind && i.name === l.name))
  expect(manifestLines.map((l) => `[${l.status}] ${l.kind} ${l.name}`).sort(), context)
    .toEqual(ITEMS.map((i) => `[${status}] ${KIND[i.kind]} ${i.name}`).sort())
}

test('#228 CR-001 §4.7-7 --dry-run --purge 只列出：退出码 0，40 项"将删除"，没有任何写入', async () => {
  test.setTimeout(SEED_TEST_TIMEOUT_MS)
  // C21 was re-created by the previous test: refresh its ID for the snapshot.
  const c21 = M.charts.find((c) => c.key === 'C21')!
  ids.C21 = (await findOne<Record<string, unknown>>('chart', c21.name, c21.owner)).id as number
  const beforeTotals = await totals()
  const before = await snapshot()

  for (const args of [['--dry-run', '--purge'], ['--dry-run', '--purge', '--yes'], ['--purge']]) {
    const run = await runSeedDemo(args)
    expectPurgeRun(run, 0, '将删除')
    expect(run.lines, `${args.join(' ')}: only manifest items are listed`).toHaveLength(CR_TOTAL)
    expect(run.stdout, args.join(' ')).toContain(`将删除 ${CR_TOTAL}，未删除 0`)
    expect(await totals(), args.join(' ')).toEqual(beforeTotals)
    expect(await snapshot(), args.join(' ')).toEqual(before)
  }
})

test('#228 CR-001 §4.7-7 --purge --yes 删除全部清单资源，带「演示-」前缀但不在清单里的资源保留，退出码 0', async () => {
  test.setTimeout(SEED_TEST_TIMEOUT_MS)
  // A prefixed datasource that references nothing of the manifest, so no 409 is involved.
  const { expected: _e, ...conn } = samplePg('reader')
  const name = uniq(`${DEMO_PREFIX}手工数据源-`)
  const res = await admin.post(PATH.datasource, { name, ...conn, timezone: 'UTC' })
  expect(res.status(), await res.text()).toBe(201)
  stray = { id: ((await res.json()) as { id: number }).id, name }
  await waitForSyncSettled(admin, stray.id)
  const others = await totals()

  const run = await runSeedDemo(['--purge', '--yes'])
  expectPurgeRun(run, 0, '已删除')
  expect(run.lines.find((l) => l.name === name), describeRun(run))
    .toEqual({ status: '未删除', kind: KIND.datasource, name, id: stray.id })
  expect(run.stdout).toContain(`已删除 ${CR_TOTAL}，删除失败 0，未删除 1`)

  // Independent of the script: only the stray resource is left of the demo-named content ...
  const left = await demoResources()
  // (datasources have a `username` too: the connection account, so pick the field by kind)
  expect(Object.fromEntries(Object.entries(left).map(([k, v]) => [k, v.map((i) => (k === 'user' ? i.username : i.name))])))
    .toEqual({ user: [], datasource: [name], dataset: [], chart: [], dashboard: [], report: [] })
  expect((await getDatasource(admin, stray.id)).name).toBe(name)
  // ... and nothing else on the stack was deleted.
  const after = await totals()
  for (const kind of Object.keys(PATH) as Kind[]) {
    expect(after[kind], KIND[kind]).toBe(others[kind] - CR_COUNTS[kind])
  }
})

test('#228 CR-001 §4.7-7 purge 后重跑脚本：退出码 0，40 项重新新建', async () => {
  test.setTimeout(SEED_TEST_TIMEOUT_MS)
  expect(stray, 'the --purge --yes test ran').toBeDefined()
  const run = await runSeedDemo()
  expectRun(run, 0, () => '新建')
  const counts = Object.fromEntries(Object.entries(await demoResources()).map(([k, v]) => [k, v.length]))
  expect(counts).toEqual({ ...CR_COUNTS, datasource: CR_COUNTS.datasource + 1 })
  // demo-editor was deleted and created again: owner checks need its new ID.
  const editor = await findOne<Record<string, unknown>>('user', M.editorUsername)
  expect(editor.id, 'demo-editor is a new user').not.toBe(editorId)
  editorId = editor.id as number
  for (const [kind, items] of [['chart', M.charts], ['dashboard', M.dashboards]] as const) {
    for (const { name, owner } of items) expect(await findOne(kind, name, owner), name).toMatchObject({ visibility: 'ALL_USERS' })
  }
  for (const r of M.reports) {
    expect(await findOne('report', r.name, r.owner), r.name)
      .toMatchObject({ visibility: r.visibleTo.length > 0 ? 'SPECIFIC_USERS' : 'ALL_USERS' })
  }

  // The stray datasource was not adopted by the script; remove it so the stack holds exactly the demo content.
  const del = await admin.delete(`${PATH.datasource}/${stray!.id}`)
  expect(del.status(), await del.text()).toBe(204)
})
