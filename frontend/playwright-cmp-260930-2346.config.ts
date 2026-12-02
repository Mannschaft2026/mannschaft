import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-260930-2346 朝・時限点呼の初回登録 実機E2E 専用設定。
 *
 * FE=3001 / BE=18081 はこの戦役の専用listener。spec 自身が
 * CMP_260930_2346_REAL_DB と N1P1_MYSQL_* を必須化しているため、DB名を
 * 指定しない限り実行できず、標準 playwright-real.config.ts に混ざらない。
 */
process.env.API_BASE_URL ||= 'http://localhost:18081'
process.env.BASE_URL ||= 'http://localhost:3001'

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-260930-2346-attendance-start.real.spec.ts'],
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
    launchOptions: { args: ['--host-resolver-rules=MAP localhost 127.0.0.1'] },
  },
  timeout: 300_000,
  expect: { timeout: 15_000 },
})
