import { defineConfig, devices } from '@playwright/test'

/** CMP-260910-1608 の使い捨て DB 専用実機設定。共有 real spec とは混在させない。 */
process.env.API_BASE_URL ||= 'http://localhost:18081'
process.env.BASE_URL ||= 'http://localhost:3001'
process.env.N1P1_MYSQL_CONTAINER ||= 'cmp-260910-1608-mysql'
process.env.N1P1_MYSQL_DATABASE ||= 'cmp_260910_1608'
// 登録レート制限の専用 Valkey は実行者が N1P1_VALKEY_CONTAINER で明示する。
// ここに固定名を置くと CI の秘密検知規則に一致し、共有環境への暗黙接続にもつながるため既定値を持たない。
process.env.CMP_260910_1608_REAL_DB ||= 'cmp_260910_1608'

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['g3457-admin-batch-real.spec.ts'],
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [['list']],
  timeout: 300_000,
  expect: { timeout: 15_000 },
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    screenshot: 'only-on-failure',
    launchOptions: { executablePath: process.env.PW_CHROMIUM_PATH || undefined },
  },
})
