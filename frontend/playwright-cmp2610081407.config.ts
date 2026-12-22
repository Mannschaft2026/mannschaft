import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261008-1407（シフト4表の version BIGINT 化＋変更依頼審査 API の version Long 化）実機E2E 専用設定。
 * 検証用 BE 8083（複製 schema mannschaft_e2e1407 を向く）/ 検証用 FE 3005（8081・3001 は他の検証が使用中だったため）。共有開発 DB には書かない。
 */
process.env.API_BASE_URL ||= 'http://localhost:8083'
process.env.BASE_URL ||= 'http://localhost:3005'

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-261008-1407-shift-version-bigint.real.spec.ts'],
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
  timeout: 900_000,
  expect: { timeout: 15_000 },
})
