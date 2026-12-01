// Playwright config for the E2E baseline (PRD US-84, #36). The stack is started by
// scripts/env.sh (via `npm test`); this file only points the tests at it.
import { defineConfig, devices } from '@playwright/test'
import { BASE_URL } from './support/env'

export default defineConfig({
  testDir: './tests',
  // One shared backend; serial keeps runs easy to read. Correctness does not rely on it: every
  // test makes its own users and sessions, and the backend restart of the rate-limit spec happens
  // in a separate project that only starts after all other tests (see `projects`).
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
      testIgnore: /rate-limit\.spec\.ts/,
      // PRD §2.12: latest Chromium, minimum width 1280px.
      use: { ...devices['Desktop Chrome'], viewport: { width: 1280, height: 800 } },
    },
    {
      // US-04 restarts the backend (drops every session, clears the counters) and leaves the
      // host IP locked out for BI_LOGIN_WINDOW_MINUTES, so it runs last, after all other tests.
      name: 'rate-limit',
      testMatch: /rate-limit\.spec\.ts/,
      dependencies: ['chromium'],
    },
  ],
})
