import { defineConfig, devices } from '@playwright/test'

// 確定済み予約は UI で取り消せないため、実行ごとに廃棄する合成DBとStripeテストモードが必要。
function dedicatedLoopback(name: 'BASE_URL' | 'API_BASE_URL', sharedPort: string): string {
  const value = process.env[name]
  if (!value) throw new Error(`${name} に専用サーバーのURLを指定してください`)
  const url = new URL(value)
  if (url.protocol !== 'http:' || !['localhost', '127.0.0.1'].includes(url.hostname)
    || !url.port || url.port === sharedPort || value !== url.origin) {
    throw new Error(`${name} に専用ループバックHTTPオリジンを指定してください`)
  }
  return url.origin
}

if (process.env.CMP_260930_2356_REAL_DB !== 'cmp_260930_2356' || process.env.CMP_260930_2356_STRIPE_TEST !== '1') {
  throw new Error('CMP-260930-2356 の廃棄専用DBとStripeテストモードを準備してください')
}

const baseURL = dedicatedLoopback('BASE_URL', '3000')
dedicatedLoopback('API_BASE_URL', '8080')

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: 'cmp-260930-2356-price-reservations.real.spec.ts',
  metadata: { cmp2609302356Dedicated: true },
  workers: 1,
  retries: 0,
  reporter: [['list']],
  timeout: 300_000,
  expect: { timeout: 20_000 },
  use: {
    ...devices['Desktop Chrome'],
    baseURL,
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    screenshot: 'only-on-failure',
    trace: 'retain-on-failure',
    launchOptions: { args: ['--host-resolver-rules=MAP localhost 127.0.0.1'] },
  },
})
