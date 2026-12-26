import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261224-0933（チームの家族向け画面: 当番・コイントス・記念日）実機E2E 専用設定。
 *
 * 接続先は検証用に確保した組を必ず環境変数で渡す（固定ポートの既定値は置かない）。
 * FE は NUXT_PUBLIC_API_BASE / NUXT_INTERNAL_API_BASE を API_BASE_URL に揃えて起動しておくこと。
 * 後始末の SQL を流す使い捨て DB のコンテナ名（E2E_DB_CONTAINER）も必須。
 */
for (const name of ['BASE_URL', 'API_BASE_URL', 'E2E_DB_CONTAINER']) {
  if (!process.env[name]) throw new Error(`環境変数 ${name} を指定してください（CMP-261224-0933 実機E2E）`)
}

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-261224-0933-family-team.real.spec.ts'],
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [['list']],
  timeout: 180_000,
  expect: { timeout: 15_000 },
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    deviceScaleFactor: 2,
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    trace: 'off',
    screenshot: 'only-on-failure',
    launchOptions: {
      executablePath: process.env.PW_CHROMIUM_PATH || undefined,
      args: ['--host-resolver-rules=MAP localhost 127.0.0.1'],
    },
  },
})
