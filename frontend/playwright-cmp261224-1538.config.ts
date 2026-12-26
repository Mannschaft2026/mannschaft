import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261224-1538（オンボーディングの根治）の実機E2E 専用設定。
 * 検証用 BE 18080 / 検証用 FE 13000 を既定にする（本陣 8080/3000 は使わない）。環境変数で上書きする。
 * 後始末と永続化確認のため、spec は検証用 MySQL コンテナ（E2E_MYSQL_CONTAINER）へ docker exec する。
 * Playwright 同梱以外の Chromium を使う環境は PW_CHROMIUM_PATH で実行ファイルを指定する。
 */
process.env.API_BASE_URL ||= 'http://localhost:18080'
process.env.BASE_URL ||= 'http://localhost:13000'

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-261224-1538-onboarding.real.spec.ts'],
  fullyParallel: false,
  retries: 0,
  workers: 1,
  reporter: [['list']],
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    screenshot: 'only-on-failure',
    trace: 'off',
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    actionTimeout: 30_000,
    launchOptions: {
      args: ['--host-resolver-rules=MAP localhost 127.0.0.1'],
      ...(process.env.PW_CHROMIUM_PATH ? { executablePath: process.env.PW_CHROMIUM_PATH } : {}),
    },
  },
  timeout: 240_000,
  expect: { timeout: 20_000 },
})
