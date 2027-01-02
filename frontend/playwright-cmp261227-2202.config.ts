/**
 * CMP-261227-2202（写真ギャラリーのキー保護・欠席連絡の添付停止）の実機E2E専用設定。
 *
 * 前提: 検証専用の BE / FE と、同じ BE が使う MySQL・Valkey・MinIO のコンテナ。検証用 DB へ docker exec して
 * 前提作成・永続化確認をし、欠席連絡の確認では閉鎖キーを一時的に開くので、共有の環境では実行しない。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> CMP2202_MINIO_CONTAINER=<minio> \
 *   N1P1_MYSQL_CONTAINER=<mysql> N1P1_VALKEY_CONTAINER=<valkey> npx playwright test -c playwright-cmp261227-2202.config.ts
 * 同梱と違う Chromium を使う環境では PLAYWRIGHT_CHROMIUM_EXECUTABLE に実行ファイルを指定する。
 */
import { defineConfig, devices } from '@playwright/test'

for (const name of ['BASE_URL', 'API_BASE_URL', 'CMP2202_MINIO_CONTAINER', 'N1P1_MYSQL_CONTAINER', 'N1P1_VALKEY_CONTAINER']) {
  if (!process.env[name]) throw new Error(`${name} が未指定（専用の検証環境が前提）`)
}
const executablePath = process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: 'cmp-261227-2202-*.real.spec.ts',
  fullyParallel: false,
  retries: 0,
  workers: 1,
  reporter: [['list']],
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    screenshot: 'only-on-failure',
    ...(executablePath ? { launchOptions: { executablePath } } : {}),
  },
  expect: { timeout: 15_000 },
})
