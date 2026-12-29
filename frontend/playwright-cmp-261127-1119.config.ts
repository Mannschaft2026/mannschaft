import { defineConfig, devices } from '@playwright/test'

// 起動済みの隔離 FE / BE と廃棄専用 DB を使う。自動でサーバーを起動しない。
export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: 'cmp-261127-1119-job-draft.real.spec.ts',
  workers: 1,
  retries: 0,
  timeout: 120_000,
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    launchOptions: { args: ['--host-resolver-rules=MAP localhost 127.0.0.1'] },
  },
})
