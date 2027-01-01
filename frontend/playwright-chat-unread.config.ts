import { defineConfig, devices } from '@playwright/test'
import { assertChatUnreadIsolation } from './tests/e2e/real/helpers/chat-unread-isolation'

// 接続・登録より先に検査する。BE 自身も同じ専用 MySQL / Valkey を使って起動すること。
assertChatUnreadIsolation()

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: 'chat-unread-delete.real.spec.ts',
  fullyParallel: false,
  retries: 0,
  workers: 1,
  reporter: [['list']],
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    screenshot: 'only-on-failure',
    trace: 'retain-on-failure',
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    launchOptions: { args: ['--host-resolver-rules=MAP localhost 127.0.0.1'] },
  },
  timeout: 300_000,
  expect: { timeout: 30_000 },
})
