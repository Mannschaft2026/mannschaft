import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261201-2347 陣 A4-1（先行リリースの範囲外ルート閉鎖）と陣 A4-2（範囲内画面から閉鎖先への導線を消す）の実機E2E 専用設定。
 * 閉鎖キーを切り替える容量カードと、範囲内の管理画面の閉鎖表示の実機E2E（CMP-261217-2355 陣 A4-7）もここで流す。
 * 検証用 BE 8081 / 検証用 FE 3001 を既定にする（本陣 8080/3000 は使わない）。ログインは spec 内で行うため setup プロジェクトは持たない。
 *
 * playwright-real.config.ts（chromium-real）から外して、この設定でだけ流す理由:
 * - 閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED と機能別キーを管理 API で切り替える（終わったら元へ戻す）ため、
 *   同じ BE を共有する他の spec と並べると互いの前提を壊す。
 * - 前提は「seed の既定（閉鎖キー OFF＝閉鎖中）」。範囲外 API を開いて回す e2e-real-smoke（閉鎖キー ON）とは別枠にする。
 *
 * 実行例（BE・FE・MySQL・Valkey を起動し seed-e2e-data.js を投入済みの状態で）:
 *   npx playwright test -c playwright-cmp261201-2347-closure.config.ts --trace off
 */
process.env.API_BASE_URL ||= 'http://localhost:8081'
process.env.BASE_URL ||= 'http://localhost:3001'

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: [
    'cmp-261201-2347-route-closure.real.spec.ts',
    'cmp-261201-2347-closed-links.real.spec.ts',
    'cmp-261217-2355-dashboard-storage.real.spec.ts',
    'cmp-261217-2355-a4-7-admin-closure.real.spec.ts',
  ],
  // 並列にしない理由: 対象の spec はいずれも BE 全体で共有する閉鎖キー（と機能別キー・公開 FAQ・公開設定）を管理 API で
  // 書き換え、FE サーバーの閉鎖判定（5 秒 TTL）が切り替わるのを待ってから画面を見る。ワーカーを並べると、ある spec が開いた
  // 閉鎖キーの下で別の spec が「閉鎖中」の検証を走らせて互いの前提を壊す。各 spec の中も serial（前段の状態を後段が使う）。
  // よってこの設定の既定ワーカー数は 1 で、TEST_CONVENTION.md §9 の「既定ワーカー数での成功」もこの値で確かめる。
  fullyParallel: false,
  retries: 0,
  workers: 1,
  reporter: [['list']],
  use: {
    ...devices['Desktop Chrome'],
    baseURL: process.env.BASE_URL,
    trace: 'off',
    screenshot: 'only-on-failure',
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    launchOptions: {
      executablePath: process.env.PW_CHROMIUM_PATH || undefined,
      args: ['--host-resolver-rules=MAP localhost 127.0.0.1'],
    },
  },
  timeout: 300_000,
  expect: { timeout: 20_000 },
})
