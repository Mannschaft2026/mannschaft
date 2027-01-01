import { defineConfig, devices } from '@playwright/test'

/**
 * 戦役 Z-B（F10.9 サポート閲覧）の実機E2E 専用設定。
 * 検証用の BE・FE・DB を BASE_URL / API_BASE_URL / SUPPORT_ACCESS_E2E_MYSQL で必ず指定する（本陣 8080/3000 は使わない）。
 * 利用者の登録・有効化・運営権限の付与を SQL で行うため、共有 DB では流さない。setup プロジェクトは持たない（spec 内でログインする）。
 * Playwright 同梱以外の Chromium を使う環境は PW_CHROMIUM_PATH で実行ファイルを指定する。
 */
for (const name of ['BASE_URL', 'API_BASE_URL', 'SUPPORT_ACCESS_E2E_MYSQL']) {
  if (!process.env[name]) throw new Error(`${name} を設定してください（検証用の FE・BE・DB を明示する）`)
}

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['z-b-support-access.real.spec.ts'],
  fullyParallel: false,
  retries: 0,
  workers: 1,
  reporter: [['list']],
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    trace: 'off',
    screenshot: 'only-on-failure',
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    launchOptions: {
      args: ['--host-resolver-rules=MAP localhost 127.0.0.1'],
      ...(process.env.PW_CHROMIUM_PATH ? { executablePath: process.env.PW_CHROMIUM_PATH } : {}),
    },
  },
  timeout: 180_000,
  expect: { timeout: 20_000 },
})
