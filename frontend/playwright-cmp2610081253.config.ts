import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261008-1253（シフト枠の版番号 Long 化＋割当済み chip の枠間ドラッグ移動）実機E2E 専用設定。
 * 検証用 BE 8081（複製 schema mannschaft_e2e1253 を向く）/ 検証用 FE 3001。共有開発 DB には書かない。
 */
process.env.API_BASE_URL ||= 'http://localhost:8081'
process.env.BASE_URL ||= 'http://localhost:3001'

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-261008-1253-shift-chip-move.real.spec.ts'],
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
