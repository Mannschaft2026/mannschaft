import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261227-0406（利用者の本文の消毒）実機E2E 専用設定。
 *
 * FE は本番ビルド（`nuxt build` → `node .output/server/index.mjs`、CSP 有効）を使う。
 * 接続先は検証用に確保した組を必ず環境変数（BASE_URL / API_BASE_URL）で渡す。
 * 前提データは専用の globalSetup で API から作り、globalTeardown で消す。
 */
export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-261227-0406-body-sanitize.real.spec.ts'],
  globalSetup: './tests/e2e/real/helpers/cmp261227-0406-global-setup.ts',
  globalTeardown: './tests/e2e/real/helpers/cmp261227-0406-global-teardown.ts',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [['list']],
  timeout: 120_000,
  expect: { timeout: 15_000 },
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    trace: 'off',
    launchOptions: {
      executablePath: process.env.PW_CHROMIUM_PATH || undefined,
      args: ['--host-resolver-rules=MAP localhost 127.0.0.1'],
    },
  },
})
