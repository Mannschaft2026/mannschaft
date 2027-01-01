import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261228-0731（物件履歴の手動作成・更新の長さ検査）実機E2E 専用設定。
 *
 * 接続先は検証用に確保した組を必ず環境変数で渡す（固定ポート・共有コンテナの既定値は置かない）。
 */
for (const name of ['BASE_URL', 'API_BASE_URL', 'E2E_MYSQL_CONTAINER']) {
  if (!process.env[name]) throw new Error(`環境変数 ${name} を指定してください（CMP-261228-0731 実機E2E）`)
}

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-261228-0731-property-length.real.spec.ts'],
  outputDir: process.env.SHOT_DIR ? `${process.env.SHOT_DIR}/failures` : undefined,
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [['list']],
  timeout: 180_000,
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
