import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261014-1426（時給の適用開始前表示・委員会詳細の 403/404 表示）実機E2E 専用設定。
 * 検証用 BE 8113 / 検証用 FE 3033 を既定にする（本陣 8080/3000 は使わない）。
 * ログイン・前提データ作成・後始末は spec 内で行うため setup プロジェクトは持たない。
 */
process.env.API_BASE_URL ||= 'http://localhost:8113'
process.env.BASE_URL ||= 'http://localhost:3033'

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-261014-1426-hourly-rate-committee.real.spec.ts'],
  fullyParallel: false,
  retries: 0,
  workers: 1,
  reporter: [['list']],
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    screenshot: 'only-on-failure',
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    launchOptions: {
      executablePath: process.env.PW_CHROMIUM_PATH || undefined,
      args: ['--host-resolver-rules=MAP localhost 127.0.0.1'],
    },
  },
  timeout: 300_000,
  expect: { timeout: 15_000 },
})
