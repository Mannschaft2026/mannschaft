import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261229-1259（個人用 API の削除・復元を個人の TODO に限る）実機E2E 専用設定。
 *
 * 接続先は検証用に確保した組を必ず環境変数で渡す（固定ポート・共有コンテナの既定値は置かない）。
 * FE は NUXT_PUBLIC_API_BASE / NUXT_INTERNAL_API_BASE を API_BASE_URL に揃えて起動しておくこと。
 * SHOT_DIR を渡すと、主な状態の画面と失敗時の成果物をそのフォルダーへ保存する。
 */
for (const name of ['BASE_URL', 'API_BASE_URL', 'N1P1_MYSQL_CONTAINER', 'N1P1_VALKEY_CONTAINER']) {
  if (!process.env[name]) throw new Error(`環境変数 ${name} を指定してください（CMP-261229-1259 実機E2E）`)
}

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-261229-1259-todo-personal-delete.real.spec.ts'],
  outputDir: process.env.SHOT_DIR ? `${process.env.SHOT_DIR}/failures` : undefined,
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [['list']],
  timeout: 240_000,
  expect: { timeout: 20_000 },
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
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
