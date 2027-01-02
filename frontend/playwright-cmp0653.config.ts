import { defineConfig, devices } from '@playwright/test'

/** CMP0653 専用DB・起動済みBE/FEだけを対象にする。共通setupと共有storageStateは使わない。 */
export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp0653-real.spec.ts'],
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [['list']],
  timeout: 420_000,
  expect: { timeout: 20_000 },
  use: {
    ...devices['Desktop Chrome'],
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    screenshot: 'only-on-failure',
    trace: 'off',
    launchOptions: { executablePath: process.env.PW_CHROMIUM_PATH || undefined },
  },
})
