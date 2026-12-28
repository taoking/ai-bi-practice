// From frontend/: node scripts/check-wizard.mjs (JDK 21). Use the existing JUnit validator
// with generated cases in a private working directory, leaving the shared samples intact.
import { execFileSync } from 'node:child_process'
import { copyFileSync, symlinkSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createServer } from 'vite'

const server = await createServer({ optimizeDeps: { noDiscovery: true }, server: { middlewareMode: true, watch: null, hmr: false } })
const root = mkdtempSync(resolve('node_modules/.wizard-'))
try {
  const { buildGroupDetail, buildCrosstab } = await server.ssrLoadModule('/src/report/wizard/build.ts')
  const { cellLabel } = await server.ssrLoadModule('/src/report/gridModel.ts')
  const allocate = (r, c) => 'c-' + cellLabel(r, c).toLowerCase()
  const source = { id: 's1', name: '订单', datasetId: 1 }
  const amount = { title: '金额', fieldId: 110, aggregation: 'SUM' }
  const order = { title: '订单号', fieldId: 101 }
  const count = { ...order, aggregation: 'COUNT' }
  const dates = ['YEAR', 'QUARTER'].map((timeGrain) => ({ title: timeGrain, fieldId: 102, timeGrain }))
  const sorts = [102, 101, 110].map((fieldId) => ({ fieldId, direction: 'ASC' }))
  const cases = []
  const add = (build, options) => cases.push({ name: 'wizard-' + cases.length, options, template: build(options) })
  for (let level = 1; level <= 3; level++) {
    const groups = [{ fieldId: 104, title: '区域' }, { fieldId: 105, title: '城市' }, dates[0]].slice(0, level)
    for (let mask = 0; mask < 4; mask++) {
      const base = { source, allocate, subtotals: !!(mask & 1) }
      const total = !!(mask & 2)
      for (let keys = 0; keys <= 3; keys++) {
        const detailSorts = keys ? sorts.slice(0, keys) : undefined
        const first = keys ? order : count
        for (let width = 1; width <= 20; width++) {
          const columns = [first, ...Array(width - 1).fill(amount)]
          add(buildGroupDetail, { ...base, groups, columns, detailSorts, total })
          const shares = columns.map((c) => ({ ...c, share: !!c.aggregation }))
          if (keys && width === 1) continue
          add(buildGroupDetail, { ...base, groups, columns: shares, detailSorts, total })
        }
        const mixed = [first, count, { ...count, aggregation: 'COUNT_DISTINCT' }, { ...amount, share: true }]
        add(buildGroupDetail, { ...base, groups, columns: mixed, detailSorts, total })
      }
      for (const rowTotals of [true, false]) {
        for (const columns of [dates.slice(0, 1), dates]) {
          for (let width = 1; width <= 5; width++) {
            const measures = [amount, count, ...['MIN', 'MAX', 'AVG'].map((aggregation) => ({ ...amount, aggregation }))].slice(0, width)
            add(buildCrosstab, { ...base, rows: groups, columns, measures, columnTotals: total, rowTotals })
          }
        }
      }
    }
  }
  const samples = 'docs/03-设计/report-samples'
  mkdirSync(root + '/' + samples, { recursive: true })
  mkdirSync(root + '/backend')
  copyFileSync('../' + samples + '/dataset-fixture.json', root + '/' + samples + '/dataset-fixture.json')
  writeFileSync(root + '/' + samples + '/wizard.json', JSON.stringify({ cases }))
  copyFileSync('../backend/pom.xml', root + '/backend/pom.xml')
  symlinkSync(resolve('../backend/src'), root + '/backend/src', 'dir')
  console.log(`Validating ${cases.length} generated templates`)
  execFileSync('./mvnw', ['-B', '-f', root + '/backend/pom.xml', 'test', '-Dtest=ReportSamplesTest#whatTheWizardsCreateIsValid'], { cwd: '../backend', stdio: 'inherit' })
} finally {
  await server.close()
  rmSync(root, { recursive: true, force: true })
}
