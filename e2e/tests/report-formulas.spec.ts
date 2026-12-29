// 报表 Sprint 3 验收（#594，R-38）：CR-008 §5.5 的全部正例和反例。正例在三种示例库上都等于用 SQL 另算的值；反例在保存和
// 预览时都拦下，每个原因码在页面上核对说明、改法和定位（PRD US-96）。
import { expect, test, type Dialog, type Locator, type Page } from '@playwright/test'
import { expectError } from '../support/api'
import { uniq, type SampleDb } from '../support/env'
import { fieldId } from '../support/pivot'
import {
  createReportApi,
  readReportTable,
  selectGridCell,
  setCellFieldInUi,
  type ReportCellDto,
  type ReportTemplateDto,
} from '../support/report'
import {
  exportReport,
  onDatasets,
  orders,
  refusedSamples,
  reportSample,
  reportTemplate,
  shown,
  type SampleDatasets,
} from '../support/reportCases'
import {
  answerBox,
  formulaInput,
  gridCell,
  linkInUi,
  openReportView,
  previewInDesigner,
  saveInDesigner,
  saveRefusedInDesigner,
  typeFormulaInUi,
} from '../support/reportDesigner'
import {
  exact,
  expectedT3,
  filled,
  formulaCell,
  previewed,
  previewReport,
  reportAuthor,
  runningSums,
  sumOf,
  withCells,
} from '../support/reportFormulas'
import { uiLogin } from '../support/ui'
import { xlsxCell } from '../support/xlsx'

test.use({ actionTimeout: 15_000 })

const DBS: readonly SampleDb[] = ['pg', 'mysql', 'mariadb']

const sampleOn = (name: string, datasets: SampleDatasets) => onDatasets(reportSample(name).template, datasets)

/** Lines of a grid by the texts of their first columns. */
function byKey(lines: string[][], keys: number): Record<string, string[]> {
  const map = Object.fromEntries(lines.map((l) => [l.slice(0, keys).join(' / '), l.slice(keys)]))
  expect(Object.keys(map), 'each group once').toHaveLength(lines.length)
  return map
}

// ---------- CR-008 §5.5.2, §5.5.3: two levels ----------

/** The sample with every function of §5.5.1 that takes a cell, in the row of a city, of a region and of the total. */
async function checkTwoLevels(show: (t: ReportTemplateDto) => Promise<string[][]>, datasets: SampleDatasets): Promise<void> {
  const grid = await show(withCells(sampleOn('valid/formula-two-level-totals', datasets), [
    formulaCell('H3', 'PREV_ROW(C3)'),
    formulaCell('I3', 'SUM(C3, ALL)'),
    formulaCell('J3', 'AVG(C3, ALL)'),
    formulaCell('J4', 'AVG(C3)', 'A3'),
    formulaCell('K3', '-C3 * 2 / 4'),
    formulaCell('K4', 'SUM(K3)', 'A3'),
    formulaCell('K5', 'SUM(K4)'),
    formulaCell('L3', 'ROUND(ABS(-C3) / 7, 2)'),
    formulaCell('L4', 'RUNNING(C4)', 'A3'),
    formulaCell('L5', 'AVG(C4)'),
    formulaCell('M4', 'PREV_ROW(C4)', 'A3'),
    formulaCell('M5', 'MIN(C3)'),
    formulaCell('N4', 'MAX(C3, ALL)', 'A3'),
    formulaCell('N5', 'COUNT(C3, ALL)'),
    formulaCell('O3', 'MIN(C3, ALL)'),
    formulaCell('P3', 'COUNT(C3, ALL)'),
    formulaCell('Q3', 'MAX(C3, ALL)'),
  ]))
  type City = { region: string; city: string | null; amount: string; customers: number; of_region: string; of_all: string; half: string; seventh: string }
  type Region = { region: string | null; amount: string; customers: number; cities: number; min: string; max: string; avg: string; half: string }
  const base = `SELECT region, city, sum(amount) AS a, count(DISTINCT customer_name) AS c FROM {orders}
    WHERE extract(year FROM order_date) = 2026 GROUP BY region, city`
  const cities = orders<City>(
    `SELECT region, city, ${exact('a')} AS amount, c AS customers, ${exact('a / sum(a) OVER (PARTITION BY region)')} AS of_region,
       ${exact('a / sum(a) OVER ()')} AS of_all, ${exact('-a / 2')} AS half, trim_scale(round(a / 7, 2))::text AS seventh FROM (${base}) b`,
  )
  const regions = orders<Region>(
    `SELECT b.region, ${exact('sum(a)')} AS amount, count(*) AS cities, ${exact('min(a)')} AS min, ${exact('max(a)')} AS max,
       ${exact('avg(a)')} AS avg, ${exact('-sum(a) / 2')} AS half,
       (SELECT count(DISTINCT customer_name) FROM {orders} o
         WHERE extract(year FROM order_date) = 2026 AND (b.region IS NULL OR o.region = b.region)) AS customers
     FROM (${base}) b GROUP BY ROLLUP (b.region)`,
  )
  const all = regions.find((r) => r.region === null)!
  // CR-008: three cities have 32.6 %, 29.4 % and 34.2 % of 542662.7; the customers of the cities would add up to 48, not 12.
  const east = regions.find((r) => r.region === '华东')!
  expect([east.amount, east.customers]).toEqual(['542662.7', 12])
  expect(cities.filter((c) => c.region === '华东').reduce((n, c) => n + c.customers, 0)).toBe(48)

  const [, , ...lines] = grid // row 1 of the sample is blank
  const total = lines.pop()!
  // The region is not merged into the row of its subtotal.
  const subtotals = lines.flatMap((l, i) => (l[1] === '小计' ? [[lines[i - 1][0], ...l.slice(1)]] : []))
  const rows = lines.filter((l) => l[1] !== '小计')
  expect([rows.length, subtotals.length]).toEqual([cities.length, regions.length - 1])
  expect(byKey(subtotals.map((l) => [l[0], ...l.slice(2, 11)]), 1)).toEqual(Object.fromEntries(
    regions.filter((r) => r.region !== null).map((r) => [r.region,
      // C..K: total cell, customers, SUM, COUNT, blank, MIN, MAX, AVG, sum of a formula
      [r.amount, shown(r.customers), r.amount, shown(r.cities), '', r.min, r.max, r.avg, r.half]]),
  ))
  const regionAmounts = subtotals.map((l) => l[2])
  expect(subtotals.map((l) => l.slice(11))).toEqual(
    regionAmounts.map((_, i) => [runningSums(regionAmounts)[i], regionAmounts[i - 1] ?? '', all.max, '', '', '']),
  )
  for (const region of new Set(rows.map((l) => l[0]))) {
    const own = rows.filter((l) => l[0] === region)
    const expected = byKey(cities.filter((c) => c.region === region).map((c) => [shown(c.city), c.amount, shown(c.customers), c.of_region,
      c.of_all, c.half, c.seventh]), 1)
    expect(byKey(own.map((l) => [l[1], l[2], l[3], l[4], l[6], l[10], l[11]]), 1), region).toEqual(expected)
    const amounts = own.map((l) => l[2])
    expect(own.map((l) => [l[5], l[7]]), `${region}: running sum and row before start again`).toEqual(
      amounts.map((_, i) => [runningSums(amounts)[i], amounts[i - 1] ?? '']),
    )
    // SUM, AVG, MIN, COUNT and MAX of the whole table, in the row of every city
    expect(new Set(own.map((l) => [l[8], l[9], l[14], l[15], l[16]].join(' ')))).toEqual(
      new Set([[all.amount, all.avg, all.min, all.cities, all.max].join(' ')]),
    )
  }
  const [average] = orders<{ avg: string }>(`SELECT ${exact('avg(a)')} AS avg FROM (SELECT sum(a) AS a FROM (${base}) b GROUP BY region) r`)
  expect(total).toEqual(['总计', '', all.amount, '', all.amount, shown(all.cities), '', '', '', '', all.half, average.avg, all.min, shown(all.cities), '', '', ''])
}

// ---------- CR-008 §5.5.5 ----------

/** Regions down, quarters to the right, with a direction for each of the functions. */
async function checkCrosstab(show: (t: ReportTemplateDto) => Promise<string[][]>, datasets: SampleDatasets): Promise<void> {
  const across = (place: string, formula: string): ReportCellDto =>
    ({ ...formulaCell(place, formula), upParent: { mode: 'CELL', cellId: 'c-c2' } })
  const [, quarters, , ...lines] = await show(withCells(sampleOn('valid/formula-crosstab-prev-period', datasets), [
    across('E4', 'RUNNING(C4, C2)'),
    across('F4', 'RUNNING(C4, A4)'),
    across('G4', 'PREV_PERIOD(C4, C2, 4)'),
    across('H4', 'PREV_ROW(C4, A4)'),
  ]))
  const expected = orders<{ region: string; quarter: string; amount: string; change: string | null; total: string; last_year: string | null }>(
    `WITH q AS (SELECT region, date_trunc('quarter', order_date)::date AS quarter, sum(amount) AS a FROM {orders} GROUP BY 1, 2)
     SELECT q.region, q.quarter, ${exact('q.a')} AS amount, ${exact('q.a / p.a - 1')} AS change,
       ${exact('(SELECT sum(b.a) FROM q b WHERE b.region = q.region AND b.quarter <= q.quarter)')} AS total, ${exact('y.a')} AS last_year
     FROM q LEFT JOIN q p ON p.region = q.region AND p.quarter = q.quarter - interval '3 months'
       LEFT JOIN q y ON y.region = q.region AND y.quarter = q.quarter - interval '12 months'`,
  )
  const names = [...new Set(expected.map((e) => e.quarter))].sort()
  expect(names).toHaveLength(8)
  expect(quarters.slice(2).filter((_, i) => i % 6 === 0)).toEqual(names)
  expect(new Set(lines.map((l) => l[0]))).toEqual(new Set(expected.map((e) => e.region)))
  for (const [i, quarter] of names.entries()) {
    const own = lines.map((l) => [l[0], ...l.slice(2 + i * 6, 8 + i * 6)])
    const amounts = own.map((l) => l[1])
    expect(byKey(own, 1), quarter).toEqual(Object.fromEntries(own.map(([region], row) => {
      const e = expected.find((x) => x.region === region && x.quarter === quarter)!
      return [region, [e.amount, shown(e.change), e.total, runningSums(amounts)[row], shown(e.last_year), amounts[row - 1] ?? '']]
    })))
  }
  // CR-008: +25.4 % in the last quarter of 2024, nothing before the first one.
  const east = lines.find((l) => l[0] === '华东')!
  expect(east.slice(2, 4)).toEqual(['254143.3', ''])
  expect(east.slice(8, 10)).toEqual(['318795.2', '0.25439152'])
}

async function checkYearOverYear(show: (t: ReportTemplateDto) => Promise<string[][]>, datasets: SampleDatasets): Promise<void> {
  const [, ...lines] = await show(sampleOn('valid/formula-year-over-year', datasets))
  const expected = orders<{ month: string; amount: string; change: string | null }>(
    `WITH m AS (SELECT date_trunc('month', order_date)::date AS month, sum(amount) AS a FROM {orders} GROUP BY 1)
     SELECT m.month, ${exact('m.a')} AS amount, ${exact('m.a / y.a - 1')} AS change
     FROM m LEFT JOIN m y ON y.month = m.month - interval '12 months' ORDER BY m.month`,
  ).map((e) => [e.month, e.amount, shown(e.change)])
  expect(lines).toEqual(expected)
  expect(lines.map((l) => l[2] === '')).toEqual([...Array<boolean>(12).fill(true), ...Array<boolean>(12).fill(false)])
  expect(lines.at(-1)).toEqual(['2026-06-01', '333891.7', '-0.0234652'])
}

/** All cities and categories: 6 of 72 have a month without orders between others, and the change after it is blank. */
async function checkMissingMonths(show: (t: ReportTemplateDto) => Promise<string[][]>, datasets: SampleDatasets): Promise<void> {
  const sample = sampleOn('valid/formula-missing-month', datasets)
  const city = fieldId(datasets.orders, 'city')
  const template: ReportTemplateDto = {
    ...sample,
    rowCount: 2, columnCount: 6,
    sources: [{ ...sample.sources[0], filters: sample.sources[0].filters!.slice(0, 1) }],
    cells: [
      { id: 'c-a2', row: 2, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's1', fieldId: city } },
      ...sample.cells.filter((c) => c.row === 2 && c.content.type !== 'FORMULA').map((c) => ({ ...c, id: `c-${'bcde'[c.column - 1]}2`, column: c.column + 1 })),
      formulaCell('E2', 'D2 / PREV_PERIOD(D2) - 1'),
      formulaCell('F2', 'RUNNING(D2)'),
    ],
  }
  const [, ...lines] = await show(template)
  const expected = orders<{ city: string | null; category: string; month: string; amount: string; change: string | null; total: string }>(
    `WITH m AS (SELECT coalesce(city, '') AS city, category, date_trunc('month', order_date)::date AS month, sum(amount) AS a
       FROM {orders} WHERE extract(year FROM order_date) = 2026 GROUP BY 1, 2, 3)
     SELECT m.city, m.category, m.month, ${exact('m.a')} AS amount, ${exact('m.a / p.a - 1')} AS change,
       ${exact('sum(m.a) OVER (PARTITION BY m.city, m.category ORDER BY m.month)')} AS total
     FROM m LEFT JOIN m p ON p.city = m.city AND p.category = m.category AND p.month = m.month - interval '1 month'`,
  )
  expect(byKey(lines, 3)).toEqual(byKey(expected.map((e) => [shown(e.city), e.category, e.month, e.amount, shown(e.change), e.total]), 3))

  const [gaps] = orders<{ all: number; gaps: number }>(
    `SELECT count(*) AS all, count(*) FILTER (WHERE months < 1 + extract(month FROM last) - extract(month FROM first)) AS gaps
     FROM (SELECT count(DISTINCT date_trunc('month', order_date)) AS months, min(order_date) AS first, max(order_date) AS last
       FROM {orders} WHERE extract(year FROM order_date) = 2026 GROUP BY city, category) g`,
  )
  expect(gaps, 'SQL agrees with CR-008').toEqual({ all: 72, gaps: 6 })
  const chengdu = lines.filter((l) => l[0] === '成都' && l[1] === '存储').map((l) => [l[2], l[4]])
  expect(chengdu.slice(0, 3), 'no February; not +40 % from January').toEqual([
    ['2026-01-01', ''], ['2026-03-01', ''], ['2026-04-01', '-0.00179019'],
  ])
}

async function checkDetailRows(show: (t: ReportTemplateDto) => Promise<string[][]>, datasets: SampleDatasets): Promise<void> {
  const [, ...lines] = await show(sampleOn('valid/formula-detail-rows', datasets))
  const total = lines.pop()!
  const where = `WHERE region = '华东' AND to_char(order_date, 'YYYY-MM') = '2026-06'`
  type Line = { city: string | null; order_id: number; quantity: number; amount: string; product: string }
  const rows = orders<Line>(
    `SELECT city, order_id, quantity, ${exact('amount')} AS amount, ${exact('quantity * amount')} AS product
     FROM {orders} ${where} ORDER BY order_date, order_id`,
  )
  const cities = [...new Set(lines.map((l) => l[0]))]
  expect(new Set(cities)).toEqual(new Set(rows.map((r) => shown(r.city))))
  expect(lines).toEqual(cities.flatMap((city) => {
    const own = rows.filter((r) => shown(r.city) === city)
    const sums = runningSums(own.map((r) => r.amount))
    const place = city === '' ? '未填城市' : city === '上海' ? '本地' : '外地'
    return own.map((r, i) => [city, shown(r.order_id), shown(r.quantity), r.amount, r.product, own[i - 1]?.amount ?? '', sums[i], place])
  }))
  const [sums] = orders<{ product: string; n: number; avg: string }>(
    `SELECT ${exact('sum(quantity * amount)')} AS product, count(*) AS n, ${exact('avg(amount)')} AS avg FROM {orders} ${where}`,
  )
  expect(total.slice(4, 7)).toEqual([sums.product, shown(sums.n), sums.avg])
}

// ---------- CR-008 §5.5.4, §5.5.6: one side is empty ----------

async function checkEmptySide(show: (t: ReportTemplateDto) => Promise<string[][]>, datasets: SampleDatasets): Promise<void> {
  const increment = sampleOn('valid/formula-increment-with-ifnull', datasets)
  const grid = await show(withCells(increment, [
    formulaCell('I3', 'C3 - D3'),
    formulaCell('I4', 'COUNT(I3)'),
    formulaCell('J3', 'IF(C3 > D3, "涨", "跌")'),
    formulaCell('J4', 'C4 - D4'),
    formulaCell('K3', 'IF(ISNULL(C3), "无", "有")'),
    formulaCell('K4', 'AVG(C3)'),
    formulaCell('L3', 'D3 / G3'),
    formulaCell('L4', 'MIN(I3)'),
    formulaCell('M3', 'IFNULL(C3, 0)'),
    formulaCell('M4', 'AVG(M3)'),
    formulaCell('N3', 'C3 / (D3 - D3)'),
    formulaCell('N4', 'MAX(N3)'),
    formulaCell('O3', 'RUNNING(H3)'),
    formulaCell('O4', 'COUNT(N3)'),
  ]))
  const t3 = expectedT3('2026-06', 'stored', '华中')
  expect(t3.regions['华中']).toEqual(['赵 "老" 经理', '', '69414.7', '', '', '0'])
  const [, , ...lines] = grid
  const total = lines.pop()!
  expect(byKey(lines.map((l) => l.slice(0, 7)), 1)).toEqual(t3.regions)
  expect(total.slice(1, 7)).toEqual(t3.total)
  type Row = { region: string; increase: string; both: string | null; up: boolean | null; per: string | null; amount: string }
  const rows = orders<Row>(
    `WITH s AS (SELECT region, sum(amount) FILTER (WHERE to_char(order_date, 'YYYY-MM') = '2026-06' AND region <> '华中') AS c,
         sum(amount) FILTER (WHERE to_char(order_date, 'YYYY-MM') = '2026-05') AS d,
         count(DISTINCT customer_name) FILTER (WHERE to_char(order_date, 'YYYY-MM') = '2026-06' AND region <> '华中') AS g
       FROM {orders} GROUP BY region)
     SELECT region, ${exact('coalesce(c, 0) - coalesce(d, 0)')} AS increase, ${exact('c - d')} AS both, c > d AS up,
       ${exact('d / nullif(g, 0)')} AS per, ${exact('coalesce(c, 0)')} AS amount FROM s`,
  )
  const running = runningSums(lines.map((l) => l[7]))
  expect(byKey(lines.map((l) => [l[0], ...l.slice(7)]), 1)).toEqual(Object.fromEntries(rows.map((r) => [r.region, [
    r.increase, shown(r.both),
    // A comparison with nothing is nothing, and neither branch of `IF`.
    r.up === null ? '' : r.up ? '涨' : '跌',
    r.up === null ? '无' : '有', shown(r.per), r.amount,
    '', running[lines.findIndex((l) => l[0] === r.region)],
  ]])))
  const known = rows.flatMap((r) => (r.both === null ? [] : [Number(r.both)]))
  const withData = rows.filter((r) => r.both !== null).map((r) => r.amount)
  const difference = '-46844.9'
  // SUM(H3), COUNT(I3), C4 - D4, AVG without the region that has nothing, MIN likewise, AVG with it as 0, all blank
  expect(total.slice(7)).toEqual([
    difference, '4', difference, shown(Math.round((Number(sumOf(withData)) / 4) * 1e8) / 1e8), shown(Math.min(...known)),
    shown(Math.round((Number(sumOf(withData)) / 5) * 1e8) / 1e8), '', '0',
  ])

  // Not a single order this month: totals and shares are blank, counts are 0, nothing is divided by 0.
  const nothing = structuredClone(increment)
  nothing.sources.find((s) => s.name === '本月')!.filters!.at(-1)!.operator = 'EQ'
  nothing.sources.find((s) => s.name === '本月')!.filters!.at(-1)!.values = ['没有的区域']
  const [, , ...empty] = await show(withCells(nothing, [formulaCell('I4', 'SUM(C3)'), formulaCell('J4', 'COUNT(C3)')]))
  const [, , cur, prev, change, , customers, increase, sum, count] = empty.pop()!
  expect([cur, prev, change, customers, increase, sum, count]).toEqual(['', '328788.5', '', '0', '-328788.5', '', '0'])
  expect(empty.map((l) => [l[2], l[4], l[5], l[6]])).toEqual(empty.map(() => ['', '', '', '0']))
}

test.describe('报表 Sprint 3：公式的正例，三库一致 (#594)', () => {
  for (const db of DBS) {
    test(`#594 US-96 ${db}：两级分组的占比、小计、累计和汇总函数，交叉表沿季度取上一期，同比，缺月为空，明细行公式，一边为空，都等于 SQL 另算的值`, async () => {
      const f = await reportAuthor(`e2e-fx-${db}-`)
      try {
        const datasets = await f.source(db)
        const show = async (template: ReportTemplateDto) => (await previewed(f.api, template)).grid
        for (const [name, check] of [
          ['§5.5.2、§5.5.3 两级分组', checkTwoLevels],
          ['§5.5.5 交叉表', checkCrosstab],
          ['§5.5.5 同比', checkYearOverYear],
          ['§5.5.5 缺月', checkMissingMonths],
          ['§5.5.4 明细行', checkDetailRows],
          ['§5.5.4、§5.5.6 一边为空', checkEmptySide],
        ] as const) {
          await test.step(name, () => check(show, datasets))
        }
      } finally {
        await f.dispose()
      }
    })
  }

  test('#594 US-96/97 §5.5.6、§5.5.7 精度、四舍五入、文字比较区分大小写；公式算出的 HTML 和“=1+1”在页面、文件里都只是文字；同比导出后是数字，头 12 个月为空', async ({
    page,
  }) => {
    const f = await reportAuthor('e2e-fp-')
    try {
      const html = '<img src=x onerror="window.hacked=1">'
      const cases: [formula: string, value: string][] = [
        ['1 / 3', '0.33333333'],
        ['2 / 3', '0.66666667'],
        ['1 / 3 * 3', '1'],
        ['IF(1 / 3 = 0.33333333, 1, 0)', '0'],
        ['0.1 + 0.2', '0.3'],
        ['100000 / 3', '33333.33333333'],
        ['1 / 1000000', '0.000001'],
        ['ROUND(2.5, 0)', '3'],
        ['ROUND(-2.5, 0)', '-3'],
        ['ROUND(1.005, 2)', '1.01'],
        ['2 + 3 * 4 - 6 / 2', '11'],
        ['-(1 - 3) * 2', '4'],
        ['1 / 0', ''],
        ['ISNULL(1 / 0)', '是'],
        ['IF(1 / 0 > 1, "是", "否")', ''],
        ['IFNULL(1 / 0, 5)', '5'],
        ['IF("East" = "east", 1, 0)', '0'],
        ['IF(1 <> 2, IF(2 >= 2, IF(1 <= 0, 1, 7), 2), 3)', '7'],
        // Each comparison with a smaller, the same and a greater number, as the hundreds, tens and ones.
        ...([['=', '10'], ['<>', '101'], ['<', '100'], ['<=', '110'], ['>', '1'], ['>=', '11']] as const).map(([op, value]): [string, string] => [
          `IF(1 ${op} 2, 100, 0) + IF(2 ${op} 2, 10, 0) + IF(3 ${op} 2, 1, 0)`, value,
        ]),
        ['IF(1 = 1, "=1+1", "")', '=1+1'],
        [`IF(1 = 1, "${html.replaceAll('"', '""')}", "")`, html],
      ]
      const report = await createReportApi(f.api, {
        templateVersion: 1, rowCount: cases.length, columnCount: 1, sources: [],
        cells: cases.map(([formula], i) => formulaCell(`A${i + 1}`, formula)),
      }, uniq('公式-'))
      await uiLogin(page, f.user.username, f.user.password)
      const onPage = await readReportTable(await openReportView(page, report.id))
      expect(onPage.matrix.map((l) => l[0])).toEqual(cases.map(([, value]) => value))
      await expect(page.getByTestId('report-table').locator('img')).toHaveCount(0)
      expect(await page.evaluate(() => 'hacked' in window)).toBe(false)
      const file = await exportReport(f.api, report.id)
      for (const [i, [formula, value]] of cases.entries()) {
        const text = /^(是|=1\+1|<img.*)$/.test(value)
        const cell = xlsxCell(file.sheet, i + 1, 1)
        expect(cell.type, formula).toBe(value === '' ? 'blank' : text ? 'text' : 'number')
        // Excel keeps 15 digits.
        if (value !== '') expect(cell.value, formula).toEqual(text ? value : Number(Number(value).toPrecision(15)))
        if (value.startsWith('=')) expect(cell.quotePrefix, 'stays a text when it is edited').toBe(true)
      }

      const { orders: dataset, regions } = await f.source('pg')
      const yearly = await createReportApi(f.api, sampleOn('valid/formula-year-over-year', { orders: dataset, regions }), uniq('同比-'))
      const { sheet, table } = await exportReport(f.api, yearly.id, undefined, [1, 1])
      expect(table.rowCount).toBe(25)
      const types = table.matrix.slice(1).map((_, i) => xlsxCell(sheet, i + 2, 3))
      expect(types.map((c) => c.type)).toEqual([...Array<string>(12).fill('blank'), ...Array<string>(12).fill('number')])
      expect(types.at(-1)!.value).toBe(-0.0234652)
    } finally {
      await f.dispose()
    }
  })
})

// ---------- Refused when saving ----------

/** What the contract samples in `invalid/` are examples of, by section of CR-008; compared with the directory below. */
const MISTAKES = {
  '§5.4 来源关联': [
    'link-missing', 'link-missing-second-level', 'link-own-source', 'link-target-missing', 'link-target-not-group', 'link-duplicate',
    'link-field-not-found', 'link-type-mismatch', 'link-type-mismatch-date-datetime', 'under-detail-other-source',
  ],
  '§5.5.2 直接引用': ['reference-ambiguous-subtotal', 'reference-ambiguous-other-block', 'reference-not-found', 'reference-to-text-cell'],
  '§5.5.3 汇总函数': ['only-one-copy', 'only-one-copy-all', 'not-summable-count-distinct', 'not-summable-average-of-distinct'],
  '§5.5.4 可不可以相加': [
    'not-summable-empty-side', 'not-summable-empty-side-running', 'not-summable-ifnull-outside', 'not-summable-nested',
    'not-summable-running-count-distinct', 'not-summable-count-distinct-behind-ifnull', 'not-summable-ratio',
    'not-summable-coarser-reference', 'not-summable-max',
  ],
  '§5.5.5 上一期、累计': [
    'use-prev-period', 'direction-required', 'direction-invalid', 'direction-without-expansion', 'period-required', 'running-desc',
  ],
  '§5.5.6 类型': ['type-mismatch-comparison', 'type-mismatch-if-branches', 'type-mismatch-max-of-text', 'type-mismatch-text-in-arithmetic'],
  '§5.5.7 语法和上限': [
    'formula-aggregate-of-expression', 'formula-no-such-function', 'formula-round-digits', 'formula-too-deep', 'formula-too-long',
    'formula-nul', 'formula-cycle', 'formula-expand', 'formula-parent-required',
  ],
}

interface Problem { reason: string; cellId?: string; relatedCellId?: string; sourceId?: string; path?: string; message: string }

test.describe('报表 Sprint 3：公式和来源关联的反例 (#594)', () => {
  test('#594 US-96 CR-008 §5.4、§5.5 的反例，保存、修改和预览都返回 422，恰好一个问题，指出原因、格子、关联格和来源；报表没有变化', async () => {
    const f = await reportAuthor('e2e-fn-')
    try {
      const datasets = await f.source('pg')
      const harmless = await createReportApi(f.api, sampleOn('valid/formula-year-over-year', datasets), uniq('e2e-fn-'))
      const before = await reportTemplate(f.api, harmless.id)
      const refused = async (template: ReportTemplateDto, expected: Partial<Problem>): Promise<void> => {
        const name = uniq('e2e-fn-refused-')
        for (const res of [
          await f.api.post('/api/reports', { name, template }),
          await f.api.put(`/api/reports/${harmless.id}`, { name, description: null, template, version: harmless.version }),
          await previewReport(f.api, template),
        ]) {
          const error = await expectError(res, 422, 'REPORT_INVALID')
          const { problems } = error.details as { problems: Problem[] }
          expect(problems).toEqual([expect.objectContaining(expected)])
          expect(error.message).toBe(problems[0].message)
        }
        expect(await (await f.api.get(`/api/reports?q=${name}`)).json(), 'not saved').toMatchObject({ total: 0 })
      }
      const listed = Object.values(MISTAKES).flat().sort()
      // Conditional formats on formula cells are about the condition, not the formula: #679 covers them.
      const conditions = refusedSamples('CONDITION')
      expect(listed, 'every refused sample for links and formulas is in MISTAKES, once')
        .toEqual(refusedSamples('LINKS', 'FORMULA').filter((name) => !conditions.includes(name)))
      for (const [section, samples] of Object.entries(MISTAKES)) {
        for (const name of samples) {
          await test.step(`${section}：${name}`, async () => {
            const sample = reportSample(`invalid/${name}`)
            await refused(onDatasets(sample.template, datasets), sample.expect as Partial<Problem>)
          })
        }
      }
      // Periods from 1 to 366.
      for (const periods of [0, 367, 1.5]) {
        await refused(withCells(before, [formulaCell('C2', `B2 / PREV_PERIOD(B2, ${periods}) - 1`)]), { reason: 'FORMULA_SYNTAX', cellId: 'c-c2' })
      }
      expect(await reportTemplate(f.api, harmless.id)).toEqual(before)
    } finally {
      await f.dispose()
    }
  })

  /** What the page says about the only problem, and that its buttons select the cells. */
  async function expectExplained(
    page: Page, item: Locator, expected: { label: string; message: string; advice: string; cell?: string; related?: string },
  ): Promise<void> {
    const { label, message, advice, cell, related } = expected
    await expect(item.locator('[data-test="save-problem-reason"]')).toHaveText(label)
    await expect(item).toContainText(message)
    await expect(item.locator('[data-test="save-problem-advice"]')).toContainText(advice)
    if (cell) await expect(gridCell(page, cell)).toHaveClass(/report-design-grid__cell--error/)
    for (const [button, coord] of [['problem-locate', cell], ['problem-locate-related', related]] as const) {
      const locate = item.locator(`[data-test="${button}"]`)
      if (!coord) {
        await expect(locate).toHaveCount(0)
        continue
      }
      await selectGridCell(page, 'B1')
      await locate.click()
      // `C2:D2` when it is merged
      await expect(page.locator('[data-test="selected-coord"]')).toHaveText(new RegExp(`^${coord}(:|$)`))
    }
  }

  async function openDesigner(page: Page, id: number): Promise<void> {
    await page.goto(`/reports/${id}/edit`)
    await expect(gridCell(page, 'A2')).toBeVisible()
    await expect(page.locator('[data-test="active-source-card"] [data-test="add-source-filter-select"]')).toBeVisible()
  }

  /**
   * Shows the designer another template than the saved one, for mistakes that it does not let one make, like in a report
   * saved through the API. Saving goes to the backend as usual.
   */
  async function openChanged(page: Page, id: number, change: (t: ReportTemplateDto) => ReportTemplateDto | void): Promise<void> {
    const url = `**/api/reports/${id}/template`
    await page.unroute(url)
    await page.route(url, async (route) => {
      const answer = await route.fetch()
      const body = (await answer.json()) as { template: ReportTemplateDto }
      body.template = change(body.template) ?? body.template
      await route.fulfill({ response: answer, json: body })
    })
    // "Leave the page?", unless nothing was changed.
    const leave = (d: Dialog) => void d.accept()
    page.on('dialog', leave)
    await openDesigner(page, id)
    page.off('dialog', leave)
    const description = '[data-test="report-description-input"]'
    await page.locator(`textarea${description}, input${description}, ${description} textarea, ${description} input`).fill('改一处')
  }

  test('#594 US-96 设计页：模板结构类的报错（关联重复、字段不存在、公式格设了扩展、缺父格、含空字符、明细格下放别的来源）也有说明、改法和定位', async ({
    page,
  }) => {
    test.setTimeout(90_000)
    const f = await reportAuthor('e2e-fs-')
    try {
      const datasets = await f.source('pg')
      const report = await createReportApi(f.api, sampleOn('valid/formula-year-over-year', datasets), uniq('结构-'))
      await uiLogin(page, f.user.username, f.user.password)
      for (const [name, reason, expected] of [
        ['link-duplicate', 'DUPLICATE', { label: '存在重复配置', message: '第 2 个来源 有两条到 A2 的关联，请删掉一条', advice: '同一来源对同一个分组格的关联是否重复' }],
        ['link-field-not-found', 'FIELD_NOT_FOUND', { label: '字段不存在', message: '来源“本月”', advice: '来源关联中重新选择有效字段' }],
        ['formula-expand', 'EXPAND_INVALID', { label: '扩展方向与取法不符', message: 'A2', advice: '公式格和文字格必须设为「不扩展」', cell: 'A2' }],
        ['formula-parent-required', 'PARENT_REQUIRED', {
          label: '扩展块内的格子缺少父格', message: 'D2', advice: 'A2 向下展开的块占第 2 行，请给 D2 指定这个块里的左父格', cell: 'D2', related: 'A2',
        }],
        ['formula-nul', 'INVALID_STRUCTURE', { label: '模板结构有误', message: 'C2', advice: '不能含空字符', cell: 'C2' }],
        ['under-detail-other-source', 'UNDER_DETAIL', {
          label: '明细格下不能再放分组、明细或汇总', message: 'B2', advice: '只能放同一来源的取值格', cell: 'B2', related: 'A2',
        }],
      ] as const) {
        await test.step(`${name} → ${reason}`, async () => {
          const template = sampleOn(`invalid/${name}`, datasets)
          // B1 is the cell to come back from.
          await openChanged(page, report.id, () => ({ ...template, columnCount: Math.max(2, template.columnCount) }))
          await expectExplained(page, await saveRefusedInDesigner(page, reason), expected)
        })
      }
    } finally {
      await f.dispose()
    }
  })

  test('#594 US-96 设计页：引用不唯一、只有一份、不能相加、方向、上一期、循环、类型、引用已删，逐个核对说明、改法和定位；写不完整的公式在输入框里就指出位置', async ({
    page,
  }) => {
    test.setTimeout(150_000)
    const f = await reportAuthor('e2e-fd-')
    try {
      const datasets = await f.source('pg')
      const levels = await createReportApi(f.api, sampleOn('valid/formula-two-level-totals', datasets), uniq('两级-'))
      const crosstab = await createReportApi(f.api, sampleOn('valid/formula-crosstab-prev-period', datasets), uniq('交叉-'))
      await uiLogin(page, f.user.username, f.user.password)
      const refused = async (cell: string, formula: string, reason: string, expected: Omit<Parameters<typeof expectExplained>[2], 'cell'>) => {
        await test.step(`${cell} = ${formula} → ${reason}`, async () => {
          await typeFormulaInUi(page, cell, formula)
          await expectExplained(page, await saveRefusedInDesigner(page, reason), { cell, ...expected })
        })
      }

      await openDesigner(page, levels.id)
      await refused('E4', 'C3', 'REFERENCE_AMBIGUOUS', {
        label: '引用的格子不止一份', message: '这里 C3 可能有多份，请改用 SUM(C3)，或改为引用父格是 A3 的汇总格', advice: '请用 SUM 等函数汇总它', related: 'C3',
      })
      await refused('E4', 'SUM(D3)', 'NOT_SUMMABLE', {
        label: '这些值不能逐行相加', message: 'D3 不能按行相加，加起来不等于真实的合计，请改用汇总格', advice: '请改用汇总格直接从数据里算', related: 'D3',
      })
      await typeFormulaInUi(page, 'E4', 'SUM(C3)')
      await refused('E3', 'C3 / SUM(C3)', 'ONLY_ONE_COPY', {
        label: '汇总的格子只有一份', message: 'C3 在这里只有一份，不用汇总，是不是要写 SUM(C3, ALL)', advice: '算占比请除以小计格、合计格', related: 'C3',
      })
      await refused('E3', 'RUNNING(C3, A3)', 'DIRECTION_INVALID', {
        label: '方向写得不对', message: 'C3 不能沿 A3 的方向找，方向只能是 B3', advice: '方向只能写被引用格子最近的那个左父格或上父格', related: 'A3',
      })
      await refused('E3', 'PREV_PERIOD(C3)', 'PERIOD_REQUIRED', {
        label: '取上一期只能沿日期分组', message: 'B3 不是带时间粒度的日期分组，要取上一行请改用 PREV_ROW(C3, B3)', advice: '请改用 PREV_ROW', related: 'B3',
      })
      await refused('E3', 'A3 * 2', 'TYPE_MISMATCH', {
        label: '公式里的数据类型不对', message: '“*”只能用在数字上，A3 是文字', advice: '加减乘除和求和只能用数字', related: 'A3',
      })
      await refused('E3', 'C3 + PREV_ROW(E3)', 'FORMULA_CYCLE', {
        label: '公式循环引用', message: '引用了自己，请改用其他格子', advice: '请修改其中一个公式', related: 'E3',
      })

      // What cannot be read is said while typing, and nothing else can be done before it is right.
      await selectGridCell(page, 'E3')
      const input = formulaInput(page)
      const message = page.locator('[data-test="formula-message"]')
      await input.fill('C3 / PREV(C3)')
      await expect(message).toContainText('公式第 6 个字符有误')
      await expect(message).toContainText('PREV_PERIOD')
      await page.locator('[data-test="formula-go-to-problem"]').click()
      expect(await input.evaluate((el: HTMLTextAreaElement) => [el.selectionStart, el.selectionEnd])).toEqual([5, 9])
      await expect(page.locator('[data-test="formula-finish"]')).toBeDisabled()
      for (const button of ['insert-row-above', 'delete-col', 'clear-cell']) {
        await expect(page.locator(`[data-test="${button}"]`), button).toBeDisabled()
      }
      await input.fill('C3 / Z9')
      await expect(message).toContainText('表格里没有 Z9')
      await page.locator('[data-test="formula-cancel"]').click()
      await expect(input).toHaveValue('C3 + PREV_ROW(E3)')
      await typeFormulaInUi(page, 'E3', 'C3 / C4')

      // Deleting a cell that a formula refers to: the formula keeps what it had, and is refused.
      await typeFormulaInUi(page, 'E5', 'MAX(D3)')
      await selectGridCell(page, 'D3')
      await page.locator('[data-test="clear-cell"]').click()
      expect(await answerBox(page, '确定')).toContain('E5')
      await expectExplained(page, await saveRefusedInDesigner(page, 'REFERENCE_NOT_FOUND'), {
        label: '公式引用的格子不存在', message: '引用的格子不存在', advice: '请在公式里改为引用其他格子', cell: 'E5',
      })
      await selectGridCell(page, 'E5')
      await expect(page.locator('[data-test="formula-problem"]')).toContainText('引用的格子已经删除')
      await typeFormulaInUi(page, 'E5', 'SUM(E4)')
      await saveInDesigner(page)

      await openDesigner(page, crosstab.id)
      await refused('D4', 'PREV_PERIOD(C4)', 'DIRECTION_REQUIRED', {
        label: '没有写沿哪个方向取', message: 'C4 既向下又向右展开，请写明沿哪个方向，如 PREV_PERIOD(C4, C2)', advice: '请在函数里写明沿哪个扩展格', related: 'C4',
      })
      await refused('D4', 'PREV_ROW(C4, C2)', 'USE_PREV_PERIOD', {
        label: '日期分组要用 PREV_PERIOD', message: '中间缺一期时上一行不是上一期，请改用 PREV_PERIOD(C4, C2)', advice: '请改用 PREV_PERIOD', related: 'C2',
      })
      await gridCell(page, 'C2').click()
      await page.locator('[data-test="group-direction-select"]').click()
      await page.getByRole('option', { name: '降序' }).filter({ visible: true }).click()
      await refused('D4', 'RUNNING(C4, C2)', 'RUNNING_DESC', {
        label: '日期降序时不能累计', message: 'C2 是降序的日期分组', advice: '请把这个分组格改为升序', related: 'C2',
      })
      // Along the regions the order of the quarters does not matter.
      await typeFormulaInUi(page, 'D4', 'RUNNING(C4, A4)')
      await saveInDesigner(page)
    } finally {
      await f.dispose()
    }
  })

  test('#594 US-96 设计页：增长额一边为空时合计行 SUM 保存不了，照提示补 IFNULL 后得 −46,844.90；缺关联、关联类型不同、关联的分组格已删，核对说明、改法和定位', async ({
    page,
  }) => {
    test.setTimeout(120_000)
    const f = await reportAuthor('e2e-fl-')
    try {
      const datasets = await f.source('pg')
      const { template } = reportSample('valid/formula-increment-with-ifnull')
      const sample = onDatasets({ ...template, cells: template.cells.filter((c) => !['c-h3', 'c-h4'].includes(c.id)) }, datasets)
      const report = await createReportApi(f.api, sample, uniq('增长额-'))
      await uiLogin(page, f.user.username, f.user.password)
      await openDesigner(page, report.id)
      await typeFormulaInUi(page, 'H3', 'C3 - D3')
      await typeFormulaInUi(page, 'H4', 'SUM(H3)')
      const gap = {
        label: '这些值不能逐行相加', advice: 'IFNULL(C3, 0) - IFNULL(D3, 0)', cell: 'H4', related: 'H3',
        message: 'H3 里 C3、D3 可能没有数据，相加时会漏掉整行。请把 H3 里的 C3、D3 改成 IFNULL(C3, 0)、IFNULL(D3, 0)，或直接用合计格 C4、D4 计算',
      }
      await expectExplained(page, await saveRefusedInDesigner(page, 'NOT_SUMMABLE'), gap)
      // A preview does not show the wrong number either.
      await page.locator('[data-test="preview"]').click()
      const problem = page.locator('[data-test="preview-problem-item"]')
      await expect(problem).toContainText(gap.message)
      await expect(problem.locator('[data-test="preview-problem-advice"]')).toContainText(gap.advice)
      await selectGridCell(page, 'B1')
      await problem.locator('[data-test="preview-problem-locate"]').click()
      await expect(page.locator('[data-test="selected-coord"]')).toHaveText('H4')
      await expect(page.getByTestId('report-table')).toHaveCount(0)

      await typeFormulaInUi(page, 'H3', 'IFNULL(C3, 0) - IFNULL(D3, 0)')
      const grid = filled(await readReportTable(await previewInDesigner(page)))
      // The sum of what has both sides is +22569.8: it would even have the wrong sign.
      const [wrong] = orders<{ sum: string }>(
        `WITH s AS (SELECT region, sum(amount) FILTER (WHERE to_char(order_date, 'YYYY-MM') = '2026-06' AND region <> '华中') AS c,
           sum(amount) FILTER (WHERE to_char(order_date, 'YYYY-MM') = '2026-05') AS d FROM {orders} GROUP BY region)
         SELECT ${exact('sum(c - d)')} AS sum FROM s`,
      )
      expect(wrong.sum, 'SQL agrees with CR-008').toBe('22569.8')
      expect(grid.at(-1)![7]).toBe('-46844.9')
      await saveInDesigner(page)

      // Links.
      const linkField = page.locator('[data-test="cell-links"] [data-test="source-link-field"]')
      await selectGridCell(page, 'C3')
      await linkField.hover()
      await linkField.locator('.el-select__clear').click()
      const missing = await saveRefusedInDesigner(page, ['LINK_MISSING', 'LINK_MISSING'])
      for (const [i, cell] of ['C3', 'G3'].entries()) {
        await expectExplained(page, missing.nth(i), {
          label: '缺少来源关联', message: `${cell} 随 A3 重复，但它的来源“本月”没有关联到 A3`, advice: '请指定它的来源用哪个字段对上那个分组格',
          cell, related: 'A3',
        })
      }
      await selectGridCell(page, 'C3')
      await linkInUi(page, 'c-a3', fieldId(datasets.orders, 'region'))
      await saveInDesigner(page)

      // The group changes to a date: the designer keeps the links and asks to check them; the backend refuses both.
      await selectGridCell(page, 'A3')
      await setCellFieldInUi(page, fieldId(datasets.regions, 'opened_on'))
      await expect(page.locator('[data-test="link-review-item"]')).toHaveCount(1)
      const items = await saveRefusedInDesigner(page, ['LINK_TYPE_MISMATCH', 'LINK_TYPE_MISMATCH'])
      for (const [i, source] of ['本月', '上月'].entries()) {
        await expectExplained(page, items.nth(i), {
          label: '关联字段的类型不同', message: `来源“${source}”到 A3 的关联`, advice: '请改选同类型的字段', related: 'A3',
        })
      }

      // The designer cannot make these two: it drops the links of a deleted group and does not take such a formula.
      const broken = (change: (t: ReportTemplateDto) => void) => openChanged(page, report.id, change)
      await broken((t) => {
        t.sources[1].links!.push({ fieldId: fieldId(datasets.orders, 'city'), cellId: 'c-z9' })
      })
      await expectExplained(page, await saveRefusedInDesigner(page, 'LINK_INVALID'), {
        label: '来源关联指向的格子不对', message: '关联的分组格不存在，请重新选择或删掉这条关联', advice: '来源关联只能对上别的来源的分组格',
      })
      await broken((t) => {
        t.cells.find((c) => c.row === 3 && c.column === 8)!.content = { type: 'FORMULA', expression: 'PREV({c-c3})' }
      })
      await expectExplained(page, await saveRefusedInDesigner(page, 'FORMULA_SYNTAX'), {
        label: '公式写法有误', message: 'PREV_PERIOD', advice: '检查括号和引号是否成对、函数名和参数是否正确', cell: 'H3',
      })
      await selectGridCell(page, 'H3')
      await expect(page.locator('[data-test="formula-problem"]')).toContainText('公式第 1 个字符有误')
    } finally {
      await f.dispose()
    }
  })
})
