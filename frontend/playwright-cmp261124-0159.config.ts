import { defineConfig, devices } from '@playwright/test'

/**
 * CMP-261124-0159 AC-0159-88（チーム配下の全画面の「見つかりません」）実機E2E 専用設定。
 * 検証用 BE 8081 / 検証用 FE 3001 を既定にする（本陣 8080/3000 は使わない）。ログインは spec 内で行うため setup プロジェクトは持たない。
 * 非公開チームの検証は AC88_PRIVATE_TEAM_SLUG（必要なら AC88_VIEWER_EMAIL / AC88_VIEWER_PASSWORD）を指定して流す。
 * cmp0159-members-only.real.spec.ts（公開範囲の変更〜各ロールの閲覧上限の一気通貫）は前提データを自分で作って後始末する。
 * CMP0159_SYSADMIN_EMAIL / CMP0159_SYSADMIN_PASSWORD（チームのロール割当の無い SYSTEM_ADMIN）が要る。
 */
process.env.API_BASE_URL ||= 'http://localhost:8081'
process.env.BASE_URL ||= 'http://localhost:3001'

export default defineConfig({
  testDir: './tests/e2e/real',
  testMatch: ['team-access-gate/ac-0159-88.real.spec.ts', 'team-access-gate/cmp0159-members-only.real.spec.ts'],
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
