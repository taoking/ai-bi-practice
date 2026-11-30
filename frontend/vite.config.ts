import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  server: {
    // Same-origin in dev too: forward /api to a locally running backend.
    proxy: { '/api': 'http://localhost:8080' },
  },
  test: {
    environment: 'jsdom',
    server: {
      deps: {
        // Let Vite transform Element Plus in tests too. Loaded by Node directly, its
        // `import AsyncValidator from 'async-validator'` (a CJS package) gets the module
        // object instead of the class, and el-form validation silently passes.
        inline: ['element-plus'],
      },
    },
  },
})
