import { defineConfig } from '@playwright/test'

// End-to-end checks against a running local stack (docs/DEEP_TEST_PLAN.md T11/T12):
//   1. backend:  ERGO_CLAMAV_ENABLED=false ./mvnw spring-boot:test-run   (fresh database, dev seed)
//   2. demo data: the three seed steps in docs/STATUS_AND_TESTING_2026-12-06.md
//   3. frontend: npm run dev
//   4. npm run e2e
// The browser is the installed Chrome. Its locale is en-US on purpose: dates must read dd/mm/yyyy whatever the browser's
// language.
// The specs sign in with the dev password and suspend companies, cancel RFQs and reset passwords: local stacks only.
const BASE_URL = process.env.E2E_BASE_URL ?? 'http://localhost:5173'
if (!['localhost', '127.0.0.1'].includes(new URL(BASE_URL).hostname)) {
  throw new Error(`E2E_BASE_URL must be a local stack, not ${BASE_URL}`)
}

export default defineConfig({
  testDir: './e2e',
  timeout: 30 * 60_000,
  expect: { timeout: 15_000 },
  workers: 2,
  reporter: [['list'], ['html', { open: 'never' }]],
  use: {
    baseURL: BASE_URL,
    channel: 'chrome',
    locale: 'en-US',
    timezoneId: 'Asia/Kolkata',
    viewport: { width: 1366, height: 768 },
    trace: 'retain-on-failure',
    actionTimeout: 20_000, // a wrong selector fails in seconds, not after the 30-minute test limit
    navigationTimeout: 30_000,
  },
  projects: [
    { name: 'setup', testMatch: /auth\.setup\.ts/, timeout: 60_000 },
    { name: 'app', dependencies: ['setup'], testIgnore: /auth\.setup\.ts/, fullyParallel: true },
  ],
})
