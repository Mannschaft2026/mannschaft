import { defineConfig, devices } from '@playwright/test'

// 専用の使い捨て DB と BE/FE を起動したときだけ実行する。
if (process.env.CMP0122_ISOLATED !== '1' || process.env.BASE_URL !== 'http://localhost:3124' || process.env.API_BASE_URL !== 'http://localhost:8124') {
  throw new Error('CMP0122_ISOLATED=1 と専用 BASE_URL / API_BASE_URL が必要です')
}
export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: 'cmp-260917-0122-packages.real.spec.ts',
  workers: 1,
  retries: 0,
  timeout: 300_000,
  expect: { timeout: 30_000 },
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    screenshot: 'only-on-failure',
    launchOptions: { executablePath: process.env.PW_CHROMIUM_PATH, args: ['--host-resolver-rules=MAP localhost 127.0.0.1'] },
  },
})
