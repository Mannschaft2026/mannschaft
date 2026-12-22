import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261217-2357（ギャラリーのアルバム一覧が常に 400 で空になる件）の実機E2E 専用設定。
 * 検証用 BE 8081 / 検証用 FE 3001（`NUXT_API_PROXY=true`）を既定にする（本陣 8080/3000 は使わない）。
 * ログイン・前提データ作成は spec 内で行うため setup プロジェクトは持たない。
 * Playwright 同梱以外の Chromium を使う環境は PW_CHROMIUM_PATH で実行ファイルを指定する。
 */
process.env.API_BASE_URL ||= 'http://localhost:8081'
process.env.BASE_URL ||= 'http://localhost:3001'

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['cmp-261217-2357-gallery-album-list.real.spec.ts'],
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
      args: ['--host-resolver-rules=MAP localhost 127.0.0.1'],
      ...(process.env.PW_CHROMIUM_PATH ? { executablePath: process.env.PW_CHROMIUM_PATH } : {}),
    },
  },
  timeout: 300_000,
  expect: { timeout: 30_000 },
})
