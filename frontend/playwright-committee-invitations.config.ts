import { defineConfig, devices } from '@playwright/test'

/**
 * 委員会詳細の招集中一覧の実機E2E専用。
 * playwright-real.config.ts は専用設定を要求する他の spec も読み込んで停止するため、この spec だけを読む。
 * 接続先は BASE_URL / API_BASE_URL で必ず明示する（既存の常駐サーバーを誤って使わない）。
 */
if (!process.env.BASE_URL || !process.env.API_BASE_URL) {
  throw new Error('BASE_URL と API_BASE_URL に、確保した検証用 FE・BE を指定してください')
}

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: 'committee-invitations.real.spec.ts',
  fullyParallel: false,
  retries: 0,
  workers: 1,
  reporter: [['list']],
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    trace: 'off',
    // 同梱ブラウザの版が合わない環境では PW_CHROMIUM に実行ファイルを渡す。
    launchOptions: { executablePath: process.env.PW_CHROMIUM || undefined },
  },
})
