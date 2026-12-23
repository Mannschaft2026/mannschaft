import { defineConfig, devices } from '@playwright/test'

// 実サーバーと専用 MySQL は workflow または検証ランナーが起動し、spec が接続先を検証する。
process.env.API_BASE_URL ||= 'http://localhost:8080'
process.env.BASE_URL ||= 'http://localhost:8081'

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp260902-0058-shared-schedule-detail.real.spec.ts'],
  outputDir: 'test-results/cmp260902-0058',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [['list'], ['html', { outputFolder: 'playwright-report/cmp260902-0058', open: 'never' }]],
  timeout: 300_000,
  expect: { timeout: 15_000 },
  projects: [{
    name: 'chromium-real',
    use: {
      ...devices['Desktop Chrome'],
      baseURL: process.env.BASE_URL,
      locale: 'ja-JP',
      timezoneId: 'Asia/Tokyo',
      trace: 'off',
      screenshot: 'only-on-failure',
      launchOptions: { executablePath: process.env.PW_CHROMIUM_PATH || undefined },
    },
  }],
})
