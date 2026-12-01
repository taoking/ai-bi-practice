// Playwright config for the E2E baseline (PRD US-84, #36). The stack is started by
// scripts/env.sh (via `npm test`); this file only points the tests at it.
import { defineConfig, devices } from '@playwright/test'
import { BASE_URL } from './support/env'

export default defineConfig({
  testDir: './tests',
  // One shared backend: run serially so session revocation, backend restarts (rate-limit spec)
  // and list totals never interfere between tests.
  workers: 1,
  fullyParallel: false,
  forbidOnly: !!process.env.CI,
  retries: 0,
  timeout: 90_000,
  // Connection tests may take up to BI_CONNECTION_TEST_TIMEOUT_SECONDS (10 s).
  expect: { timeout: 15_000 },
  reporter: process.env.CI ? [['list'], ['html', { open: 'never' }]] : [['list']],
  use: {
    baseURL: BASE_URL,
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
    locale: 'zh-CN',
    timezoneId: 'Asia/Shanghai',
  },
  projects: [
    {
      name: 'chromium',
      // PRD §2.12: latest Chromium, minimum width 1280px.
      use: { ...devices['Desktop Chrome'], viewport: { width: 1280, height: 800 } },
    },
  ],
})
