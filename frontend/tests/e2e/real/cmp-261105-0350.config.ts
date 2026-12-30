import { defineConfig, devices } from '@playwright/test'
if (
  process.env.CORKBOARD_DISPOSABLE_DB !== '1' ||
  !process.env.BASE_URL ||
  !process.env.API_BASE_URL
)
  throw new Error('Dedicated DB, BASE_URL and API_BASE_URL required')
export default defineConfig({
  testDir: '.',
  testMatch: 'cmp-261105-0350.real.spec.ts',
  workers: 1,
  retries: 0,
  timeout: 120_000,
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    locale: 'ja-JP',
    actionTimeout: 15_000,
    navigationTimeout: 30_000,
    screenshot: 'only-on-failure',
    launchOptions: { executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE || undefined },
  },
})
