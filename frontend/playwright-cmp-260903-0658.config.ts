import { defineConfig, devices } from '@playwright/test'

/** CMP-260903-0658 の専用環境向け設定。接続先は spec 側で明示を必須とする。 */
export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-260903-0658-shift-transition.real.spec.ts'],
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [['list']],
  timeout: 300_000,
  expect: { timeout: 15_000 },
  use: {
    ...devices['Desktop Chrome'],
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    screenshot: 'only-on-failure',
    launchOptions: { executablePath: process.env.PW_CHROMIUM_PATH || undefined },
  },
})
