import { defineConfig, devices } from '@playwright/test'
import dotenv from 'dotenv'
import path from 'path'

dotenv.config({ path: path.resolve(process.cwd(), '.env.test') })

const BASE_URL = process.env.BASE_URL ?? 'http://localhost:8081'

/** SYSTEM_ADMIN 専用の実機 spec（運営アカウント e2e-operator で実行。チーム ADMIN の e2e-admin とは別アカウント）。 */
const REAL_OPERATOR_SPECS = ['**/real/admin/system-admin.spec.ts', '**/real/admin/incident-banner-real.spec.ts']

export default defineConfig({
  globalSetup: './tests/e2e/global.setup.ts',
  testDir: './tests/e2e',
  fullyParallel: true,
  forbidOnly: !!process.env.CI,
  retries: process.env.CI ? 2 : 0,
  workers: process.env.CI ? 1 : undefined,
  reporter: [['list'], ['html', { outputFolder: 'playwright-report', open: 'on-failure' }]],

  use: {
    baseURL: BASE_URL,
    trace: 'on-first-retry',
    screenshot: 'only-on-failure',
    video: 'off',
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    // この環境は WSL2 mirrored networking (hostAddressLoopback=true) の影響で
    // http://localhost:<port> への接続が IPv6(::1) 側のゴーストソケット
    // （426 Upgrade Required を返す別リスナー）に落ちる既知の罠がある。
    // Chromium のホスト解決ルールで localhost を 127.0.0.1 へマップして回避する。
    // BE が発行する Cookie の domain=localhost 要件は hostname 文字列としては
    // localhost のまま維持されるため崩れない。
    launchOptions: {
      args: ['--host-resolver-rules=MAP localhost 127.0.0.1'],
    },
  },

  projects: [
    // Setup: 一般ユーザー認証状態を保存
    {
      name: 'setup-user',
      testMatch: /.*user\.setup\.ts/,
    },
    // Setup: 管理者認証状態を保存
    {
      name: 'setup-admin',
      testMatch: /.*admin\.setup\.ts/,
    },
    // Setup: 実機テスト用ユーザー認証状態を保存
    {
      name: 'setup-real-user',
      testMatch: /.*real-user\.setup\.ts/,
    },
    // メインテスト: 一般ユーザー setup 完了後に実行
    {
      name: 'chromium',
      use: {
        ...devices['Desktop Chrome'],
        storageState: 'tests/e2e/.auth/user.json',
      },
      // dependencies: ['setup-user'], // 既存 storageState を使うため一時的にコメントアウト
      // tests/e2e/real/** は chromium-real 専用（毎テストで実ログインする実機テストのため）。
      // testMatch 制限が無いとここでも二重実行され、ログイン試行回数の上限（1分あたり10回）に
      // 引っかかって偽の赤を生む。chromium はそれ以外の（モック中心の）spec のみ対象とする。
      testIgnore: ['**/real/**/*.spec.ts', '**/helpers/wait.spec.ts'],
    },
    // 管理者権限テスト（admin/ 配下のみ実行）
    {
      name: 'chromium-admin',
      use: {
        ...devices['Desktop Chrome'],
        storageState: 'tests/e2e/.auth/admin.json',
      },
      // setup-admin は .env.test の認証情報が必要。既存 storageState を使うため一時的にコメントアウト
      // dependencies: ['setup-admin'],
      testMatch: '**/admin/**/*.spec.ts',
    },
    // Setup: 実機テスト用管理者認証状態を保存
    {
      name: 'setup-real-admin',
      testMatch: /.*real-admin\.setup\.ts/,
    },
    // Setup: 実機テスト用運営アカウント（SYSTEM_ADMIN 専用・どこにも所属しない）の認証状態を保存
    {
      name: 'setup-real-operator',
      testMatch: /.*real-operator\.setup\.ts/,
    },
    // 実機テスト: 一般ユーザー（real/ 配下のみ実行）
    // storageState が存在しない場合は各テスト内の loginIfNeeded() でフォールバックする
    {
      name: 'chromium-real',
      use: {
        ...devices['Desktop Chrome'],
        storageState: 'tests/e2e/.auth/real-user.json',
      },
      testMatch: '**/real/**/*.spec.ts',
      // 所有fixture契約の8件はplaywright.restore.config.tsで省略せず別実行する。
      // F01.2.1 の実機E2E は作成データの後始末を globalTeardown で行うため、専用設定 playwright-f0121.config.ts で実行する。
      // CMP-261103-1225 の N+1 実機E2E は前提データを専用の globalSetup で作るため、専用設定 playwright-n1p1.config.ts で実行する。
      // CMP-261105-1507 の既存不具合修正の実機E2E も前提データを専用の globalSetup で作るため、専用設定 playwright-cmp1507.config.ts で実行する。
      // CMP-261113-0110 の GROUP_DM 導出名実機E2E は専用設定 playwright-gdm.config.ts で実行する。
      testIgnore: [
        // 求人の公開データを作るため、廃棄専用 DB を使う専用設定でのみ実行する。
        '**/real/cmp-261127-1119-job-draft.real.spec.ts',
        // 専用の破棄可能DBを使うコルクボード実機は専用設定で実行する。
        '**/real/cmp-261105-0350.real.spec.ts',
        '**/real/team-restore-ui.spec.ts',
        // CMP-261224-2207 は稼働モードを切り替えてサービス全体を止めるため、専用サーバー・専用DB の専用設定 playwright-cmp261224-2207.config.ts でのみ実行する。
        '**/real/cmp-261224-2207-maintenance-mode.real.spec.ts',
        '**/real/password-generator.real.spec.ts',
        '**/real/f0121-*.real.spec.ts',
        '**/real/n1p1-regression.real.spec.ts',
        '**/real/cmp1507-*.real.spec.ts',
        '**/real/chat-group-dm-derived-name.spec.ts',
        // 専用設定 playwright-cmp0900.config.ts でのみ実行（BE 8081 / FE 3001・自前で作った前提データの後始末あり）
        '**/real/cmp-261118-0900-*.real.spec.ts',
        // 専用設定 playwright-cmp261124-0159.config.ts でのみ実行（非公開チーム・閲覧者 4 種の seed と環境変数が前提。前提不足は赤で未実施を知らせる設計）
        '**/real/team-access-gate/**',
        // 専用設定 playwright-actionmemo-split.config.ts でのみ実行（wsl.exe と専用コンテナを使う）
        '**/real/action-memo-team-post-split.spec.ts',
        // CMP-260902-1017 は Actions 専用の分離DBを前提とするため、専用設定 playwright-cmp-260902-1017.config.ts でのみ実行する
        '**/real/cmp260902-1017-receipt-void.real.spec.ts',
        // CMP-260930-2356 の確定済み予約は廃棄専用DBでのみ作成する。
        '**/real/cmp-260930-2356-price-reservations.real.spec.ts',
        // CMP-260902-0058 は専用 DB と起動済みの検証 BE/FE を要求する。
        '**/real/cmp260902-0058-shared-schedule-detail.real.spec.ts',
        // CMP-260901-1246 も専用 MySQL を検証する Playwright 設定だけで実行する。
        '**/real/cmp260901-1246-calendar-color.real.spec.ts',
        // 専用設定 playwright-cmp261201-2347-closure.config.ts でのみ実行（閉鎖キー・機能別キー・公開 FAQ・公開設定を管理 API で
        // 切り替えるため、BE を共有する他 spec と並べない）
        '**/real/cmp-261201-2347-route-closure.real.spec.ts',
        '**/real/cmp-261201-2347-closed-links.real.spec.ts',
        '**/real/cmp-261217-2355-dashboard-storage.real.spec.ts',
        // 同上（陣 A4-7 の管理画面の閉鎖表示。閉鎖キーを切り替え、MySQL へ前提データを直接入れる。CMP-261217-2355）
        '**/real/cmp-261217-2355-a4-7-admin-closure.real.spec.ts',
        // 専用設定 playwright-cmp261217-2357.config.ts でのみ実行（招待で所属を足し、同じユーザー・同じスコープのアルバム件数を数えるため、並列に流すと衝突する）
        '**/real/cmp-261217-2357-*.real.spec.ts',
        // 専用設定 playwright-cmp261227-0406.config.ts でのみ実行（本番ビルドの FE と、専用の前提データが要る）
        '**/real/cmp-261227-0406-*.real.spec.ts',
      ],
      dependencies: ['setup-real-user'],
    },
    // 実機テスト: 管理者（real/admin/ 配下のみ実行）
    {
      name: 'chromium-real-admin',
      use: {
        ...devices['Desktop Chrome'],
        storageState: 'tests/e2e/.auth/real-admin.json',
      },
      testMatch: '**/real/admin/**/*.spec.ts',
      // SYSTEM_ADMIN 専用の spec は運営アカウント（chromium-real-operator）で実行する（戦役 Z-A PR2: 運営はテナントに所属しない）
      testIgnore: REAL_OPERATOR_SPECS,
      dependencies: ['setup-real-admin'],
    },
    // 実機テスト: 運営アカウント（SYSTEM_ADMIN 専用。チーム・組織に所属しない）
    {
      name: 'chromium-real-operator',
      use: {
        ...devices['Desktop Chrome'],
        storageState: 'tests/e2e/.auth/real-operator.json',
      },
      testMatch: REAL_OPERATOR_SPECS,
      dependencies: ['setup-real-operator'],
    },
  ],

  timeout: 60_000,
  expect: {
    timeout: 5_000,
  },

  // テスト実行前に dev サーバーを起動する場合は有効化
  // NUXT_IGNORE_LOCK=1: 既存 dev サーバーのロックファイルを無視して reuseExistingServer が
  // 正しく動作するよう設定。既存サーバーが起動中の場合は URL チェックで reuse される。
  webServer: {
    command: `npm run dev -- --port ${new URL(BASE_URL).port || '8081'}`,
    // readiness チェックは Node の http クライアントで行われ Chromium の
    // host-resolver-rules の恩恵を受けないため、ここだけ 127.0.0.1 で疎通確認する
    // （use.baseURL は BASE_URL のまま維持し、Cookie domain 要件は崩さない）。
    url: BASE_URL.replace('localhost', '127.0.0.1'),
    reuseExistingServer: true,
    timeout: 240_000,
    env: {
      ...process.env,
      NUXT_IGNORE_LOCK: '1',
      NUXT_API_PROXY: 'true',
      // /api/v1/** → http://127.0.0.1:8080 へのプロキシを有効化
      // reuseExistingServer=true で既存サーバーを再利用する場合は
      // そのサーバーも NUXT_API_PROXY=true で起動されている必要がある
    },
  },
})
