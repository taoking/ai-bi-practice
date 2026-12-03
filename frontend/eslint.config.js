import pluginVue from 'eslint-plugin-vue'
import tseslint from 'typescript-eslint'
import vueParser from 'vue-eslint-parser'

// PRD US-41: outside charts/, code reaches chart types only through the registry. Comparing or
// switching on `chartType` there would be a per-type branch (架构 §3.5).
const chartTypeBranch = [
  {
    selector: "BinaryExpression[operator=/^[!=]==?$/] > MemberExpression.left[property.name='chartType']",
    message: 'No per-chart-type branches outside src/charts/: use the registry (charts/registry.ts).',
  },
  {
    selector: "BinaryExpression[operator=/^[!=]==?$/] > MemberExpression.right[property.name='chartType']",
    message: 'No per-chart-type branches outside src/charts/: use the registry (charts/registry.ts).',
  },
  {
    selector: "SwitchStatement > MemberExpression.discriminant[property.name='chartType']",
    message: 'No per-chart-type branches outside src/charts/: use the registry (charts/registry.ts).',
  },
]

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
    // Editors and renderers: chart types only through the registry (PRD US-41).
    files: ['src/components/**/*.{ts,vue}', 'src/views/**/*.{ts,vue}', 'src/composables/**/*.ts'],
    ignores: ['**/__tests__/**'],
    rules: {
      'no-restricted-syntax': ['error', ...chartTypeBranch],
      'vue/no-restricted-syntax': ['error', ...chartTypeBranch],
      'no-restricted-imports': [
        'error',
        {
          patterns: [
            {
              regex: '(^|/)charts/(?!index$|registry$|types$)[^/]+',
              message: 'Import chart types from src/charts/index.ts (the registry), not a module directory.',
            },
          ],
        },
      ],
    },
  },
  {
    // PRD US-40: the spec carries no ECharts options; mapping to ECharts happens only in a
    // chart type module's render().
    files: ['src/spec/**/*.ts', 'src/api/**/*.ts'],
    rules: {
      'no-restricted-imports': [
        'error',
        {
          patterns: [
            { regex: '^echarts(/|$)', message: 'Specs are library-neutral: ECharts belongs in src/charts/<type>/.' },
          ],
        },
      ],
    },
  },
]
