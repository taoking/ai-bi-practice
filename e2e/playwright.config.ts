// Playwright config for the E2E baseline (PRD US-84, #36). The stack is started by
// scripts/env.sh (via `npm test`); this file only points the tests at it.
import { defineConfig, devices } from '@playwright/test'
import { BASE_URL } from './support/env'

const CHROME = { ...devices['Desktop Chrome'], viewport: { width: 1280, height: 800 } }

export default defineConfig({
  testDir: './tests',
  // One shared backend; serial keeps runs easy to read. Correctness does not rely on it: every
  // test makes its own users and sessions, and the backend restart of the rate-limit spec happens
  // in a separate project that only starts after all other tests (see `projects`).
  // Order: chromium → seed-demo → rate-limit.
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
      // Both run in their own projects below; matching them here would run them twice.
      testIgnore: /(rate-limit|seed-demo)\.spec\.ts/,
      // PRD §2.12: latest Chromium, minimum width 1280px.
      use: CHROME,
    },
    {
      // CR-001 #229: scripts/seed_demo.py builds a FIXED manifest, so it must find a stack without
      // demo content. It runs once, after `chromium` (whose specs never use the `演示-` / `demo-`
      // names). Skipped when any `chromium` test fails; run it alone with
      // `--project seed-demo --no-deps` on a fresh stack.
      name: 'seed-demo',
      testMatch: /seed-demo\.spec\.ts/,
      dependencies: ['chromium'],
      use: CHROME,
    },
    {
      // US-04 restarts the backend (drops every session, clears the counters) and leaves the
      // host IP locked out for BI_LOGIN_WINDOW_MINUTES, so it runs last, after all other tests.
      name: 'rate-limit',
      testMatch: /rate-limit\.spec\.ts/,
      dependencies: ['seed-demo'],
    },
  ],
})
