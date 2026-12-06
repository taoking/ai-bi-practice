import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

export default defineConfig(({ command, mode }) => ({
  plugins: [vue()],
  define: {
    // `npm run dev:fixtures` (`vite --mode fixtures`, 架构 §3.1): turns on the fixture branches
    // (the G3 sample page, router/index.ts). Only the dev server in that mode gets 'true'; every
    // build and the tests get the constant 'false', so those branches are dropped from dist/
    // (`npm run check:dist` fails if fixture data gets in anyway).
    'import.meta.env.VITE_USE_FIXTURES': JSON.stringify(command === 'serve' && mode === 'fixtures' ? 'true' : 'false'),
  },
  server: {
    // Same-origin in dev too: forward /api to a locally running backend.
    proxy: { '/api': 'http://localhost:8080' },
  },
  test: {
    environment: 'jsdom',
    server: {
      deps: {
        // Let Vite transform Element Plus and GridStack in tests too.
        // - Element Plus: loaded by Node directly, its `import AsyncValidator from 'async-validator'`
        //   (a CJS package) gets the module object instead of the class, and el-form validation silently passes.
        // - GridStack 14.1.1: dist/gridstack.js is ESM without `"type": "module"` in package.json,
        //   so Node cannot import it directly without Vite transforming it.
        inline: ['element-plus', 'gridstack'],
      },
    },
  },
}))
