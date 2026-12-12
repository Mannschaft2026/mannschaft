import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-260902-1017 の Actions 専用DB向け実機設定。共有 real spec とは混在させない（API 8080 / FE 8081 / 分離 MySQL を spec が検証する）。
 * CI からは .github/workflows/e2e-real-receipt-void.yml がこの設定を、分離 DB の環境変数つきで実行する。
 */
process.env.API_BASE_URL ||= 'http://localhost:8080'
process.env.BASE_URL ||= 'http://localhost:8081'

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp260902-1017-receipt-void.real.spec.ts'],
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [['list']],
  timeout: 300_000,
  expect: { timeout: 15_000 },
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    screenshot: 'only-on-failure',
    launchOptions: { executablePath: process.env.PW_CHROMIUM_PATH || undefined },
  },
})
