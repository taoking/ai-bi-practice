// @vitest-environment node
// The project's own ESLint rules (eslint.config.js): chart types only through the registry
// (PRD US-41, 架构 §3.5) and the import boundaries around src/charts/ and src/spec/.
import { ESLint } from 'eslint'
import { describe, expect, it } from 'vitest'

// frontend/ (no node:url here: tsconfig.app.json has no Node types).
const cwd = decodeURIComponent(new URL('../..', import.meta.url).pathname)
const eslint = new ESLint({ cwd })

/** Messages of the project rules for `code` linted as if it were `filePath` (relative to frontend/). */
async function lint(code: string, filePath: string): Promise<string[]> {
  const [result] = await eslint.lintText(code, { filePath })
  return result.messages
    .filter((m) => m.ruleId && /restricted/.test(m.ruleId))
    .map((m) => `${m.ruleId}@${m.line}:${m.column}`)
}

const branch = (line: number, column: number) => `no-restricted-syntax@${line}:${column}`

describe('ESLint: no per-chart-type branches outside src/charts/', () => {
  const file = 'src/components/chart/Example.ts'

  it.each([
    ["spec.chartType === 'BAR'", 'member == literal'],
    ["'BAR' !== spec.chartType", 'literal != member'],
    ['spec.chartType == `BAR`', 'template literal'],
    ["spec?.chartType === 'BAR'", 'optional chaining'],
    ["chartType === 'BAR'", 'destructured'],
    ["['BAR', 'LINE'].includes(spec.chartType)", 'includes'],
    ['LINE_TYPES.includes(chartType)', 'includes on a destructured value'],
    ['LABELS[spec.chartType]', 'lookup table by member'],
    ['LABELS[chartType]', 'lookup table by identifier'],
  ])('reports %s (%s) once', async (expr) => {
    const code = `declare const spec: any, chartType: any, LABELS: any, LINE_TYPES: any\nexport const x = ${expr}\n`
    expect(await lint(code, file)).toEqual([branch(2, 18)])
  })

  it('reports a switch on chartType, destructured or not', async () => {
    const code = [
      'declare const spec: { chartType: string }',
      'const { chartType } = spec',
      'switch (spec.chartType) { default: }',
      'switch (chartType) { default: }',
    ].join('\n')
    expect(await lint(code, file)).toEqual([branch(3, 1), branch(4, 1)])
  })

  it.each([
    ['prev.chartType === next.chartType', 'two specs (switching type)'],
    ['m.type === spec.chartType', 'a registry entry against the spec'],
    ['spec.chartType !== chartType', 'member against identifier'],
    ['chartTypes.has(spec.chartType)', 'registry lookup'],
    ['chartTypes.get(spec.chartType).label', 'registry lookup'],
    ["spec['chartType']", 'reading the property'],
    ["spec.mode === 'DETAIL'", 'other properties'],
  ])('allows %s (%s)', async (expr) => {
    const code = `declare const spec: any, prev: any, next: any, m: any, chartType: any, chartTypes: any\nexport const x = ${expr}\n`
    expect(await lint(code, file)).toEqual([])
  })

  it('checks Vue templates too, and only literal comparisons', async () => {
    const code = [
      '<script setup lang="ts">',
      'defineProps<{ spec: { chartType: string }; types: { type: string }[] }>()',
      '</script>',
      '<template>',
      '  <div>',
      '    <span',
      '      v-for="t in types"',
      '      :key="t.type"',
      "      :class=\"{ active: t.type === spec.chartType }\"",
      '    />',
      "    <span v-if=\"spec.chartType === 'TABLE'\" />",
      '  </div>',
      '</template>',
      '',
    ].join('\n')
    expect(await lint(code, 'src/components/chart/Example.vue')).toEqual(['vue/no-restricted-syntax@11:17'])
  })

  it('does not apply inside src/charts/', async () => {
    expect(await lint("export const x = (s: { chartType: string }) => s.chartType === 'BAR'\n", 'src/charts/bar/x.ts'))
      .toEqual([])
  })
})

describe('ESLint: import boundaries', () => {
  const restricted = (line: number) => `no-restricted-imports@${line}:1`

  it('outside src/charts/, chart types come from charts/index only', async () => {
    const code = [
      "import { chartTypes } from '../../charts/index'",
      "import type { ChannelDef } from '../../charts/index'",
      "import { chartTypes as r } from '../../charts/registry'",
      "import type { ChartTypeModule } from '../../charts/types'",
      "import table from '../../charts/table'",
      "import { tableModule } from '../../charts/table/index'",
      'export { chartTypes, r, table, tableModule }',
      'export type { ChannelDef, ChartTypeModule }',
      '',
    ].join('\n')
    const expected = [restricted(3), restricted(4), restricted(5), restricted(6)]
    expect(await lint(code, 'src/components/chart/Example.ts')).toEqual(expected)
    expect(await lint(code, 'src/utils/example.ts')).toEqual(expected)
    expect(await lint(code, 'src/spec/example.ts')).toEqual(expected)
    expect(await lint(code, 'src/components/chart/__tests__/example.spec.ts')).toEqual(expected)
  })

  it('inside src/charts/, modules import each other freely', async () => {
    const code = "import { chartTypes } from '../registry'\nimport type { ChannelDef } from '../types'\nexport { chartTypes }\nexport type { ChannelDef }\n"
    expect(await lint(code, 'src/charts/table/index.ts')).toEqual([])
  })

  it('UI code validates specs through the registry, not spec/validate directly', async () => {
    const code = [
      "import { validateSpec } from '../../spec/validate'",
      "import { checkSpec } from '../../spec/validate'",
      "import type { SpecIssue } from '../../spec/validate'",
      'export { validateSpec, checkSpec }',
      'export type { SpecIssue }',
      '',
    ].join('\n')
    expect(await lint(code, 'src/views/charts/Example.ts')).toEqual(['no-restricted-imports@1:10', 'no-restricted-imports@2:10'])
  })

  it('specs and the API layer do not import ECharts', async () => {
    const code = "import type { EChartsOption } from 'echarts'\nexport type { EChartsOption }\n"
    expect(await lint(code, 'src/spec/example.ts')).toEqual([restricted(1)])
    expect(await lint(code, 'src/api/example.ts')).toEqual([restricted(1)])
    expect(await lint(code, 'src/charts/bar/example.ts')).toEqual([])
  })
})
