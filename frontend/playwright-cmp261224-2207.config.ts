import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261224-2207（メンテナンスモードの画面）実機E2E 専用設定。
 * 稼働モードを切り替えてサービス全体を止めるため、専用の BE・FE・DB・Valkey で実行する（本陣 8080/3000 は使わない）。
 * ログインと後始末は spec 内で行う。
 */
process.env.API_BASE_URL ||= 'http://localhost:8127'
process.env.BASE_URL ||= 'http://localhost:3047'

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-261224-2207-maintenance-mode.real.spec.ts'],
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
