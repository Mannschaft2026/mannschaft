import { defineConfig, devices } from '@playwright/test'
import dotenv from 'dotenv'
import path from 'path'

dotenv.config({ path: path.resolve(process.cwd(), '.env.test'), quiet: true })

// .env.test は .gitignore 対象（追跡外）のため、未設定環境では API_BASE_URL が
// 空文字（baseURL相対）になり fixtures/auth.ts の loginViaApi が Nuxt(3000) に
// /api/v1/auth/login を投げて 404 → setup が落ちて後続が全skipのまま exit code 0 になる
// （偽の緑）。実機構成は本陣ポート規約（BE=8080）を既定値として明示する。
if (!process.env.API_BASE_URL) {
  process.env.API_BASE_URL = 'http://localhost:8080'
}

export default defineConfig({
  testDir: './tests/e2e',
  fullyParallel: false,
  retries: 0,
  workers: 1,
  reporter: [['list']],
  use: {
    baseURL: process.env.BASE_URL ?? 'http://localhost:3000',
    trace: 'on-first-retry',
    screenshot: 'only-on-failure',
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    // localhost の URL 文字列は Cookie の同一サイト判定のため維持しつつ、
    // Chromium が WSL2 mirrored networking の IPv6 ゴーストソケットへ接続するのを防ぐ。
    launchOptions: {
      args: ['--host-resolver-rules=MAP localhost 127.0.0.1'],
    },
  },
  projects: [
    {
      name: 'setup-real-user',
      testMatch: /.*real-user\.setup\.ts/,
    },
    {
      name: 'setup-real-admin',
      testMatch: /.*real-admin\.setup\.ts/,
    },
    {
      name: 'chromium-real',
      use: {
        ...devices['Desktop Chrome'],
        storageState: 'tests/e2e/.auth/real-user.json',
      },
      testMatch: '**/real/**/*.spec.ts',
      // 所有fixture契約の8件はplaywright.restore.config.tsで省略せず別実行する。
      // F01.2.1 の実機E2E は作成データの後始末を globalTeardown で行うため、専用設定 playwright-f0121.config.ts で実行する。
      // L1-M の実機E2Eは検体入り BE（./gradlew bootRunModuleEventE2e）が無いと必ず失敗するため、L1M_E2E=1 の時だけ流す。
      testIgnore: [
        // 廃棄専用 DB を使う専用設定でのみ実行する。
        '**/real/cmp-261127-1119-job-draft.real.spec.ts',
        // 専用の破棄可能DBを使うコルクボード実機は専用設定で実行する。
        '**/real/cmp-261105-0350.real.spec.ts',
        // CMP-260917-0122 は閉鎖フラグを変更するため専用 DB と専用設定だけで実行する。
        '**/real/cmp-260917-0122-packages.real.spec.ts',
        '**/real/team-restore-ui.spec.ts',
        // CMP-261224-2207 は稼働モードを切り替えてサービス全体を止めるため、専用サーバー・専用DB の専用設定 playwright-cmp261224-2207.config.ts でのみ実行する。
        '**/real/cmp-261224-2207-maintenance-mode.real.spec.ts',
        '**/real/f0121-*.real.spec.ts',
        '**/real/n1p1-regression.real.spec.ts',
        '**/real/cmp1507-*.real.spec.ts',
        // 専用設定 playwright-cmp0726.config.ts でのみ実行（BE 8081 / FE 3001・自前で作った前提データの後始末あり）
        '**/real/cmp-261116-0726-*.real.spec.ts',
        // 専用設定 playwright-cmp0900.config.ts でのみ実行（BE 8081 / FE 3001・自前で作った前提データの後始末あり）
        '**/real/cmp-261118-0900-*.real.spec.ts',
        // 専用設定 playwright-cmp261224-1538.config.ts でのみ実行（検証用 DB へ docker exec して永続化確認・後始末をする）
        '**/real/cmp-261224-1538-onboarding.real.spec.ts',
        // CMP-260903-0658 は専用環境でのみ実行する（共有 DB への混在を防ぐ）。
        '**/real/cmp-260903-0658-shift-transition.real.spec.ts',
        // 専用設定 playwright-cmp261124-0159.config.ts でのみ実行（非公開チーム・閲覧者 4 種の seed と環境変数が前提。前提不足は赤で未実施を知らせる設計）
        '**/real/team-access-gate/**',
        // CMP-260930-2346 は専用DBを明示する専用設定でのみ実行する（共有DBへの混在を防ぐ）。
        '**/real/cmp-260930-2346-attendance-start.real.spec.ts',
        // CMP-260930-2356 の確定済み予約は廃棄専用DBでのみ作成する。
        '**/real/cmp-260930-2356-price-reservations.real.spec.ts',
        // CMP-260910-1608 は専用DB・専用コンテナを検証する設定でのみ実行する（共有DBへの混在を防ぐ）。
        '**/real/g3457-admin-batch-real.spec.ts',
        // 専用設定 playwright-cmp261201-2347-closure.config.ts でのみ実行（閉鎖キー・機能別キーを管理 API で切り替えるため、BE を共有する他 spec と並べない）
        '**/real/cmp-261201-2347-route-closure.real.spec.ts',
        // 同上（A4-2 の導線閉鎖の実機E2E。閉鎖キーと公開 FAQ・公開設定を切り替えるため専用設定でだけ流す）
        '**/real/cmp-261201-2347-closed-links.real.spec.ts',
        // 同上（容量カードの実機E2E。閉鎖キーを切り替えるため専用設定でだけ流す。CMP-261217-2355）
        '**/real/cmp-261217-2355-dashboard-storage.real.spec.ts',
        // 同上（陣 A4-7 の管理画面の閉鎖表示。閉鎖キーを切り替え、MySQL へ前提データを直接入れる。CMP-261217-2355）
        '**/real/cmp-261217-2355-a4-7-admin-closure.real.spec.ts',
        // 専用設定 playwright-cmp261217-2357.config.ts でのみ実行（招待で所属を足し、同じユーザー・同じスコープのアルバム件数を数えるため、並列に流すと衝突する）
        '**/real/cmp-261217-2357-*.real.spec.ts',
        // 専用設定 playwright-cmp261230-0622.config.ts でのみ実行（専用 DB・MinIO が前提で、DB を直接書き換え、閉鎖キーを一時的に開く）
        '**/real/cmp-261230-0622-*.real.spec.ts',
        // 専用設定 playwright-actionmemo-split.config.ts でのみ実行（wsl.exe と専用コンテナを使う）
        '**/real/action-memo-team-post-split.spec.ts',
        // CMP-260902-1017 は Actions 専用の分離DBを前提とするため、専用設定 playwright-cmp-260902-1017.config.ts でのみ実行する
        '**/real/cmp260902-1017-receipt-void.real.spec.ts',
        // CMP-260902-0058 は専用 DB と起動済みの検証 BE/FE を要求する。
        '**/real/cmp260902-0058-shared-schedule-detail.real.spec.ts',
        // CMP-260901-1246 も専用 MySQL を検証する Playwright 設定だけで実行する。
        '**/real/cmp260901-1246-calendar-color.real.spec.ts',
        // 専用設定 playwright-cmp-261224-0933.config.ts でのみ実行（検証専用の使い捨て DB と後始末の SQL を使う）
        '**/real/cmp-261224-0933-family-team.real.spec.ts',
        // 送信 Webhook の実配信（CMP-261225-1649）は、検証用の HTTPS 受信先と検証用 DB を環境変数で渡した時だけ流す。
        ...(process.env.WEBHOOK_RECEIVER_CONTROL_URL ? [] : ['**/real/cmp-261225-1649-webhook-delivery.real.spec.ts']),
        // 戦役 Z-B（F10.9 サポート閲覧）は利用者の登録・有効化・運営権限の付与を SQL で行うため、専用設定 playwright-z-b-support-access.config.ts でだけ流す。
        '**/real/z-b-support-access.real.spec.ts',
        // 専用設定 playwright-cmp261227-0056.config.ts でのみ実行（検証用 DB へ docker exec して永続化確認・後始末をする）
        '**/real/cmp-261227-0056-todo.real.spec.ts',
        // 専用設定 playwright-cmp261227-0843.config.ts でのみ実行（検証用 DB へ docker exec して永続化確認・後始末をする）
        '**/real/cmp-261227-0843-todo-delete.real.spec.ts',
        // 専用設定 playwright-cmp261227-2202.config.ts でのみ実行（専用 DB・MinIO が前提で、閉鎖キーを一時的に開く）
        '**/real/cmp-261227-2202-*.real.spec.ts',
        ...(process.env.L1M_E2E === '1' ? [] : [
          '**/real/l1m-module-events.real.spec.ts',
          '**/real/module-event-admin.real.spec.ts',
        ]),
      ],
      dependencies: ['setup-real-user', 'setup-real-admin'],
    },
  ],
  timeout: 60_000,
  expect: { timeout: 8_000 },
  // webServer は既存サーバーを使用するため無効化
  // webServer: { ... }
})
