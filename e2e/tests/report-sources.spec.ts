// 报表 Sprint 3 验收（#594，R-38）：CR-008 §5.4 来源之间的对齐。正例在三种示例库上都等于用 SQL 另算的值；对不上的行、只差
// 大小写的行有提示，没有权限的人看不到取值；排序规则不同等取数报错在页面上有说明、改法和定位（PRD US-96 / US-97、US-95）。
import { expect, test, type Page } from '@playwright/test'
import { expectNotGranted } from '../support/access'
import { Api, expectError, seedUser } from '../support/api'
import {
  createSqlDatasetApi,
  createSyncedDatasource,
  createSyncedSampleDatasource,
  createTableDatasetApi,
  type DatasetDto,
} from '../support/chart'
import { sampleDb, sampleServerScript, uniq, type SampleDb } from '../support/env'
import { setAccess } from '../support/grants'
import { printPages } from '../support/pdf'
import { fieldId } from '../support/pivot'
import {
  createReportApi,
  readReportTable,
  selectGridCell,
  type ReportCellDto,
  type ReportResultDto,
  type ReportTemplateDto,
} from '../support/report'
import {
  exportReport,
  onDatasets,
  orders,
  publishReport,
  renderReport,
  reportSample,
  resultTable,
  shown,
  type SampleDatasets,
} from '../support/reportCases'
import { downloadReport, openReportView, previewInDesigner } from '../support/reportDesigner'
import { exact, formulaCell, previewed, previewReport, reportAuthor, sumOf, withCells } from '../support/reportFormulas'
import { uiLogin } from '../support/ui'

test.use({ actionTimeout: 15_000 })

const DBS: readonly SampleDb[] = ['pg', 'mysql', 'mariadb']
const TOTALS = '合计格包含它们，按行相加的公式不包含。'
const JUNE = `to_char(order_date, 'YYYY-MM') = '2026-06'`
const MAY = `to_char(order_date, 'YYYY-MM') = '2026-05'`

const sampleOn = (name: string, datasets: SampleDatasets) => onDatasets(reportSample(name).template, datasets)

const column = (index: number) => 'abcdefgh'[index]

/**
 * Groups of the first source down column A, beside each the sum of `value` in every linked source, and the totals below.
 * `grain` for groups by date.
 */
function linkedSums(
  owner: { name: string; dataset: DatasetDto; key: string }, linked: { name: string; dataset: DatasetDto; key: string; value: string }[],
  options: { grain?: string; expand?: 'DOWN' | 'RIGHT' } = {},
): ReportTemplateDto {
  const { grain, expand = 'DOWN' } = options
  const sum = (index: number, group: boolean): ReportCellDto => {
    const [line, place] = [index + 2, group ? 1 : 2]
    return {
      id: `c-${group ? '' : 'total-'}${column(index + 1)}`,
      ...(expand === 'DOWN' ? { row: place, column: line } : { row: line, column: place }),
      content: { type: 'AGGREGATE', sourceId: `s${index + 1}`, fieldId: fieldId(linked[index].dataset, linked[index].value), aggregation: 'SUM' },
    }
  }
  const lines = linked.length + 1
  return {
    templateVersion: 1,
    ...(expand === 'DOWN' ? { rowCount: 2, columnCount: lines } : { rowCount: lines, columnCount: 2 }),
    sources: [
      { id: 's0', name: owner.name, datasetId: owner.dataset.id },
      ...linked.map((s, i) => ({ id: `s${i + 1}`, name: s.name, datasetId: s.dataset.id, links: [{ cellId: 'c-a', fieldId: fieldId(s.dataset, s.key) }] })),
    ],
    cells: [
      {
        id: 'c-a', row: 1, column: 1, expand,
        content: { type: 'GROUP', sourceId: 's0', fieldId: fieldId(owner.dataset, owner.key), ...(grain ? { timeGrain: grain } : {}) },
      },
      ...linked.flatMap((_, i) => [sum(i, true), sum(i, false)]),
    ],
  }
}

interface Unmatched { source: string; groups: number; fields: string; values: string[]; more: boolean; similar: boolean }

/** The notice for those who may see everything, taken apart: the order of the values differs between the databases. */
function unmatched(notice: ReportResultDto['notices'][number]): Unmatched {
  expect(notice.code).toBe('UNMATCHED_GROUPS')
  const [, source, groups, fields, values, more, similar] =
    /^来源“(.+)”有 (\d+) 组“(.+)”在表里没有对应的行：(.+?)( 等)?。合计格包含它们，按行相加的公式不包含。(有几组只差大小写或首尾空格。)?$/.exec(notice.message) ?? []
  expect(source, notice.message).toBeTruthy()
  return { source, groups: Number(groups), fields, values: values.split('、').sort(), more: more !== undefined, similar: similar !== undefined }
}

const labels = (dataset: DatasetDto, ...columns: string[]) =>
  columns.map((c) => dataset.fields.find((f) => f.columnName === c)!.displayName).join('、')

/** Groups of May that June does not have, as the notice writes them; `NULL` is the same as `NULL`. */
function onlyInMay(second: string): string[] {
  const groups = (month: string) => `SELECT DISTINCT coalesce(city, '空') || ' / ' || ${second} AS g FROM {orders} WHERE ${month}`
  return orders<{ g: string }>(`${groups(MAY)} EXCEPT ${groups(JUNE)}`).map((r) => r.g).sort()
}

/** Two levels, both linked: each city and each category is there, but not every pair of them. */
async function checkPairs(api: Api, datasets: SampleDatasets): Promise<void> {
  const sample = sampleOn('valid/links-two-levels-unmatched', datasets)
  const category = fieldId(datasets.orders, 'category')
  for (const [second, count, missing] of [['category', 4, '2238.8'], ['product_name', 12, '10646.8']] as const) {
    const template = JSON.parse(JSON.stringify(sample).replaceAll(`"fieldId":${category}`, `"fieldId":${fieldId(datasets.orders, second)}`)) as ReportTemplateDto
    const { grid, notices } = await previewed(api, withCells(template, [formulaCell('E3', 'SUM(D2)'), formulaCell('F3', 'D3 - E3')]))
    const expected = orders<{ city: string; second: string; cur: string; prev: string }>(
      `SELECT coalesce(city, '') AS city, ${second} AS second, ${exact(`sum(amount) FILTER (WHERE ${JUNE})`)} AS cur,
         ${exact(`sum(amount) FILTER (WHERE ${MAY})`)} AS prev FROM {orders} GROUP BY 1, 2 HAVING count(*) FILTER (WHERE ${JUNE}) > 0`,
    )
    const lines = grid.slice(1, -1).map((l) => l.slice(0, 4).join('|'))
    expect(lines.sort(), second).toEqual(expected.map((e) => [e.city, e.second, e.cur, shown(e.prev)].join('|')).sort())
    const [, , cur, prev, sum, difference] = grid.at(-1)!
    // The total has them, the sum of the rows does not.
    expect([cur, prev, sum, difference]).toEqual(['333891.7', '328788.5', sumOf(expected.map((e) => shown(e.prev))), missing])
    const names = onlyInMay(second)
    expect(names, 'SQL agrees with CR-008').toHaveLength(count)
    expect(notices).toHaveLength(1)
    const told = unmatched(notices[0])
    expect(told).toMatchObject({
      source: '上月', groups: count, fields: labels(datasets.orders, 'city', second), more: count > 10, similar: false,
    })
    if (count <= 10) expect(told.values).toEqual(names)
    else {
      expect(new Set(told.values).size, 'ten of them').toBe(10)
      expect(names).toEqual(expect.arrayContaining(told.values))
    }
  }
}

async function checkOneLevel(api: Api, datasets: SampleDatasets): Promise<void> {
  const { grid, notices } = await previewed(api, sampleOn('valid/links-one-level-unmatched', datasets))
  const total = grid.pop()!
  const expected = orders<{ region: string; amount: string; share: string }>(
    `SELECT region, ${exact('sum(amount)')} AS amount, ${exact('sum(amount) / sum(sum(amount)) OVER ()')} AS share FROM {orders} WHERE ${JUNE} GROUP BY region`,
  )
  const rows = expected.filter((e) => e.region !== '西部')
  expect(grid.slice(1).map((l) => l.join('|')).sort()).toEqual(rows.map((r) => [r.region, r.amount, r.share].join('|')).sort())
  expect(total[1]).toBe('333891.7')
  expect(Number(total[2]), 'the shares do not add up to 100 %').toBeCloseTo(295_642.3 / 333_891.7, 8)
  expect(sumOf(grid.slice(1).map((l) => l[1]))).toBe('295642.3')
  expect(notices.map(unmatched)).toEqual([
    { source: '本月', groups: 1, fields: labels(datasets.orders, 'region'), values: ['西部'], more: false, similar: false },
  ])
}

async function checkNullAndBlocks(api: Api, datasets: SampleDatasets): Promise<void> {
  const channels = await previewed(api, sampleOn('valid/links-null-group', datasets))
  const expected = orders<{ channel: string; cur: number; prev: number }>(
    `SELECT coalesce(channel, '') AS channel, count(*) FILTER (WHERE ${JUNE}) AS cur, count(*) FILTER (WHERE ${MAY}) AS prev
     FROM {orders} WHERE ${JUNE} OR ${MAY} GROUP BY 1`,
  )
  expect(Object.fromEntries(channels.grid.slice(1).map((l) => [l[0], l.slice(1)]))).toEqual(
    Object.fromEntries(expected.map((e) => [e.channel, [shown(e.cur), shown(e.prev)]])),
  )
  expect(channels.grid.at(-1), 'orders without a channel in both months').toEqual(['', '29', '29'])
  expect(channels.notices).toEqual([])

  // Two blocks side by side tell on their own; the left one only about pairs, not about cities as well.
  const blocks = await previewed(api, sampleOn('valid/links-side-by-side-blocks', datasets))
  expect(blocks.notices.map(unmatched)).toEqual([
    { source: '上月', groups: 4, fields: labels(datasets.orders, 'city', 'category'), values: onlyInMay('category'), more: false, similar: false },
    { source: '上月', groups: 1, fields: labels(datasets.orders, 'region'), values: ['西部'], more: false, similar: false },
  ])
}

/** Dates, numbers and booleans by value, with the grain of the group; `linked` may be in another datasource. */
async function checkByValue(api: Api, owner: DatasetDto, linked: DatasetDto): Promise<void> {
  for (const [key, sql, grain] of [
    ['order_date', `date_trunc('quarter', order_date)::date`, 'QUARTER'],
    ['order_date', `date_trunc('week', order_date)::date`, 'WEEK'],
    ['quantity', 'quantity', undefined],
    ['amount', exact('amount'), undefined],
    ['is_paid', 'is_paid', undefined],
  ] as const) {
    const template = linkedSums({ name: '甲', dataset: owner, key }, [{ name: '乙', dataset: linked, key, value: 'amount' }], { grain })
    template.sources[1].filters = [{ fieldId: fieldId(linked, 'region'), operator: 'EQ', values: ['华东'] }]
    const { grid, notices } = await previewed(api, template)
    const expected = orders<{ key: string; amount: string | null }>(
      `SELECT ${sql}::text AS key, ${exact(`sum(amount) FILTER (WHERE region = '华东')`)} AS amount FROM {orders} GROUP BY 1`,
    )
    expect(Object.fromEntries(grid.slice(0, -1)), key).toEqual(Object.fromEntries(expected.map((e) => [e.key, shown(e.amount)])))
    expect(notices).toEqual([])
  }
}

async function checkToTheRight(api: Api, { orders: dataset, regions }: SampleDatasets): Promise<void> {
  const right = await previewed(api, linkedSums({ name: '区域', dataset: regions, key: 'region_name' }, [
    { name: '订单', dataset, key: 'region', value: 'amount' },
  ], { expand: 'RIGHT' }))
  const [names, amounts] = right.grid
  const expected = orders<{ region: string; amount: string }>(`SELECT region, ${exact('sum(amount)')} AS amount FROM {orders} GROUP BY region`)
  expect(Object.fromEntries(names.slice(0, -1).map((n, i) => [n, amounts[i]]))).toEqual(Object.fromEntries(expected.map((e) => [e.region, e.amount])))
  expect(amounts.at(-1)).toBe('7802233.5')
}

/** A row is `[text, month, amount]`. */
const rowsSql = (rows: [text: string | null, amount: number][]) =>
  rows.map(([text, amount], i) => `SELECT ${i + 1} AS n, ${text === null ? 'CAST(NULL AS CHAR(20))' : `'${text}'`} AS k, ${amount} AS amount`).join(' UNION ALL ')

test.describe('报表 Sprint 3：来源之间的对齐 (#594)', () => {
  for (const db of DBS) {
    test(`#594 US-96 ${db}：城市 × 品类 4 组、城市 × 商品 12 组对不上，去掉西部，空渠道，并排两块，按日期、数值、布尔关联，大小写混写，数字和提示都对`, async () => {
      const f = await reportAuthor(`e2e-sl-${db}-`)
      try {
        const datasets = await f.source(db)
        await test.step('组合对不上', () => checkPairs(f.api, datasets))
        await test.step('单级对不上', () => checkOneLevel(f.api, datasets))
        await test.step('空值和并排的两块', () => checkNullAndBlocks(f.api, datasets))
        await test.step('日期、数值、布尔', () => checkByValue(f.api, datasets.orders, datasets.orders))
        await test.step('向右扩展', () => checkToTheRight(f.api, datasets))

        await test.step('大小写混写', async () => {
          const source = (rows: [string, number][]) => createSqlDatasetApi(f.admin, datasets.orders.datasourceId, rowsSql(rows))
          const [regions, may, june] = [
            await source([['EaSt', 0]]), await source([['East', 60], ['East', 40]]), await source([['east', 100], ['EAST', 50]]),
          ]
          const { grid, notices } = await previewed(f.api, withCells(linkedSums({ name: '区域', dataset: regions, key: 'k' }, [
            { name: '本月', dataset: june, key: 'k', value: 'amount' }, { name: '上月', dataset: may, key: 'k', value: 'amount' },
          ]), [{ id: 'c-d', row: 1, column: 4, content: { type: 'FORMULA', expression: '{c-b} / {c-c} - 1' } }]))
          if (db === 'pg') {
            // It keeps them apart, and says so.
            expect(grid).toEqual([['EaSt', '', '', ''], ['', '150', '100', '']])
            const told = { fields: 'k', more: false, similar: false }
            expect(notices.map(unmatched)).toEqual([
              { ...told, source: '本月', groups: 2, values: ['EAST', 'east'] }, { ...told, source: '上月', groups: 1, values: ['East'] },
            ])
          } else {
            expect(grid).toEqual([['EaSt', '150', '100', '0.5'], ['', '150', '100', '']])
            expect(notices).toEqual([])
          }
        })

        await test.step('关联来源的取值不唯一：没有显示的不报错，显示的才报', async () => {
          const source = (rows: [string, number][]) => createSqlDatasetApi(f.admin, datasets.orders.datasourceId, rowsSql(rows))
          const linked = await source([['a', 5], ['b', 1], ['b', 2]])
          const template = (owner: DatasetDto): ReportTemplateDto => {
            const t = linkedSums({ name: '甲', dataset: owner, key: 'k' }, [{ name: '乙', dataset: linked, key: 'k', value: 'amount' }])
            t.cells.find((c) => c.id === 'c-b')!.content = { type: 'VALUE', sourceId: 's1', fieldId: fieldId(linked, 'amount') }
            return t
          }
          const { grid, notices } = await previewed(f.api, template(await source([['a', 0]])))
          expect(grid).toEqual([['a', '5'], ['', '8']])
          expect(notices.map(unmatched)).toEqual([{ source: '乙', groups: 1, fields: 'k', values: ['b'], more: false, similar: false }])
          const error = await expectError(await previewReport(f.api, template(await source([['a', 0], ['b', 0]]))), 422, 'REPORT_DATA_INVALID')
          expect(error.details).toEqual({ reason: 'VALUE_NOT_UNIQUE', cellId: 'c-b', sourceId: 's1' })
        })

        await test.step('超过 256 个字符的分组值：MySQL、MariaDB 照旧报错，PostgreSQL 能对上', async () => {
          const source = (length: number) => createSqlDatasetApi(f.admin, datasets.orders.datasourceId, rowsSql([['x'.repeat(length), 5]]))
          const template = (a: DatasetDto, b: DatasetDto) =>
            linkedSums({ name: '甲', dataset: a, key: 'k' }, [{ name: '乙', dataset: b, key: 'k', value: 'amount' }])
          const [fits, tooLong] = [await source(256), await source(257)]
          expect((await previewed(f.api, template(fits, fits))).grid[0][1]).toBe('5')
          if (db === 'pg') {
            expect((await previewed(f.api, template(tooLong, tooLong))).grid[0][1]).toBe('5')
            return
          }
          for (const t of [template(tooLong, fits), template(fits, tooLong)]) {
            const error = await expectError(await previewReport(f.api, t), 502, 'QUERY_FAILED')
            expect(error.message).toContain('分组字段里有超过 256 个字符的长文本')
          }
        })
      } finally {
        await f.dispose()
      }
    })
  }

  test('#594 US-96 不同数据源：文字逐字匹配，日期、数值、布尔按值匹配，三种数据库两两关联数字一致；只差大小写的对不上并多说一句；一方并成一组、另一方分开时提示 A1 的几种写法，两边都分开时没有提示', async () => {
    const f = await reportAuthor('e2e-sx-')
    try {
      const sources = { pg: await f.source('pg'), mysql: await f.source('mysql'), mariadb: await f.source('mariadb') }
      const expected = orders<{ region: string; manager: string | null; amount: string }>(
        `SELECT r.region_name AS region, r.manager, ${exact('sum(amount)')} AS amount
         FROM {regions} r JOIN {orders} o ON o.region = r.region_name WHERE ${JUNE} GROUP BY 1, 2`,
      ).map((e) => [e.region, shown(e.manager), e.amount].join('|')).sort()
      for (const [regions, sales] of [['mysql', 'pg'], ['pg', 'mariadb'], ['mariadb', 'mysql']] as const) {
        const template = sampleOn('valid/links-cross-datasource', { regions: sources[regions].regions, orders: sources[sales].orders })
        const { grid, notices } = await previewed(f.api, template)
        expect(grid.slice(1, -1).map((l) => l.join('|')).sort(), `${regions} + ${sales}`).toEqual(expected)
        expect(grid.at(-1)).toEqual(['合计', '', '333891.7'])
        expect(notices).toEqual([])
        await checkByValue(f.api, sources[regions].orders, sources[sales].orders)
      }

      const datasetOf = (db: SampleDb, rows: [string | null, number][]) => createSqlDatasetApi(f.admin, sources[db].orders.datasourceId, rowsSql(rows))
      const regions = await datasetOf('pg', [['East', 0], ['east', 0], ['North', 0], [null, 0]])
      const show = async (dataset: DatasetDto) =>
        previewed(f.api, linkedSums({ name: '区域', dataset: regions, key: 'k' }, [{ name: '订单', dataset, key: 'k', value: 'amount' }]))
      const byName = (grid: string[][]) => Object.fromEntries(grid.slice(0, -1))
      for (const db of ['mysql', 'mariadb'] satisfies SampleDb[]) {
        // One group there, two rows here: all of it is in one of the rows, and nothing is without a row.
        const merged = await show(await datasetOf(db, [['East', 100], ['east', 50], ['North', 7], [null, 9]]))
        const amounts = byName(merged.grid)
        expect([amounts.East, amounts.east].sort(), db).toEqual(['', '150'])
        expect([amounts.North, amounts['']]).toEqual(['7', '9'])
        expect(merged.notices).toEqual([{
          code: 'SIMILAR_GROUPS',
          message: expect.stringMatching(/^A1 有几组只差大小写或首尾空格：(East、east|east、East)。来源“订单”的数据只对上了其中一部分，可能都算在了一组上，请统一写法。$/),
        }])

        // Another spelling than any row: without a row, and the reason is hinted at.
        const other = await show(await datasetOf(db, [['EAST', 5], ['North', 7]]))
        expect(byName(other.grid)).toEqual({ East: '', east: '', North: '7', '': '' })
        expect(other.grid.at(-1)).toEqual(['', '12'])
        expect(other.notices).toEqual([
          { code: 'UNMATCHED_GROUPS', message: `来源“订单”有 1 组“k”在表里没有对应的行：EAST。${TOTALS}有几组只差大小写或首尾空格。` },
        ])
      }
      const apart = await createSyncedSampleDatasource(f.admin, 'pg', 'e2e-sx-other-')
      const both = await show(await createSqlDatasetApi(f.admin, apart.id, rowsSql([['East', 100], ['east', 50]])))
      expect(byName(both.grid)).toEqual({ East: '100', east: '50', North: '', '': '' })
      expect(both.notices, 'both have data').toEqual([])
    } finally {
      await f.dispose()
    }
  })
})

// ---------- Data that cannot be put together ----------

/** A database of its own with the table `regions_default` and copies of it that compare texts by other rules. */
async function collationTables(admin: Api, api: Api, db: SampleDb): Promise<Record<string, DatasetDto>> {
  const database = uniq('qa594_').toLowerCase()
  const { expected: _e, ...conn } = sampleDb(db, 'reader')
  const rows = `INSERT INTO %t VALUES ('East', 100), ('North', 50);`
  const table = (name: string, column: string) => `CREATE TABLE ${name} (region ${column}, amount INT); ${rows.replace('%t', name)}\n`
  let schema = database
  if (db === 'pg') {
    schema = 'public'
    sampleServerScript(db, `CREATE DATABASE ${database};\n\\connect ${database}
      CREATE EXTENSION citext;
      ${table('regions_default', 'text')}${table('regions_copy', 'text')}${table('regions_citext', 'citext')}
      GRANT SELECT ON ALL TABLES IN SCHEMA public TO ${conn.username};\n`)
  } else {
    // Its own account: the one of the samples would show this database to other specs.
    conn.username = database
    const collated = (name: string) => `VARCHAR(20) CHARACTER SET utf8mb4 COLLATE ${name}`
    const byDefault = db === 'mysql' ? 'utf8mb4_0900_ai_ci' : 'utf8mb4_unicode_ci'
    sampleServerScript(db, `CREATE DATABASE ${database}; USE ${database};
      ${table('regions_default', collated(byDefault))}${table('regions_copy', collated(byDefault))}
      ${table('regions_bin', collated('utf8mb4_bin'))}${table('regions_general', collated('utf8mb4_general_ci'))}
      CREATE USER '${database}'@'%' IDENTIFIED BY '${conn.password}';
      GRANT SELECT ON ${database}.* TO '${database}'@'%';\n`)
  }
  const ds = await createSyncedDatasource(admin, { ...conn, database }, uniq(`e2e-coll-${db}-`))
  const names = ['regions_default', 'regions_copy', ...(db === 'pg' ? ['regions_citext'] : ['regions_bin', 'regions_general'])]
  const datasets: Record<string, DatasetDto> = {}
  for (const name of names) datasets[name] = await createTableDatasetApi(api, ds.id, schema, name)
  return datasets
}

const GENERIC = '报表需要所有者处理'

/** Shown to the owner in the preview, and to the viewer only as `GENERIC`. */
async function expectPreviewError(page: Page, id: number, expected: { message: string; label: string; advice: string; cell: string }): Promise<void> {
  await page.goto(`/reports/${id}/edit`)
  await expect(page.locator(`[data-testid="report-design-table"] td[data-coord="${expected.cell}"]`)).toBeVisible()
  await page.locator('[data-test="preview"]').click()
  const error = page.locator('[data-test="preview-error"]')
  await expect(error).toHaveAttribute('data-error-kind', 'data-invalid')
  await expect(error).toContainText(expected.message)
  const advice = error.locator('[data-test="preview-data-invalid-advice"]')
  await expect(advice).toContainText(expected.label)
  await expect(advice).toContainText(expected.advice)
  await expect(page.getByTestId('report-table')).toHaveCount(0)
  await selectGridCell(page, 'A2')
  await advice.locator('[data-test="preview-data-locate"]').click()
  await expect(page.locator('[data-test="selected-coord"]')).toHaveText(expected.cell)
}

test.describe('报表 Sprint 3：取数报错与提示给谁看 (#594)', () => {
  test('#594 US-96 排序规则不同的列不能关联：MySQL、MariaDB 的默认规则对 utf8mb4_bin、utf8mb4_general_ci，PostgreSQL 的 text 对 citext 都报 KEY_COLLATION_MISMATCH，规则相同时照常出表', async () => {
    const f = await reportAuthor('e2e-sc-')
    try {
      for (const db of DBS) {
        await test.step(db, async () => {
          const { regions_default: owner, regions_copy: copy, ...others } = await collationTables(f.admin, f.api, db)
          const template = (dataset: DatasetDto) => linkedSums({ name: '区域', dataset: owner, key: 'region' }, [
            { name: '订单', dataset, key: 'region', value: 'amount' },
          ])
          expect((await previewed(f.api, template(copy))).grid).toEqual([['East', '100'], ['North', '50'], ['', '150']])
          expect(Object.keys(others)).toHaveLength(db === 'pg' ? 1 : 2)
          for (const [name, dataset] of Object.entries(others)) {
            const error = await expectError(await previewReport(f.api, template(dataset)), 422, 'REPORT_DATA_INVALID')
            expect(error.details, name).toEqual({ reason: 'KEY_COLLATION_MISMATCH', cellId: 'c-a', sourceId: 's1' })
            expect(error.message).toBe('来源“订单”的“region”和 A1 的字段排序规则不同，不能关联，请联系管理员统一')
          }
        })
      }
    } finally {
      await f.dispose()
    }
  })

  test('#594 US-96/97 四种取数报错和文字太多：所有者预览时有说明、改法和定位；查看者、授权被撤销的所有者查看和导出只有通用说明，不含格子、来源、字段和取值', async ({
    page, browser,
  }) => {
    test.setTimeout(120_000)
    const f = await reportAuthor('e2e-se-')
    const viewer = await seedUser(f.admin, 'VIEWER', 'e2e-se-')
    const viewerApi = await Api.login(viewer.username, viewer.password)
    try {
      const datasets = await f.source('pg')
      const { orders: sales, regions } = datasets
      const infinite = await createSqlDatasetApi(f.admin, sales.datasourceId,
        `SELECT CAST('infinity' AS date) AS d, 1 AS amount UNION ALL SELECT NULL, 2 UNION ALL SELECT DATE '2026-06-01', 4`)
      const collations = await collationTables(f.admin, f.api, 'mariadb')
      const names = new Map<number, string>()
      const publish = async (template: ReportTemplateDto): Promise<number> => {
        const report = await createReportApi(f.api, template)
        await publishReport(f.api, report.id)
        names.set(report.id, report.name)
        return report.id
      }
      // `c-b` takes the city of the orders of a region.
      const city = linkedSums({ name: '区域', dataset: regions, key: 'region_name' }, [{ name: '机密来源', dataset: sales, key: 'region', value: 'amount' }])
      city.cells = city.cells.filter((c) => c.id !== 'c-total-b')
      city.cells.find((c) => c.id === 'c-b')!.content = { type: 'VALUE', sourceId: 's1', fieldId: fieldId(sales, 'city') }
      const cases = {
        VALUE_NOT_UNIQUE: {
          id: await publish(city), cell: 'B1', cellId: 'c-b', sourceId: 's1',
          message: `B1 取的“${labels(sales, 'city')}”在同一组里有不止一个值，请改成分组或汇总`, label: '取值格在同一组内有多个不同值', advice: '请将该格改为「分组」或「汇总」',
        },
        KEY_COLLATION_MISMATCH: {
          id: await publish(linkedSums({ name: '区域', dataset: collations.regions_default, key: 'region' }, [
            { name: '机密来源', dataset: collations.regions_bin, key: 'region', value: 'amount' },
          ])),
          cell: 'A1', cellId: 'c-a', sourceId: 's1', message: '来源“机密来源”的“region”和 A1 的字段排序规则不同，不能关联，请联系管理员统一',
          label: '关联字段的排序规则不同', advice: '请联系管理员把它们改成一致，或换一个字段关联',
        },
        KEY_AMBIGUOUS: {
          id: await publish(linkedSums({ name: '订单', dataset: sales, key: 'order_date' }, [
            { name: '机密来源', dataset: infinite, key: 'd', value: 'amount' },
          ], { grain: 'DAY' })),
          cell: 'A1', cellId: 'c-a', sourceId: 's1', message: '来源“机密来源”的“d”有几个分组显示为同一个值，不能用来关联，请换一个字段',
          label: '关联的值对应不止一个分组', advice: '请换一个字段关联',
        },
        FORMULA_OVERFLOW: {
          id: await publish({
            templateVersion: 1, rowCount: 2, columnCount: 2,
            sources: [{ id: 's1', name: '机密来源', datasetId: sales.id }],
            cells: [
              { id: 'c-a1', row: 1, column: 1, content: { type: 'AGGREGATE', sourceId: 's1', fieldId: fieldId(sales, 'amount'), aggregation: 'SUM' } },
              formulaCell('B1', `A1${` * 1${'0'.repeat(33)}`.repeat(10)}`),
            ],
          }),
          cell: 'B1', cellId: 'c-b1', sourceId: undefined, message: 'B1 的公式结果太大，请检查公式', label: '公式结果太大', advice: '请检查公式，如是否连续相乘',
        },
      }
      // About 5500 orders with 5 texts of 460 characters each.
      const text = `IF(A1 > 0, "${'密'.repeat(460)}", "")`
      const tooLong = await publish({
        templateVersion: 1, rowCount: 1, columnCount: 6,
        sources: [{
          id: 's1', name: '机密来源', datasetId: sales.id,
          filters: [{ fieldId: fieldId(sales, 'order_date'), operator: 'BETWEEN', values: ['2025-01-01', '2025-12-31'] }],
        }],
        cells: [
          {
            id: 'c-a1', row: 1, column: 1, expand: 'DOWN',
            content: { type: 'DETAIL', sourceId: 's1', fieldId: fieldId(sales, 'order_id'), sorts: [{ fieldId: fieldId(sales, 'order_id'), direction: 'ASC' }] },
          },
          ...['B1', 'C1', 'D1', 'E1', 'F1'].map((place) => formulaCell(place, text)),
        ],
      })

      const secrets = ['机密来源', '密密', 'c-a', 'c-b', 's1', 'A1', 'B1', 'region', 'city', '关联', '排序规则', 'VALUE_', 'KEY_', 'FORMULA_', 'RESULT_',
        '10000000', sales.name, infinite.name, collations.regions_bin.name]
      const expectGeneric = async (who: string, api: Api): Promise<void> => {
        for (const [reason, id, code, message] of [
          ...Object.entries(cases).map(([reason, c]) => [reason, c.id, 'REPORT_DATA_INVALID', GENERIC] as const),
          ['RESULT_TEXT_LENGTH', tooLong, 'REPORT_TOO_LARGE', '数据太多，请缩小参数范围'] as const,
        ]) {
          for (const action of ['render', 'export']) {
            const res = await api.post(`/api/reports/${id}/${action}`, {})
            const error = await expectError(res, 422, code)
            expect(error.message, `${who}：${reason} ${action}`).toBe(message)
            const text = (await res.text()).replace(error.requestId, '')
            for (const secret of secrets) expect(text, `${who}：${reason} ${action} tells "${secret}"`).not.toContain(secret)
          }
        }
      }
      await expectGeneric('查看者', viewerApi)

      await uiLogin(page, f.user.username, f.user.password)
      for (const [reason, c] of Object.entries(cases)) {
        await test.step(reason, async () => {
          for (const action of ['render', 'export']) {
            const error = await expectError(await f.api.post(`/api/reports/${c.id}/${action}`, {}), 422, 'REPORT_DATA_INVALID')
            expect(error.message).toBe(c.message)
            expect(error.details).toEqual({ reason, cellId: c.cellId, ...(c.sourceId ? { sourceId: c.sourceId } : {}) })
          }
          await expectPreviewError(page, c.id, c)
        })
      }
      const long = await expectError(await f.api.post(`/api/reports/${tooLong}/render`, {}), 422, 'REPORT_TOO_LARGE')
      expect(long.details).toMatchObject({ limit: 'RESULT_TEXT_LENGTH', max: 10_000_000 })
      await page.goto(`/reports/${tooLong}/edit`)
      await expect(page.locator('[data-testid="report-design-table"] td[data-coord="F1"]')).toBeVisible()
      await page.locator('[data-test="preview"]').click()
      await expect(page.locator('[data-test="preview-error"]')).toHaveAttribute('data-error-kind', 'too-large')
      await expect(page.locator('[data-test="preview-limit-detail"]')).toContainText(/10,?000,?000/)

      // The page of a viewer.
      const viewerPage = await (await browser.newContext()).newPage()
      await uiLogin(viewerPage, viewer.username, viewer.password)
      for (const [id, message] of [...Object.values(cases).map((c) => [c.id, GENERIC] as const), [tooLong, '数据太多，请缩小参数范围'] as const]) {
        await viewerPage.goto(`/reports/${id}`)
        await expect(viewerPage.locator('[data-test="render-error"]')).toContainText(message)
        await viewerPage.locator('[data-test="export"]').click()
        await expect(viewerPage.locator('[data-test="export-error"]')).toContainText(message)
        const body = await viewerPage.locator('[data-test="report-view"]').innerText()
        // Random texts that everyone may see, and that can have an "s1" in them.
        const told = [names.get(id)!, f.user.username].reduce((text, known) => text.replaceAll(known, ''), body).replace(/[0-9a-f]{32}/g, '')
        for (const secret of secrets) expect(told, secret).not.toContain(secret)
      }
      await viewerPage.context().close()

      for (const id of new Set([sales.datasourceId, collations.regions_bin.datasourceId])) await setAccess(f.admin, id, 'GRANTED', [])
      await expectGeneric('授权被撤销的所有者', f.api)
    } finally {
      await Promise.all([f.dispose(), viewerApi.dispose()])
    }
  })

  test('#618 #594 US-95/97 对不上的行、只差大小写的行：管理员和有授权的所有者看到来源、字段和取值，查看者、有授权的其他编辑者、少一个授权的所有者只看到组数；预览、查看、打印、导出一致', async ({
    page,
  }) => {
    test.setTimeout(120_000)
    const f = await reportAuthor('e2e-sn-')
    const { admin, user: owner, api: ownerApi } = f
    const viewer = await seedUser(admin, 'VIEWER', 'e2e-sn-')
    const other = await seedUser(admin, 'EDITOR', 'e2e-sn-')
    const adminUser = await seedUser(admin, 'ADMIN', 'e2e-sn-')
    const [viewerApi, otherApi] = await Promise.all([viewer, other].map((u) => Api.login(u.username, u.password)))
    try {
      const regionDs = await createSyncedSampleDatasource(admin, 'pg', 'e2e-sn-r-')
      const orderDs = await createSyncedSampleDatasource(admin, 'mysql', 'e2e-sn-o-')
      const regions = await createSqlDatasetApi(admin, regionDs.id, rowsSql([['East', 0], ['east', 0], ['North', 0]]))
      const sales = await createSqlDatasetApi(admin, orderDs.id, rowsSql([['East', 100], ['east', 50], ['North', 7], ['绝密区', 9], ['内部区', 1]]))
      const template = linkedSums({ name: '区域', dataset: regions, key: 'k' }, [{ name: '机密来源', dataset: sales, key: 'k', value: 'amount' }])
      const report = await createReportApi(ownerApi, template, uniq('提示-'))
      const detailed = [
        /^来源“机密来源”有 2 组“k”在表里没有对应的行：(绝密区、内部区|内部区、绝密区)。合计格包含它们，按行相加的公式不包含。$/,
        /^A1 有几组只差大小写或首尾空格：(East、east|east、East)。来源“机密来源”的数据只对上了其中一部分，可能都算在了一组上，请统一写法。$/,
      ]
      const generic = [`有 2 组数据在表里没有对应的行。${TOTALS}`, '表里有几组只差大小写或首尾空格，数据可能都算在了其中一组上。']
      const secrets = ['绝密', '内部区', '机密来源', 'A1', regions.name, sales.name, regionDs.name, orderDs.name]

      const expectNotices = (messages: string[], full: boolean, what: string): void => {
        expect(messages, what).toHaveLength(2)
        for (const [i, message] of messages.entries()) {
          if (full) expect(message, what).toMatch(detailed[i])
          else expect(message, what).toBe(generic[i])
        }
      }
      const expectResult = (result: ReportResultDto, full: boolean, what: string): void => {
        expect(result.notices.map((n) => n.code), what).toEqual(['UNMATCHED_GROUPS', 'SIMILAR_GROUPS'])
        expectNotices(result.notices.map((n) => n.message), full, what)
        // Everyone sees the total, which has them.
        expect(resultTable(result).matrix.at(-1)![1], what).toBe('167')
        if (!full) for (const secret of secrets) expect(JSON.stringify(result), `${what} tells "${secret}"`).not.toContain(secret)
      }
      const expectSees = async (who: string, api: Api, full: boolean): Promise<void> => {
        await test.step(`${who}：${full ? '看得到' : '看不到'}取值`, async () => {
          expectResult(await renderReport(api, report.id), full, `${who} 查看`)
          const file = await exportReport(api, report.id)
          expectNotices(file.footer.slice(1), full, `${who} 导出`)
          if (!full) for (const secret of secrets) expect(JSON.stringify([...file.sheet.cells.values()]), `${who} 导出`).not.toContain(secret)
        })
      }
      const expectPreview = async (who: string, api: Api): Promise<void> => {
        const res = await previewReport(api, template)
        expect(res.status(), await res.text()).toBe(200)
        expectResult((await res.json()) as ReportResultDto, true, `${who} 预览`)
      }

      await expectSees('有授权的所有者，未发布', ownerApi, true)
      await publishReport(ownerApi, report.id)
      await expectPreview('有授权的所有者', ownerApi)
      await expectPreview('管理员', admin)
      await expectSees('有授权的所有者', ownerApi, true)
      await expectSees('管理员', admin, true)
      await expectSees('查看者', viewerApi, false)
      // The report is somebody else's, whatever they may use.
      await expectPreview('有授权的其他编辑者，自己的草稿', otherApi)
      await expectSees('有授权的其他编辑者', otherApi, false)

      // On the page: the preview, the view page and the downloaded file.
      const logout = async (): Promise<void> => {
        await page.locator('[data-test="logout"]').click()
        await expect(page).toHaveURL(/\/login/)
      }
      const expectOnPage = async (who: string, u: { username: string; password: string }, full: boolean, designer = full): Promise<void> => {
        await test.step(`${who}：页面`, async () => {
          await uiLogin(page, u.username, u.password)
          if (designer) {
            await page.goto(`/reports/${report.id}/edit`)
            await expect(page.locator('[data-testid="report-design-table"] td[data-coord="A1"]')).toContainText('k')
            const preview = await previewInDesigner(page)
            await expect(preview.locator('[data-test="preview-notice"]')).toHaveCount(2)
            expectNotices((await preview.locator('[data-test="preview-notice"]').allInnerTexts()).map((t) => t.trim()), full, `${who} 预览`)
          }
          const body = await openReportView(page, report.id)
          expect((await readReportTable(body)).matrix.at(-1)![1]).toBe('167')
          const notices = page.locator('[data-test="report-notice"]')
          await expect(notices).toHaveCount(2)
          const messages = (await notices.allInnerTexts()).map((t) => t.trim())
          expectNotices(messages, full, `${who} 查看`)
          const printed = (await printPages(page)).map((p) => p.text).join('')
          for (const message of messages) expect(printed, who).toContain(message.replace(/\s/g, ''))
          if (!full) for (const secret of secrets) expect(printed, who).not.toContain(secret)
          expectNotices((await downloadReport(page)).footer.slice(1), full, `${who} 导出`)
          if (!full) {
            const text = await page.locator('body').innerText()
            for (const secret of secrets) expect(text, `${who} page`).not.toContain(secret)
          }
          await logout()
        })
      }
      await expectOnPage('有授权的所有者', owner, true)
      await expectOnPage('管理员', adminUser, true)
      await expectOnPage('查看者', viewer, false)

      // Without one of the two datasources, whichever, the owner is like anybody else.
      for (const [ds, kept] of [[regionDs, orderDs], [orderDs, regionDs]]) {
        await setAccess(admin, ds.id, 'GRANTED', [])
        await setAccess(admin, kept.id, 'GRANTED', [owner.id])
        await expectSees('少一个授权的所有者', ownerApi, false)
        await expectNotGranted(await previewReport(ownerApi, template), secrets.slice(0, 3))
      }
      await expectOnPage('少一个授权的所有者', owner, false)
      await setAccess(admin, orderDs.id, 'GRANTED', [owner.id])
      await expectSees('重新有授权的所有者', ownerApi, true)
    } finally {
      await Promise.all([f.dispose(), viewerApi.dispose(), otherApi.dispose()])
    }
  })
})

for (const db of ['mysql', 'mariadb'] as const) {
  test(`#618 #600 ${db} 算出的文字按库默认规则关联表列，每组和总计与 SQL 一致`, async () => {
    const f = await reportAuthor('e2e-600-')
    try {
      const database = uniq('qa618_').toLowerCase()
      const { expected: _unused, ...conn } = sampleDb(db, 'reader')
      const data = "(1, 10), (1, 20), (2, 5)"
      sampleServerScript(db, `CREATE DATABASE ${database} CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
        USE ${database};
        CREATE TABLE codes (k VARCHAR(10)); INSERT INTO codes VALUES ('1'), ('2');
        CREATE TABLE facts (n INT, amount INT); INSERT INTO facts VALUES ${data};
        CREATE USER '${database}'@'%' IDENTIFIED BY '${conn.password}';
        GRANT SELECT ON ${database}.* TO '${database}'@'%';`)
      const ds = await createSyncedDatasource(f.admin, { ...conn, database, username: database }, uniq('qa618-'))
      const keys = await createTableDatasetApi(f.api, ds.id, database, 'codes', uniq('keys-'))
      const expected = orders<{ k: string; amount: string }>(
        `SELECT coalesce(n::text, '') AS k, sum(amount)::text AS amount FROM (VALUES ${data}) t(n, amount)
         GROUP BY ROLLUP(n) ORDER BY n NULLS LAST`,
      ).map(({ k, amount }) => [k, amount])
      for (const key of [
        "CASE WHEN n = 1 THEN '1' ELSE '2' END", "DATE_FORMAT(MAKEDATE(2026, n), '%e')",
        'CAST(n AS CHAR)', "CONCAT(n, '')", "'1'",
      ]) {
        const dataset = await createSqlDatasetApi(f.admin, ds.id, `SELECT ${key} AS k, amount FROM facts`)
        const template = linkedSums({ name: '编号', dataset: keys, key: 'k' }, [{ name: '金额', dataset, key: 'k', value: 'amount' }])
        const { grid, notices } = await previewed(f.api, template)
        expect(notices, key).toEqual([])
        expect(grid, key).toEqual(key === "'1'" ? [['1', expected.at(-1)![1]], ['2', ''], expected.at(-1)] : expected)
      }
    } finally {
      await f.dispose()
    }
  })
}
