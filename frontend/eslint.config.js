import pluginVue from 'eslint-plugin-vue'
import tseslint from 'typescript-eslint'
import vueParser from 'vue-eslint-parser'

// PRD US-41: outside charts/, code reaches chart types only through the registry. Branching on a
// specific chart type there (`chartType === 'BAR'`, `switch (chartType)`, `['BAR'].includes(...)`,
// `{ BAR: ... }[chartType]`) would be a per-type branch (架构 §3.5). Comparing two chart types
// (`prev.chartType === next.chartType`) or a type with a registry entry (`m.type === spec.chartType`)
// names no type and is fine. Tests: src/__tests__/eslintRules.spec.ts.
const CHART_TYPE_BRANCH = 'No per-chart-type branches outside src/charts/: use the registry (charts/index.ts).'

/** Attribute selectors for "`<side>` is a chart type": `chartType`, `x.chartType`, `x?.chartType`. */
function isChartType(side) {
  return [
    `[${side}.type='Identifier'][${side}.name='chartType']`,
    `[${side}.type='MemberExpression'][${side}.property.name='chartType']`,
    `[${side}.type='ChainExpression'][${side}.expression.property.name='chartType']`,
  ]
}

/** Attribute selectors for "`<side>` is a string": `'BAR'` or a template literal. */
function isString(side) {
  return [`[${side}.type='Literal'][${side}.raw=/^['"]/]`, `[${side}.type='TemplateLiteral']`]
}

const EQUALITY = "BinaryExpression[operator=/^[!=]==?$/]"

const chartTypeBranch = [
  // chartType === 'BAR' (either side; each comparison matches one selector only)
  ...isChartType('left').flatMap((t) => isString('right').map((s) => `${EQUALITY}${t}${s}`)),
  ...isChartType('right').flatMap((t) => isString('left').map((s) => `${EQUALITY}${t}${s}`)),
  // switch (chartType) { case 'BAR': ... }
  ...isChartType('discriminant').map((t) => `SwitchStatement${t}`),
  // ['BAR', 'LINE'].includes(chartType)
  ...isChartType('arguments.0').map((t) => `CallExpression[callee.property.name='includes']${t}`),
  // TABLE_OF_TYPES[chartType]
  ...isChartType('property').map((t) => `MemberExpression[computed=true]${t}`),
].map((selector) => ({ selector, message: CHART_TYPE_BRANCH }))

// Outside charts/, chart types come only from charts/index.ts: it registers the built-in modules,
// so importing charts/registry.ts directly can see an empty registry (PR #106 review).
const chartsImport = {
  regex: '(^|/)charts/(?!index$)[^/]+',
  message: 'Import chart types and the registry from src/charts/index.ts only.',
}

// PRD US-40: the spec carries no ECharts options; mapping to ECharts happens only in a chart type
// module's render().
const echartsImport = {
  regex: '^echarts(/|$)',
  message: 'Specs are library-neutral: ECharts belongs in src/charts/<type>/.',
}

// UI code validates specs through the registry (`chartTypes.validate`), which also reports
// unregistered types such as PIE before Sprint 4 (PR #106 review).
const specValidateImport = {
  regex: '(^|/)spec/validate$',
  importNames: ['validateSpec', 'checkSpec'],
  message: 'Validate specs with chartTypes.validate (src/charts/index.ts), not spec/validate.ts directly.',
}

const UI_FILES = ['src/components/**/*.{ts,vue}', 'src/views/**/*.{ts,vue}', 'src/composables/**/*.ts']

export default [
  { ignores: ['dist/**', 'node_modules/**', 'src/api/generated/**'] },
  ...tseslint.configs.recommended,
  ...pluginVue.configs['flat/recommended'],
  {
    files: ['**/*.vue'],
    languageOptions: {
      parser: vueParser,
      parserOptions: { parser: tseslint.parser, sourceType: 'module' },
    },
  },
  {
    rules: {
      // PRD §2.10: no raw HTML injection.
      'vue/no-v-html': 'error',
      '@typescript-eslint/no-explicit-any': 'error',
    },
  },
  {
    // Everything under src/ except the chart type modules themselves.
    files: ['src/**/*.{ts,vue}'],
    ignores: ['src/charts/**'],
    rules: {
      'no-restricted-imports': ['error', { patterns: [chartsImport] }],
    },
  },
  {
    // Editors and renderers: chart types only through the registry (PRD US-41).
    files: UI_FILES,
    ignores: ['**/__tests__/**'],
    rules: {
      'no-restricted-syntax': ['error', ...chartTypeBranch],
      'vue/no-restricted-syntax': ['error', ...chartTypeBranch],
      'no-restricted-imports': ['error', { patterns: [chartsImport, specValidateImport] }],
    },
  },
  {
    files: ['src/spec/**/*.ts', 'src/api/**/*.ts'],
    rules: {
      'no-restricted-imports': ['error', { patterns: [chartsImport, echartsImport] }],
    },
  },
]
