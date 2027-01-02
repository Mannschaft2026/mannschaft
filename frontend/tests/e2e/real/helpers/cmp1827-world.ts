/**
 * CMP-261216-1827 大会の公開ページ 実機 E2E の共通部品。
 *
 * 前提: 検証専用の BE・FE・MySQL・Valkey（application-ci.yml のテスト用固定鍵で起動したもの）と、
 * `backend/scripts/seed-cmp-261216-1827-public-tournaments.js` の seed サマリー。
 * 接続先はすべて環境変数から取る（8080・3000 に固定しない）:
 *   BASE_URL / API_BASE_URL / E2E_DB_PORT（前提・故障の注入と後始末）/ E2E_VALKEY_CONTAINER（レート制限の計数の消去）
 * DB と Valkey は前提作成・故障の注入・後始末だけに使う。確かめる操作は画面（または JS を実行しない SSR の HTML 取得）で行う。
 */
import { execFileSync } from 'node:child_process'
import { existsSync, readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import { expect, type APIRequestContext, type Page } from '@playwright/test'
import { loginViaApi } from '../../fixtures/auth'

const SCRIPTS_DIR = fileURLToPath(new URL('../../../../../backend/scripts/', import.meta.url))
const SUMMARY_PATH = `${SCRIPTS_DIR}cmp-261216-1827-seed-summary.json`
const setupRequire = createRequire(`${SCRIPTS_DIR}seed-e2e-data.js`)

export const PASSWORD = 'TestPass2026!'
export const EXTENDED_SCOPE_FLAG = 'FEATURE_EXTENDED_SCOPE_ENABLED'

type Named = { id: number, slug: string, name: string }
export interface SeedSummary {
  orgs: Record<'public' | 'private' | 'empty' | 'archived' | 'provisioned' | 'deleted', Named>
  orgAdmin: { userId: number, email: string }
  teams: Record<'publicA' | 'publicB' | 'private' | 'outsider', Named>
  tournaments: Record<
    'league' | 'knockout' | 'groupKnockout' | 'private' | 'draft' | 'cancelled' | 'privateOrg'
    | 'archivedOrg' | 'provisionedOrg' | 'deletedOrg',
    { id: number, name: string }
  >
  divisions: Record<'league1' | 'league2Uncomputed' | 'knockout' | 'groupKnockout' | 'groupKnockoutFinal', number>
}

export function env(name: string): string {
  const v = process.env[name]
  if (!v) throw new Error(`環境変数 ${name} を設定すること（検証用 BE/FE/DB/Valkey の組）`)
  return v
}

/** seed サマリー（無ければ skip ではなく fail）。 */
export function loadSeed(): SeedSummary {
  if (!existsSync(SUMMARY_PATH)) {
    throw new Error(`seed サマリーが無い: ${SUMMARY_PATH}。node backend/scripts/seed-cmp-261216-1827-public-tournaments.js を先に流すこと（データが無いまま skip しない）`)
  }
  const seed = JSON.parse(readFileSync(SUMMARY_PATH, 'utf8')) as SeedSummary
  if (!seed.orgs.archived || !seed.orgAdmin) {
    throw new Error('seed サマリーが古い（アーカイブ済み・承諾前・削除済みの組織、主催組織の管理者が無い）。seed を流し直すこと')
  }
  return seed
}

export const listPath = (slug: string) => `/public/organizations/${slug}/tournaments`
export const detailPath = (slug: string, tId: number | string) => `/public/organizations/${slug}/tournaments/${tId}`

/** JS を実行しない HTTP 取得（SSR の HTML と HTTP ステータス）。 */
export async function rawHtml(request: APIRequestContext, path: string, headers: Record<string, string> = {}) {
  const res = await request.get(path, { headers, maxRedirects: 0 })
  return { status: res.status(), html: await res.text() }
}

/** 閉鎖キーの開閉（公開 API で読む。閉鎖を切り替えるのは運営の機能フラグ API）。 */
export async function extendedScopeOpen(request: APIRequestContext): Promise<boolean> {
  const res = await request.get(`${env('API_BASE_URL')}/api/v1/public/feature-flags`)
  expect(res.status(), '公開フラグ API が読めること').toBe(200)
  const flags = (await res.json()).data as Array<{ flagKey: string, enabled: boolean }>
  return flags.some(f => f.flagKey === EXTENDED_SCOPE_FLAG && f.enabled)
}

/**
 * 公開 API のレート制限の計数（Valkey の `mannschaft:rate:public-api:*`）を消す。
 *
 * 検証環境では、SSR の取得もブラウザの取得も同じ送信元 127.0.0.1 で BE に届く。集計区分（TOURNAMENT_AGGREGATE）は
 * 未ログイン 20 回／分・IP で、詳細 1 表示で 2〜3 回使うため、spec を続けて流すと 7 表示目あたりから 429 になる。
 * テスト同士が計数を持ち越さないよう各テストの前に消す（429 そのものの確かめは専用のテストで計数を使い切って行う）。
 */
export function clearPublicRateLimit(): void {
  const container = env('E2E_VALKEY_CONTAINER')
  const keys = execFileSync('docker', ['exec', container, 'valkey-cli', '--scan', '--pattern', 'mannschaft:rate:public-api:*'], { encoding: 'utf8' })
    .split('\n').map(s => s.trim()).filter(Boolean)
  if (keys.length > 0) execFileSync('docker', ['exec', container, 'valkey-cli', 'del', ...keys], { encoding: 'utf8' })
}

type Row = Record<string, unknown>
export type Db = {
  execute(sql: string, params?: unknown[]): Promise<[Row[], unknown]>
  end(): Promise<void>
}

export async function openDb(): Promise<Db> {
  const mysql = setupRequire('mysql2/promise') as { createConnection(o: Record<string, unknown>): Promise<Db> }
  return mysql.createConnection({
    host: '127.0.0.1',
    port: Number(env('E2E_DB_PORT')),
    database: process.env.E2E_DB_NAME ?? 'mannschaft',
    user: process.env.E2E_DB_USER ?? 'mannschaft',
    password: process.env.E2E_DB_PASSWORD ?? 'mannschaft',
    charset: 'utf8mb4',
  })
}

/**
 * 大会ドメインのテーブルを一時的に別名にして、その表を読む公開大会 API だけを 5xx にする（検証専用 DB の故障注入）。
 * fn の成否によらず元の名前に戻す。
 */
export async function withTableMissing<T>(db: Db, table: 'tournaments' | 'tournament_divisions', fn: () => Promise<T>): Promise<T> {
  const off = `${table}_cmp1827_off`
  await db.execute(`RENAME TABLE \`${table}\` TO \`${off}\``)
  try {
    return await fn()
  }
  finally {
    await db.execute(`RENAME TABLE \`${off}\` TO \`${table}\``)
  }
}

/** API でログインする（ログインは前提の準備。確かめる操作は画面で行う）。 */
export async function login(page: Page, email: string): Promise<void> {
  await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: env('API_BASE_URL') })
}

/** タブを選択状態になるまで押す（dev のハイドレーション前のクリックは捨てられる。public-page-tabs.spec.ts と同じ作法）。 */
export async function selectTab(page: Page, name: string | RegExp): Promise<void> {
  const tab = page.getByRole('tab', { name })
  await expect(tab).toBeVisible({ timeout: 30_000 })
  let lastClickError = ''
  const selected = expect.poll(async () => {
    try {
      await tab.click()
    }
    catch (e) {
      // ハイドレーション前の描画差し替えでクリックが外れることがある。最後の失敗はメッセージに出す。
      lastClickError = e instanceof Error ? e.message.split('\n')[0]! : String(e)
    }
    return tab.getAttribute('aria-selected')
  }, { message: `タブ ${String(name)} が選択されること`, timeout: 60_000, intervals: [1000, 2000, 3000] }).toBe('true')
  try {
    await selected
  }
  catch (e) {
    throw new Error(`タブ ${String(name)} が選択されない（最後のクリック失敗: ${lastClickError || 'なし'}）`, { cause: e })
  }
}

export function chromeLaunchOptions() {
  return {
    executablePath: process.env.PLAYWRIGHT_CHROME || undefined,
    args: ['--host-resolver-rules=MAP localhost 127.0.0.1', '--no-sandbox'],
  }
}

/** 404 のエラーページ（app/error.vue）の見出し。 */
export const NOT_FOUND_TITLE = 'このページは見つかりませんでした'
/** 404 以外のエラーページの見出し（429 はこちら）。 */
export const GENERIC_ERROR_TITLE = 'エラーが発生しました'
/** 閉鎖中のルートの 404（FEATURE_DISABLED）の見出し。 */
export const CLOSED_TITLE = '現在この機能は提供していません'
