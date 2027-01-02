import { defineConfig, devices } from '@playwright/test'

// CI の使い捨てサービス専用。既存の共通実機設定・認証 setup は継承しない。
const baseURL = process.env.BASE_URL
const apiURL = process.env.API_BASE_URL
if (process.env.GITHUB_ACTIONS !== 'true' || process.env.NOVEMBER_FUNCTIONAL_ISOLATED !== '1'
  || baseURL !== 'http://localhost:8081' || apiURL !== 'http://localhost:8083'
  || !process.env.N1P1_MYSQL_CONTAINER || process.env.N1P1_MYSQL_CONTAINER === 'mannschaft-mysql'
  || !process.env.N1P1_VALKEY_CONTAINER || process.env.N1P1_VALKEY_CONTAINER === 'mannschaft-valkey'
  || process.env.N1P1_MYSQL_DATABASE !== 'mannschaft') {
  throw new Error('11月通常機能の実機試験には専用 Actions サービスが必要です')
}

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: 'cmp-261123-2131-tournament-create.real.spec.ts',
  // 通常の画面作成・再表示・入力検査・2 viewport だけを選ぶ。
  grep: /(?:^|\s)(?:AC-1 |AC-1b |AC-3 必須欄|AC-4 )/,
  fullyParallel: false,
  workers: 1,
  retries: 0,
  timeout: 300_000,
  reporter: [['list'], ['json', { outputFile: 'test-results/november-p1-functional/report.json' }]],
  outputDir: 'test-results/november-p1-functional',
  use: {
    ...devices['Desktop Chrome'],
    baseURL,
    storageState: { cookies: [], origins: [] },
    trace: 'off',
    video: 'off',
    screenshot: 'off',
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    launchOptions: { args: ['--host-resolver-rules=MAP localhost 127.0.0.1'] },
  },
})
