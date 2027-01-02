import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261223-1747（居住実態の年次更新を画面から作成できない件）の実機E2E 専用設定。
 * 接続先は確保した検証用ポートを BASE_URL / API_BASE_URL で必ず指定する（既定値は持たない）。
 * ログイン・前提の確認は spec 内で行うため setup プロジェクトは持たない。
 */
for (const name of ['BASE_URL', 'API_BASE_URL']) {
  if (!process.env[name]) throw new Error(`${name} に検証用の接続先を指定してください`)
}

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-261223-1747-annual-review.real.spec.ts'],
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
  },
  timeout: 120_000,
  expect: { timeout: 20_000 },
})
