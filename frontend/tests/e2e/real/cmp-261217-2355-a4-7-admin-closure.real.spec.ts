import {
  expect,
  test,
  type APIRequestContext,
  type APIResponse,
  type Browser,
  type BrowserContext,
  type Page,
} from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * CMP-261217-2355 陣 A4-7: 範囲内の管理画面に残る範囲外の表示を、閉鎖中は隠すことの実機E2E（実BE・実FE・MySQL・Valkey。モックなし）。
 *
 * 仕様は docs/features/early_release/README.md の「A4-7」節、受け入れ条件は陣立て書 §5（AC-1〜AC-19）。
 * モックの巡回（early-release-closed-links-patrol.spec.ts）が BE を持たないため確かめられない次を、実際のログインセッションで踏む。
 * 閉鎖中を主に、開放中を対照（偽の緑の防止）にする。
 *
 * - 機能設定（チーム・組織 /modules）: 範囲外のモジュール名・有料の札・料金の語が無い。使い方の制限の説明は閉鎖用（AC-1・AC-10・T12）。
 *   範囲外モジュールの切替を API で直接送ると、有効化・無効化とも 403 FEATURE_GATE_001・DB 不変（AC-2）。
 * - ご利用ガイド（/guide）: 有料の札・料金の Q&A・プランへの導線が無く、範囲外の語を含まない（AC-10）。
 * - 管理コンソール（/admin）: 見出しの説明・承認待ちカードの説明が閉鎖用で、予約・予算などのカードが無い（T12）。
 * - サイドバーの「使い方」: 閉鎖中は「使い方・上限」（料金の語なし。T12）。
 * - 権限の初期設定ダイアログ: 閉鎖中は 2 件（ファイル管理なし）で注記が閉鎖用（AC-7・T12）。
 * - チーム基本情報（/info）: タイムゾーン・地図は出し、予約の補足は出さない。公開範囲変更の確認に、ファイル共有・サイネージの注意書きが無い（AC-11・T12）。
 * - 通知設定（/settings/notifications）: 範囲外の種別が無く、画面の保存は閉鎖の表示版を添えて通る。範囲外を含む PUT は 403（AC-6）。
 * - 権限グループ: 閉鎖中の新規作成で範囲外は選べず、範囲外を含む作成は 403。範囲外を含むグループの複製は 403、範囲内だけのグループの
 *   複製は全権限を写す。割当済みの範囲外の権限は名前の変更で消えない。単件の割当・解除で他の割当が消えない（AC-8・AC-15・AC-18）。
 * - 組織の翻訳管理（/organizations/{slug}/translations）: 閉鎖表示になり、翻訳 API を呼ばず、入口が無い（AC-12）。
 * - 印鑑・活動記録の添付（A4-5 の決定）: 閉鎖中も範囲内で使える（添付は一覧の表示まで。ダウンロード URL の発行は、
 *   この検証環境に R2 互換ストレージとストレージ ACL 台帳の行が無く用意できないため見ない）。
 * - T9 の番人台帳で「要確認」のまま入った文言（印鑑の押印履歴の WORKFLOW・サポート閲覧の使い方の limits・フォームの検証文言）が
 *   閉鎖中に範囲内の画面で描画されるか。
 * - 横断検索（/search・ヘッダの検索候補・GET /api/v1/search。T14）: 開放中に出る共有ファイルが、閉鎖中は件数・結果・typeCounts の
 *   キー・「ファイル」タブ・結果カード・候補のどれにも出ず、?type=FILE の直打ちでも FILE で検索しない（PR #6831）。
 * - ロール横断: 権限あり（管理者）／権限なし（一般メンバー）／他テナント／未ログインで、画面の表示と URL 直打ちを踏む。
 *
 * 【前提】seed-e2e-data.js 投入済み（e2e-operator / e2e-admin / e2e-user / e2e-dummy-6 / e2e-dummy-11、
 * チーム fc-u-18（id=1）、組織 日本サッカー協会（s-f78916b0、id=1）・FC東京ユースアカデミー（s-98024ad7））。
 * 閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED は開始時に閉（OFF）へそろえ、終了時に開始前の値へ戻す。
 * API を使うのはログイン・フラグの切り替え・前提データ（権限グループ・割当・添付のファイル行）の用意と後始末・認可境界の直送・
 * 状態の確認だけ。画面の判定は DOM とブラウザが出した要求で行う。
 * この spec が作るデータ（名前が `A47R-<実行ID>` の権限グループ・その割当、`A47R-<実行ID>` の共有フォルダ・ファイル行と
 * 活動記録 1 の添付の参照、横断検索用の `A47R-<実行ID>-search-folder` とその共有ファイル 1 件、その検索語の検索履歴）は
 * 終了時に片付ける。添付のファイル行は MySQL へ直接入れる（`docker exec`。この検証環境に
 * R2 互換ストレージが無く、アップロード API を通せないため）。
 *
 * 範囲外の語の検査（wordsIn）は expect.soft にする。見つかった文言は欠陥として報告し、後段の確認（権限グループの前提データなど）は
 * 止めずに続ける（期待値は緩めない。soft の失敗もテストの失敗になる）。
 *
 * 実行例: npx playwright test -c playwright-cmp261201-2347-closure.config.ts cmp-261217-2355-a4-7 --trace off
 */

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'default' })

const API = process.env.API_BASE_URL ?? 'http://localhost:8081'
const PASSWORD = 'TestPass2026!'
const CLOSURE_KEY = 'FEATURE_EXTENDED_SCOPE_ENABLED'
const VIEW_HEADER = 'X-Extended-Scope-View'
/** 閉鎖文言（ja の loadErrorState.states.featureDisabled.title）。 */
const CLOSED_TITLE = '現在この機能は提供していません'

const TEAM = 'fc-u-18'
const TEAM_ID = 1
const ORG = 's-f78916b0'
const ORG_ID = 1
/** e2e-dummy-6 が MEMBER の組織（組織の一般メンバーの視点）。 */
const MEMBER_ORG = 's-98024ad7'
const RUN = `A47R-${Date.now().toString(36)}`

interface Account {
  label: string
  email: string
}
const OPERATOR: Account = { label: 'SYSTEM_ADMIN', email: 'e2e-operator@test.mannschaft.local' }
const ADMIN: Account = {
  label: 'チーム・組織の管理者（権限あり）',
  email: 'e2e-admin@test.mannschaft.local',
}
const MEMBER: Account = {
  label: 'チームの一般メンバー（権限なし）',
  email: 'e2e-user@test.mannschaft.local',
}
const ORG_MEMBER: Account = {
  label: '組織の一般メンバー（権限なし）',
  email: 'e2e-dummy-6@test.mannschaft.local',
}
const OTHER: Account = {
  label: '他テナントのメンバー',
  email: 'e2e-dummy-11@test.mannschaft.local',
}
const MEMBER_USER_ID = 3

/** 範囲外のモジュール名（BE の ModuleExtendedScope の範囲外。開放中のカタログに実在するもの）。 */
const OUT_MODULE_NAMES = [
  '決済',
  '予約管理',
  'シフト管理',
  '備品管理',
  '大会・トーナメント',
  'イベント',
  '予算管理',
]
/** 範囲内のモジュール名（閉鎖中のカタログに出るもの）。 */
const IN_MODULE_NAME = 'ギャラリー'
/** 範囲外の機能に触れる語（陣立て書 AC-10 の 6 語に、管理画面に残っていた範囲外の語を足したもの）。 */
const OUT_WORDS = [
  '試合',
  'ファイル',
  '有料',
  'プラン',
  '料金',
  '契約',
  '決済',
  '予約',
  'シフト',
  '予算',
  '支払',
  'マッチング',
  'サイネージ',
  '店舗',
]

/** 範囲外の権限 ID（GET /api/v1/permissions の開放中だけに出る）。 */
const PERM_SHIFTS = 25 // MANAGE_SHIFTS
const PERM_FILES = 7 // MANAGE_FILES
/** 範囲内の権限 ID。 */
const PERM_SCHEDULES = 6 // MANAGE_SCHEDULES
const PERM_POSTS = 8 // MANAGE_POSTS
/** 範囲外モジュール shift の moduleId（seed V2.024）。 */
const SHIFT_MODULE_ID = 35

/** 範囲外の語を含む行（語と行の組）。失敗したときにどの文言かが分かるよう、行ごと返す。 */
function wordsIn(text: string, words: string[]): string[] {
  return text
    .split('\n')
    .map((line) => line.trim())
    .flatMap((line) =>
      words.filter((w) => line.includes(w)).map((w) => `${w}: ${line.slice(0, 120)}`),
    )
}

// ---------------------------------------------------------------------------
// ログイン状態（同一メールの連続ログイン制限に当たらないよう、アカウントごとに 1 回だけ作る）
// ---------------------------------------------------------------------------
type SessionState = Awaited<ReturnType<BrowserContext['storageState']>>
const sessionStates = new Map<string, Promise<SessionState>>()

async function createSession(browser: Browser, account: Account): Promise<SessionState> {
  const ctx = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  try {
    await loginViaApi(
      await ctx.newPage(),
      { email: account.email, password: PASSWORD },
      { apiBaseUrl: API },
    )
    return await ctx.storageState()
  } finally {
    await ctx.close()
  }
}

function stateOf(browser: Browser, account: Account): Promise<SessionState> {
  let p = sessionStates.get(account.email)
  if (!p) {
    p = createSession(browser, account)
    sessionStates.set(account.email, p)
  }
  return p
}

interface Watched {
  page: Page
  /** ブラウザが出した API 要求（`METHOD /path`）。 */
  apiCalls: () => string[]
}

/**
 * 未ログイン（account が null）またはログイン済みの独立コンテキストで fn を実行する。
 * 管理者がチーム・組織の画面を開くと権限の初期設定ダイアログ（モーダル）が出るので、keepSetupDialog でない限り
 * 「あとで決める」で閉じる（保存はしない）。
 */
async function withPage(
  browser: Browser,
  account: Account | null,
  fn: (w: Watched) => Promise<void>,
  options: { keepSetupDialog?: boolean; init?: string } = {},
): Promise<void> {
  const ctx = await browser.newContext({
    storageState: account ? await stateOf(browser, account) : { cookies: [], origins: [] },
  })
  try {
    if (options.init) await ctx.addInitScript(options.init)
    const page = await ctx.newPage()
    page.setDefaultTimeout(30_000)
    page.setDefaultNavigationTimeout(120_000)
    const calls: string[] = []
    page.on('request', (r) => {
      const { pathname } = new URL(r.url())
      if (pathname.startsWith('/api/')) calls.push(`${r.method()} ${pathname}`)
    })
    if (!options.keepSetupDialog) {
      await page.addLocatorHandler(page.getByTestId('member-permission-setup'), async () => {
        await page.getByTestId('member-permission-setup-later').click()
      })
    }
    await fn({ page, apiCalls: () => [...calls] })
  } finally {
    await ctx.close()
  }
}

async function open(page: Page, path: string): Promise<void> {
  await page.goto(path, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
}

/** スコープのサイドバー（狭い幅ではメニューのダイアログ）を開き、折りたたまれた分類をすべて広げて返す。 */
async function openSidebar(page: Page): Promise<ReturnType<Page['getByRole']>> {
  await page.locator('main').getByRole('button', { name: 'メニュー' }).click()
  const sidebar = page.getByRole('dialog').filter({ has: page.getByRole('navigation') })
  await expect(sidebar).toBeVisible()
  const groups = sidebar.getByRole('navigation').getByRole('button')
  const count = await groups.count()
  for (let i = 0; i < count; i++) {
    const g = groups.nth(i)
    if ((await g.getAttribute('aria-expanded')) !== 'true') await g.click()
  }
  return sidebar
}

async function withApi<T>(
  browser: Browser,
  account: Account,
  fn: (req: APIRequestContext) => Promise<T>,
): Promise<T> {
  const ctx = await browser.newContext({ storageState: await stateOf(browser, account) })
  try {
    return await fn(ctx.request)
  } finally {
    await ctx.close()
  }
}

/** 応答の error.code。本文が空（401 など）なら undefined。本文が JSON でなければ JSON.parse の例外をそのまま上げる。 */
async function errorCode(res: APIResponse): Promise<string | undefined> {
  const body = await res.text()
  if (body.trim() === '') return undefined
  return (JSON.parse(body) as { error?: { code?: string } }).error?.code
}

// ---------------------------------------------------------------------------
// 閉鎖キー
// ---------------------------------------------------------------------------
async function readClosureFlag(browser: Browser): Promise<boolean> {
  return withApi(browser, OPERATOR, async (req) => {
    const res = await req.get(`${API}/api/v1/system-admin/feature-flags`)
    expect(res.status(), '管理 API のフラグ一覧').toBe(200)
    const flags = ((await res.json()) as { data: { flagKey: string; isEnabled: boolean }[] }).data
    const flag = flags.find((f) => f.flagKey === CLOSURE_KEY)
    expect(flag, `${CLOSURE_KEY} の行が DB にある`).toBeDefined()
    return flag!.isEnabled
  })
}

/** 閉鎖キーを BE の管理 API だけで切り替える（FE の追従は待たない。後始末用: FE が止まっていても BE の状態は戻す）。 */
async function putClosureFlag(browser: Browser, isOpen: boolean): Promise<void> {
  await withApi(browser, OPERATOR, async (req) => {
    const res = await req.put(`${API}/api/v1/system-admin/feature-flags/${CLOSURE_KEY}`, {
      data: { isEnabled: isOpen },
    })
    expect(res.status(), `${CLOSURE_KEY} を ${isOpen} に更新`).toBe(200)
  })
}

/** 閉鎖キーを切り替え、FE サーバーの閉鎖判定（5 秒 TTL）が追従するまで待つ（範囲外ページ /pricing が開放 200・閉鎖 404）。 */
async function setClosureOpen(browser: Browser, isOpen: boolean): Promise<void> {
  await putClosureFlag(browser, isOpen)
  const ctx = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  try {
    await expect
      .poll(
        async () =>
          (
            await ctx.request.get('/pricing', { headers: { Accept: 'text/html' }, maxRedirects: 0 })
          ).status(),
        {
          message: `FE サーバーの閉鎖判定が切り替わる（開放=${isOpen}）`,
          timeout: 60_000,
          intervals: [1_000, 2_000],
        },
      )
      .toBe(isOpen ? 200 : 404)
  } finally {
    await ctx.close()
  }
}

// ---------------------------------------------------------------------------
// 権限グループの前提データ（API は前提・後始末・状態の確認と、認可境界の直送だけに使う）
// ---------------------------------------------------------------------------
interface PermissionGroup {
  id: number
  name: string
  targetRole: string
  permissions: string[]
  restrictedByExtendedScope?: boolean
}

async function teamGroups(
  req: APIRequestContext,
): Promise<{ view: string | undefined; groups: PermissionGroup[] }> {
  const res = await req.get(`${API}/api/v1/teams/${TEAM}/permission-groups`)
  expect(res.status(), 'チームの権限グループ一覧').toBe(200)
  const body = (await res.json()) as {
    data: {
      id: number
      name: string
      targetRole: string
      permissions: (string | { name: string })[]
      restrictedByExtendedScope?: boolean
    }[]
  }
  return {
    view: res.headers()[VIEW_HEADER.toLowerCase()],
    groups: body.data.map((g) => ({
      id: g.id,
      name: g.name,
      targetRole: g.targetRole,
      permissions: g.permissions.map((p) => (typeof p === 'string' ? p : p.name)).sort(),
      restrictedByExtendedScope: g.restrictedByExtendedScope,
    })),
  }
}

async function ownGroups(req: APIRequestContext): Promise<PermissionGroup[]> {
  return (await teamGroups(req)).groups.filter((g) => g.name.startsWith(RUN))
}

async function createTeamGroup(
  req: APIRequestContext,
  name: string,
  permissionIds: number[],
  view?: string,
): Promise<APIResponse> {
  return req.post(`${API}/api/v1/teams/${TEAM}/permission-groups`, {
    data: { name, targetRole: 'MEMBER', permissionIds },
    headers: view ? { [VIEW_HEADER]: view } : {},
  })
}

async function memberGroupIds(req: APIRequestContext, userId: number): Promise<number[]> {
  const res = await req.get(`${API}/api/v1/teams/${TEAM}/members?size=100`)
  expect(res.status(), 'チームのメンバー一覧（管理者）').toBe(200)
  const rows = (
    (await res.json()) as { data: { userId: number; permissionGroups: { id: number }[] }[] }
  ).data
  const row = rows.find((r) => r.userId === userId)
  expect(row, `利用者 ${userId} が ${TEAM} のメンバー`).toBeDefined()
  return row!.permissionGroups.map((g) => g.id).sort((a, b) => a - b)
}

/** 実行中に作った権限グループの ID（後始末用）。 */
const createdGroupIds = new Set<number>()

// ---------------------------------------------------------------------------
// 活動記録の添付の前提データ（MySQL へ直接入れる。コンテナ名は CMP2347_MYSQL_CONTAINER、既定 mannschaft-mysql）
// ---------------------------------------------------------------------------
const MYSQL_CONTAINER = process.env.CMP2347_MYSQL_CONTAINER ?? 'mannschaft-mysql'
const MYSQL_DATABASE = process.env.CMP2347_MYSQL_DATABASE ?? 'mannschaft'
const ACTIVITY_ID = 1
/** seed-e2e-data.js の活動記録の題名（fc-u-18。添付なしで作られる）。 */
const ACTIVITY_TITLE = '春季合宿2026'

function sql(statement: string): string {
  return execFileSync(
    'docker',
    [
      'exec',
      '-i',
      MYSQL_CONTAINER,
      'sh',
      '-c',
      'MYSQL_PWD="${MYSQL_ROOT_PASSWORD:-root}" exec mysql -uroot --default-character-set=utf8mb4 -N -B --raw "$1"',
      'mysql',
      MYSQL_DATABASE,
    ],
    { input: statement, encoding: 'utf8', timeout: 60_000 },
  ).trim()
}

/** 挿入した行の ID（`SELECT @a, @b, …` の出力）を、件数と正の整数であることを確かめて返す。 */
function insertedIds(out: string, count: number): number[] {
  const ids = out.split('\t').map(Number)
  expect(
    ids.length === count && ids.every((id) => Number.isInteger(id) && id > 0),
    `挿入した行の ID（${count} 件）: ${out}`,
  ).toBe(true)
  return ids
}

interface AttachmentFixture {
  folderId: number
  fileIds: number[]
  names: string[]
}

/** 前提データの活動記録の添付（この実行が入れた値）。後始末はこの値のままのときだけ戻す。 */
function attachmentsJson(fileIds: number[]): string {
  return JSON.stringify({ file_ids: fileIds })
}

function deleteAttachmentRows(folderId: number, fileIds: number[]): void {
  sql(
    `DELETE FROM shared_files WHERE id IN (${fileIds.join(',')}) AND folder_id = ${folderId} AND name LIKE '${RUN}-%';`,
  )
  sql(`DELETE FROM shared_folders WHERE id = ${folderId} AND name = '${RUN}-folder';`)
}

function createAttachmentFixture(): AttachmentFixture {
  // seed-e2e-data.js の活動記録（fc-u-18 の「春季合宿2026」、添付なし）であることを確かめてから触る。
  // ID は seed が固定しないので、別の記録や既存の添付を上書きしないよう、条件が合わなければ何も変えずに止める
  const original = sql(
    `SELECT IFNULL(attachments, '__NULL__') FROM activity_results
     WHERE id = ${ACTIVITY_ID} AND scope_type = 'TEAM' AND scope_id = ${TEAM_ID}
       AND title = '${ACTIVITY_TITLE}' AND deleted_at IS NULL;`,
  )
  expect(
    original,
    `活動記録 ${ACTIVITY_ID} が seed の「${ACTIVITY_TITLE}」（${TEAM} の記録・添付なし）である`,
  ).toBe('__NULL__')
  const names = [`${RUN}-plan.pdf`, `${RUN}-photo.jpg`]
  // 1 接続・1 トランザクションで入れる（途中の文が失敗すると mysql が止まり、接続が切れて全体が巻き戻る。作りかけの行を残さない）。
  // 添付の UPDATE は「まだ添付なし」の条件付きで、更新件数（@updated）も返す
  const out = insertedIds(
    sql(
      `START TRANSACTION;
     INSERT INTO shared_folders (scope_type, team_id, name, created_by, created_at, updated_at)
     VALUES ('TEAM', ${TEAM_ID}, '${RUN}-folder', 4, NOW(6), NOW(6));
     SET @folder = LAST_INSERT_ID();
     INSERT INTO shared_files (folder_id, name, file_key, file_size, content_type, created_by, created_at, updated_at)
     VALUES (@folder, '${names[0]}', 'e2e/${RUN}/0', 1024, 'application/pdf', 4, NOW(6), NOW(6));
     SET @f0 = LAST_INSERT_ID();
     INSERT INTO shared_files (folder_id, name, file_key, file_size, content_type, created_by, created_at, updated_at)
     VALUES (@folder, '${names[1]}', 'e2e/${RUN}/1', 1024, 'image/jpeg', 4, NOW(6), NOW(6));
     SET @f1 = LAST_INSERT_ID();
     UPDATE activity_results SET attachments = CONCAT('{"file_ids":[', @f0, ',', @f1, ']}'), updated_at = updated_at
     WHERE id = ${ACTIVITY_ID} AND title = '${ACTIVITY_TITLE}' AND attachments IS NULL;
     SET @updated = ROW_COUNT();
     COMMIT;
     SELECT @folder, @f0, @f1, @updated + 1;`,
    ),
    4,
  )
  const folderId = out[0]!
  const fileIds = out.slice(1, 3)
  if (out[3] !== 2) {
    // 確認の後に別の処理が添付を入れた: 自分の行だけ消して止める（その添付には触らない）
    deleteAttachmentRows(folderId, fileIds)
    expect(out[3]! - 1, `活動記録 ${ACTIVITY_ID} の添付を前提データにできた（更新 1 件）`).toBe(1)
  }
  return { folderId, fileIds, names }
}

function removeAttachmentFixture(f: AttachmentFixture): void {
  // この実行が入れた値のままのときだけ、添付なし（seed の状態）へ戻す。別の処理が変えた値には触らない
  const restored = Number(
    sql(
      `UPDATE activity_results SET attachments = NULL, updated_at = updated_at
       WHERE id = ${ACTIVITY_ID} AND attachments = CAST('${attachmentsJson(f.fileIds)}' AS JSON);
       SELECT ROW_COUNT();`,
    ),
  )
  deleteAttachmentRows(f.folderId, f.fileIds)
  expect(restored, `後始末: 活動記録 ${ACTIVITY_ID} の添付を、この実行が入れた値から戻した`).toBe(1)
}

// ---------------------------------------------------------------------------
// 通知種別の設定行（A47R-08 の画面の保存が作る・触る行の控えと復元。MySQL 直）
// ---------------------------------------------------------------------------
const NOTIFICATION_PREF_COLUMNS =
  'id, is_enabled, channel_override, in_app_enabled, push_enabled, updated_at'

/** e2e-user の通知種別の設定行（id → 行の値）。 */
function notificationPreferenceRows(): Map<number, string[]> {
  const out = sql(
    `SELECT ${NOTIFICATION_PREF_COLUMNS} FROM notification_type_preferences WHERE user_id = ${MEMBER_USER_ID} ORDER BY id;`,
  )
  const rows = new Map<number, string[]>()
  for (const line of out === '' ? [] : out.split('\n')) {
    const cols = line.split('\t')
    rows.set(Number(cols[0]), cols)
  }
  return rows
}

function sqlValue(v: string | undefined): string {
  return v === undefined || v === 'NULL' ? 'NULL' : `'${v.replace(/'/g, "''")}'`
}

/** 実行後に増えた行を消し、値の変わった行を実行前の値へ戻す（更新日時も戻す）。 */
function restoreNotificationPreferenceRows(before: Map<number, string[]>): void {
  const after = notificationPreferenceRows()
  const added = [...after.keys()].filter((id) => !before.has(id))
  if (added.length > 0)
    sql(
      `DELETE FROM notification_type_preferences WHERE user_id = ${MEMBER_USER_ID} AND id IN (${added.join(',')});`,
    )
  for (const [id, cols] of before) {
    const now = after.get(id)
    if (now && now.join('\t') === cols.join('\t')) continue
    expect(now, `後始末: 通知種別の設定行 ${id} が残っている`).toBeDefined()
    sql(
      `UPDATE notification_type_preferences SET is_enabled = ${sqlValue(cols[1])}, channel_override = ${sqlValue(cols[2])},
         in_app_enabled = ${sqlValue(cols[3])}, push_enabled = ${sqlValue(cols[4])}, updated_at = ${sqlValue(cols[5])}
       WHERE id = ${id} AND user_id = ${MEMBER_USER_ID};`,
    )
  }
  const restored = notificationPreferenceRows()
  expect(
    [...restored.entries()].map(([id, c]) => `${id}:${c.join(',')}`),
    '後始末: 通知種別の設定行が実行前と同じ',
  ).toEqual([...before.entries()].map(([id, c]) => `${id}:${c.join(',')}`))
}

// ---------------------------------------------------------------------------
// 開始・終了
// ---------------------------------------------------------------------------
let originalClosure: boolean | undefined

test.beforeAll(async ({ browser }) => {
  originalClosure = await readClosureFlag(browser)
  await setClosureOpen(browser, false)
})

test.afterAll(async ({ browser }) => {
  // setClosureOpen は BE の閉鎖キーを先に戻してから FE の追従を待つ（FE が止まっていても BE は戻る）。後続の spec のため追従まで待つ
  if (originalClosure !== undefined) await setClosureOpen(browser, originalClosure)
})

// ===========================================================================
// 閉鎖中（主）。互いに独立（1 件の失敗で後続を止めない）
// ===========================================================================

test('A47R-01 閉鎖中・チーム管理者: 機能設定に範囲外のモジュール・有料の札・料金の語が無く、使い方の制限の説明は閉鎖用', async ({
  browser,
}) => {
  for (const scope of [
    {
      label: 'チーム',
      base: `/teams/${TEAM}`,
      api: `/api/v1/teams/${TEAM}`,
      guide: 'チームの使い方・上限',
    },
    {
      label: '組織',
      base: `/organizations/${ORG}`,
      api: `/api/v1/organizations/${ORG}`,
      guide: '組織の使い方・上限',
    },
  ]) {
    await withPage(browser, ADMIN, async ({ page, apiCalls }) => {
      const catalog = page.waitForResponse(
        (r) => new URL(r.url()).pathname === `${scope.api}/modules/catalog`,
      )
      await open(page, `${scope.base}/modules`)
      const res = await catalog
      expect(res.status(), `${scope.label}: カタログ取得`).toBe(200)
      expect(res.headers()[VIEW_HEADER.toLowerCase()], `${scope.label}: 表示版`).toBe('CLOSED')
      const main = page.locator('main')
      await expect(
        main.getByText(IN_MODULE_NAME, { exact: true }).first(),
        `${scope.label}: 範囲内のモジュールは出る`,
      ).toBeVisible()
      await page.waitForLoadState('networkidle')
      for (const name of OUT_MODULE_NAMES) {
        await expect(
          main.getByText(name, { exact: true }),
          `${scope.label}: 範囲外のモジュール「${name}」は出ない`,
        ).toHaveCount(0)
      }
      await expect(
        main.getByText('有料プラン', { exact: true }),
        `${scope.label}: 有料の札は出ない`,
      ).toHaveCount(0)
      expect
        .soft(
          wordsIn(await main.innerText(), OUT_WORDS),
          `${scope.label}: 機能設定の本文に範囲外の語が無い`,
        )
        .toEqual([])

      // 機能の表示設定の項目名とサイドバーの「使い方」は閉鎖用（料金の語なし。T12）
      // 機能の表示設定に「使い方」の行があるのはチームだけ
      if (scope.label === 'チーム')
        await expect(
          main.getByText(`${scope.guide}をメンバーに表示`).first(),
          `${scope.label}: 表示設定の項目名は閉鎖用`,
        ).toBeVisible()
      const sidebar = await openSidebar(page)
      await expect(
        sidebar.getByRole('link', { name: scope.guide }),
        `${scope.label}: サイドバーの使い方は閉鎖用`,
      ).toBeVisible()
      await expect(
        sidebar.getByRole('link', { name: /使い方・料金・上限/ }),
        `${scope.label}: 料金入りの項目名は出ない`,
      ).toHaveCount(0)
      expect
        .soft(
          wordsIn(await sidebar.innerText(), OUT_WORDS),
          `${scope.label}: 全分類を開いたサイドバーに範囲外の語が無い`,
        )
        .toEqual([])
      await sidebar.getByRole('button', { name: '閉じる' }).click()

      // 使い方（ガイド）の制限の説明は閉鎖用（T12）
      await main.getByRole('button', { name: '使い方', exact: true }).click()
      const dialog = page.getByRole('dialog', { name: '機能設定の使い方' })
      await expect(dialog).toBeVisible()
      await expect(
        dialog.getByText('「利用できません」… 現在は利用できない機能です。'),
        `${scope.label}: 閉鎖用の制限の説明`,
      ).toBeVisible()
      expect
        .soft(
          wordsIn(await dialog.innerText(), OUT_WORDS),
          `${scope.label}: 使い方のダイアログに範囲外の語が無い`,
        )
        .toEqual([])
      expect(
        apiCalls().filter((c) => /\/modules\/\d+$/.test(c)),
        `${scope.label}: 範囲外モジュールの単件取得をしない`,
      ).toEqual([])
    })
  }
})

test('A47R-02 閉鎖中: 範囲外モジュールの切替を API で直接送ると 403（管理者は FEATURE_GATE_001、権限なし・他テナント・未ログインは従来の拒否）', async ({
  browser,
}) => {
  const body = (enabled: boolean) => ({ moduleId: SHIFT_MODULE_ID, enabled })
  // 保存状態（DB の有効化の行。無ければ空文字）を拒否ごとに比べる（AC-2 の DB 不変。閉鎖中のカタログは範囲外を出さないので DB で見る）
  const scopes = [
    {
      path: `/api/v1/teams/${TEAM}`,
      row: () =>
        sql(
          `SELECT id, is_enabled, is_grandfathered, enabled_at, disabled_at, enabled_by, trial_expires_at, trial_used, updated_at
           FROM team_enabled_modules WHERE team_id = ${TEAM_ID} AND module_id = ${SHIFT_MODULE_ID} ORDER BY id;`,
        ),
    },
    {
      path: `/api/v1/organizations/${ORG}`,
      row: () =>
        sql(
          `SELECT id, is_enabled, is_grandfathered, enabled_at, disabled_at, enabled_by, updated_at
           FROM organization_enabled_modules WHERE organization_id = ${ORG_ID} AND module_id = ${SHIFT_MODULE_ID} ORDER BY id;`,
        ),
    },
  ]
  await withApi(browser, ADMIN, async (req) => {
    for (const scope of scopes) {
      const before = scope.row()
      for (const enabled of [true, false]) {
        const res = await req.patch(`${API}${scope.path}/modules/${SHIFT_MODULE_ID}/toggle`, {
          data: body(enabled),
        })
        expect(res.status(), `管理者 ${scope.path} shift を ${enabled ? '有効化' : '無効化'}`).toBe(
          403,
        )
        expect(await errorCode(res), `管理者 ${scope.path} の拒否コード`).toBe('FEATURE_GATE_001')
        expect(
          scope.row(),
          `管理者 ${scope.path} の${enabled ? '有効化' : '無効化'}の拒否の後も保存状態は不変`,
        ).toBe(before)
      }
    }
  })
  await withApi(browser, MEMBER, async (req) => {
    const res = await req.patch(`${API}/api/v1/teams/${TEAM}/modules/${SHIFT_MODULE_ID}/toggle`, {
      data: body(true),
    })
    expect(res.status(), '一般メンバー').toBe(403)
    expect(await errorCode(res), '一般メンバーは閉鎖より先に従来の権限不足').toBe('COMMON_002')
  })
  await withApi(browser, OTHER, async (req) => {
    for (const path of [`/api/v1/teams/${TEAM}`, `/api/v1/organizations/${ORG}`]) {
      const res = await req.patch(`${API}${path}/modules/${SHIFT_MODULE_ID}/toggle`, {
        data: body(true),
      })
      expect(res.status(), `他テナント ${path}`).toBe(403)
      expect(await errorCode(res), `他テナント ${path} は閉鎖より先に従来の拒否`).toBe('COMMON_002')
    }
  })
  const anon = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  try {
    const res = await anon.request.patch(
      `${API}/api/v1/teams/${TEAM}/modules/${SHIFT_MODULE_ID}/toggle`,
      { data: body(true) },
    )
    expect(res.status(), '未ログイン').toBe(401)
  } finally {
    await anon.close()
  }
})

test('A47R-03 閉鎖中・URL 直打ち: 機能設定は権限なし・他テナントに出ず、未ログインはログインへ', async ({
  browser,
}) => {
  const cases: { account: Account | null; path: string }[] = [
    { account: MEMBER, path: `/teams/${TEAM}/modules` },
    { account: OTHER, path: `/teams/${TEAM}/modules` },
    { account: ORG_MEMBER, path: `/organizations/${MEMBER_ORG}/modules` },
    { account: OTHER, path: `/organizations/${ORG}/modules` },
    { account: null, path: `/teams/${TEAM}/modules` },
    { account: null, path: `/organizations/${ORG}/modules` },
  ]
  for (const c of cases) {
    await withPage(browser, c.account, async ({ page, apiCalls }) => {
      await open(page, c.path)
      await page.waitForLoadState('networkidle')
      const who = c.account?.label ?? '未ログイン'
      if (!c.account) {
        await expect(page, `${who} ${c.path} はログインへ`).toHaveURL(/\/login/)
      }
      await expect(
        page.getByText('有効な機能:', { exact: false }),
        `${who} ${c.path}: 機能設定のパネルが出ない`,
      ).toHaveCount(0)
      await expect(
        page.locator('main').getByRole('switch'),
        `${who} ${c.path}: 切替スイッチが出ない`,
      ).toHaveCount(0)
      expect(
        apiCalls().filter((x) => x.endsWith('/modules/catalog')),
        `${who} ${c.path}: カタログを取りに行かない`,
      ).toEqual([])
      // 観察（判定には使わない）: 非管理者の直打ちが画面のどこへ落ち着くか。15 秒まで URL の移動を待って記録する。
      // 組織は URL が動かないので、待ち切り（TimeoutError）だけを「移動なし」として受け、ほかの例外は上げる。
      if (c.account) {
        await page
          .waitForURL((u) => u.pathname !== c.path, { timeout: 15_000 })
          .then(
            () => 'moved',
            (e: unknown) => {
              if (e instanceof Error && e.name === 'TimeoutError') return 'stayed'
              throw e
            },
          )
      }
      const mainText = (
        await page
          .locator('main')
          .innerText()
          .catch(() => '')
      )
        .replace(/\s+/g, ' ')
        .slice(0, 160)
      console.log(`A47R-03 ${who} ${c.path} -> ${new URL(page.url()).pathname} main="${mainText}"`)
    })
  }
})

test('A47R-04 閉鎖中: ご利用ガイドに有料の札・料金の Q&A・プランへの導線・範囲外の語が無い（管理者・一般メンバー）', async ({
  browser,
}) => {
  const cases: { account: Account; path: string }[] = [
    { account: ADMIN, path: `/teams/${TEAM}/guide` },
    { account: MEMBER, path: `/teams/${TEAM}/guide` },
    { account: ADMIN, path: `/organizations/${ORG}/guide` },
    { account: ORG_MEMBER, path: `/organizations/${MEMBER_ORG}/guide` },
  ]
  for (const c of cases) {
    await withPage(browser, c.account, async ({ page }) => {
      await open(page, c.path)
      const guide = page.locator('main').getByTestId('scope-guide')
      await expect(
        guide.getByRole('link', { name: '使用量を確認' }),
        `${c.account.label} ${c.path}: ガイドの描画`,
      ).toBeVisible()
      await page.waitForLoadState('networkidle')
      await expect(guide.getByText('有料プランが必要', { exact: true }), '有料の札').toHaveCount(0)
      await expect(guide.getByText('有料になるのはどんなときですか？'), '料金の Q&A').toHaveCount(0)
      await expect(
        guide.locator('a[href^="/billing"], a[href^="/pricing"]'),
        'プラン・料金への導線',
      ).toHaveCount(0)
      for (const name of OUT_MODULE_NAMES) {
        await expect(
          guide.getByText(name, { exact: true }),
          `範囲外の機能カード「${name}」`,
        ).toHaveCount(0)
      }
      expect
        .soft(
          wordsIn(await guide.innerText(), OUT_WORDS),
          `${c.account.label} ${c.path}: ガイド本文に範囲外の語が無い`,
        )
        .toEqual([])
    })
  }
})

test('A47R-05 閉鎖中: 管理コンソールの見出し・承認待ちカードは閉鎖用で、予約・予算・支払のカードが無い。権限なし・他テナントには出ない', async ({
  browser,
}) => {
  for (const scope of [
    {
      label: 'チーム',
      path: `/teams/${TEAM}/admin`,
      subtitle: 'チームの承認待ち・メンバー・設定をまとめて管理します',
    },
    {
      label: '組織',
      path: `/organizations/${ORG}/admin`,
      subtitle: '組織の承認待ち・メンバー・設定をまとめて管理します',
    },
  ]) {
    await withPage(browser, ADMIN, async ({ page }) => {
      await open(page, scope.path)
      const main = page.locator('main')
      await expect(
        main.getByText(scope.subtitle, { exact: true }),
        `${scope.label}: 見出しの説明は閉鎖用`,
      ).toBeVisible()
      await expect(
        main.getByText('管理者が対応すべき承認待ちを横断で確認します', { exact: true }),
        `${scope.label}: 承認待ちの説明は閉鎖用`,
      ).toBeVisible()
      await page.waitForLoadState('networkidle')
      for (const title of ['予約確認', '予算管理']) {
        await expect(
          main.getByText(title, { exact: true }),
          `${scope.label}: 「${title}」カードは出ない`,
        ).toHaveCount(0)
      }
      expect
        .soft(
          wordsIn(await main.innerText(), OUT_WORDS),
          `${scope.label}: 管理コンソールの本文に範囲外の語が無い`,
        )
        .toEqual([])
    })
  }
  const negatives: { account: Account | null; path: string }[] = [
    { account: MEMBER, path: `/teams/${TEAM}/admin` },
    { account: OTHER, path: `/teams/${TEAM}/admin` },
    { account: ORG_MEMBER, path: `/organizations/${MEMBER_ORG}/admin` },
    { account: OTHER, path: `/organizations/${ORG}/admin` },
    { account: null, path: `/teams/${TEAM}/admin` },
  ]
  for (const c of negatives) {
    await withPage(browser, c.account, async ({ page }) => {
      await open(page, c.path)
      await page.waitForLoadState('networkidle')
      const who = c.account?.label ?? '未ログイン'
      if (!c.account) await expect(page, `${who} はログインへ`).toHaveURL(/\/login/)
      await expect(
        page.getByText('メンバー管理', { exact: true }),
        `${who} ${c.path}: 管理カードが出ない`,
      ).toHaveCount(0)
      await expect(
        page.getByText(/承認待ち・メンバー・設定をまとめて管理/),
        `${who} ${c.path}: 管理コンソールの見出しが出ない`,
      ).toHaveCount(0)
      console.log(`A47R-05 ${who} ${c.path} -> ${new URL(page.url()).pathname}`)
    })
  }
})

test('A47R-06 閉鎖中・管理者: 権限の初期設定ダイアログは 2 件（ファイル管理なし）で、注記は閉鎖用', async ({
  browser,
}) => {
  for (const scope of [
    { label: 'チーム', path: `/teams/${TEAM}`, scopeType: 'TEAM', scopeId: TEAM_ID },
    { label: '組織', path: `/organizations/${ORG}`, scopeType: 'ORGANIZATION', scopeId: ORG_ID },
  ]) {
    // 前提: 既定権限が未設定（すべて継承）なのでダイアログが出る
    await withApi(browser, ADMIN, async (req) => {
      const res = await req.get(
        `${API}/api/v1/admin/member-permissions?scopeType=${scope.scopeType}&scopeId=${scope.scopeId}`,
      )
      expect(res.status()).toBe(200)
      const perms = (
        (await res.json()) as { data: { permissions: { name: string; inherited: boolean }[] } }
      ).data.permissions
      expect(perms.map((p) => p.name).sort(), `${scope.label}: 閉鎖中の既定権限は 2 件`).toEqual([
        'MANAGE_POSTS',
        'MANAGE_SCHEDULES',
      ])
      expect(
        perms.every((p) => p.inherited),
        `${scope.label}: 前提（すべて継承）`,
      ).toBe(true)
    })
    await withPage(
      browser,
      ADMIN,
      async ({ page }) => {
        await open(page, scope.path)
        const dialog = page.getByTestId('member-permission-setup')
        await expect(dialog, `${scope.label}: 初期設定ダイアログが出る`).toBeVisible()
        await expect(dialog.getByRole('switch'), `${scope.label}: 切替は 2 件`).toHaveCount(2)
        await expect(dialog.getByText('スケジュール管理', { exact: true })).toBeVisible()
        await expect(dialog.getByText('投稿管理', { exact: true })).toBeVisible()
        await expect(
          dialog.getByText('ファイル管理', { exact: true }),
          'ファイル管理は出ない',
        ).toHaveCount(0)
        await expect(
          page.getByTestId('member-permission-setup-note'),
          '注記は閉鎖用',
        ).toContainText('権限は後から変更できます。機能の詳しい説明は')
        expect
          .soft(
            wordsIn(await dialog.innerText(), OUT_WORDS),
            `${scope.label}: ダイアログに範囲外の語が無い`,
          )
          .toEqual([])
        await page.getByTestId('member-permission-setup-later').click()
        await expect(dialog).toBeHidden()
      },
      { keepSetupDialog: true },
    )
  }
  // 権限なし・他テナントには出ない
  for (const c of [
    { account: MEMBER, path: `/teams/${TEAM}` },
    { account: OTHER, path: `/organizations/${ORG}` },
  ]) {
    await withPage(
      browser,
      c.account,
      async ({ page }) => {
        await open(page, c.path)
        await page.waitForLoadState('networkidle')
        await expect(
          page.getByTestId('member-permission-setup'),
          `${c.account.label} ${c.path}: ダイアログは出ない`,
        ).toHaveCount(0)
      },
      { keepSetupDialog: true },
    )
  }
})

test('A47R-07 閉鎖中・管理者: チーム基本情報はタイムゾーン・地図を出し予約の補足を出さない。公開範囲変更の確認にファイル共有・サイネージの注意書きが無い', async ({
  browser,
}) => {
  await withApi(browser, ADMIN, async (req) => {
    const res = await req.get(
      `${API}/api/v1/teams/${TEAM}/visibility-change-preview?visibility=MEMBERS_AND_ABOVE`,
    )
    expect(res.status()).toBe(200)
    const preview = (
      (await res.json()) as { data: { currentVisibility: string; requiresConfirmation: boolean } }
    ).data
    expect(
      preview,
      '前提: 公開中で、メンバー限定への変更は確認が要る（確認でやめれば保存されない）',
    ).toMatchObject({ currentVisibility: 'PUBLIC', requiresConfirmation: true })
  })
  await withPage(browser, ADMIN, async ({ page, apiCalls }) => {
    await open(page, `/teams/${TEAM}/info`)
    const main = page.locator('main')
    await expect(main.getByTestId('team-timezone-input'), 'タイムゾーンは出る').toBeVisible()
    await expect(main.getByTestId('team-map-embed-url-section'), '地図は出る').toBeVisible()
    await expect(
      main.getByTestId('team-timezone-help-reservation'),
      '予約の補足は出ない',
    ).toHaveCount(0)
    expect
      .soft(wordsIn(await main.innerText(), ['予約', '店舗']), '基本情報に「予約」「店舗」が無い')
      .toEqual([])

    await main.getByTestId('team-visibility-select').click()
    await page.getByRole('option', { name: 'メンバー限定' }).click()
    await main.getByTestId('team-visibility-save').click()
    const confirm = page.getByTestId('team-visibility-confirm-dialog')
    await expect(confirm, '確認ダイアログ').toBeVisible()
    await expect(
      confirm.getByTestId('team-visibility-confirm-tokens-notice'),
      'ファイル共有・サイネージの注意書きは出ない',
    ).toHaveCount(0)
    expect
      .soft(
        wordsIn(await confirm.innerText(), ['ファイル', 'サイネージ']),
        '確認ダイアログに範囲外の語が無い',
      )
      .toEqual([])
    await confirm.getByTestId('team-visibility-confirm-cancel').click()
    await expect(confirm).toBeHidden()
    expect(
      apiCalls().filter((c) => c === `PATCH /api/v1/teams/${TEAM}`),
      'やめたので保存しない',
    ).toEqual([])
  })
  await withApi(browser, ADMIN, async (req) => {
    const res = await req.get(`${API}/api/v1/teams/${TEAM}`)
    const v = ((await res.json()) as { data: { visibility: string | { visibility: string } } }).data
      .visibility
    expect(typeof v === 'string' ? v : v.visibility, '公開範囲は変わらない').toBe('PUBLIC')
  })
})

test('A47R-08 閉鎖中・一般メンバー: 通知設定に範囲外の種別が無く、画面の保存は閉鎖の表示版で通る。範囲外を含む PUT は 403', async ({
  browser,
}) => {
  // 画面の保存は、未設定の種別にも通知種別の設定行を作る。実行前の行を控え、終了時（失敗時も）に作った行を消し、値を戻す
  const before = notificationPreferenceRows()
  try {
    await withPage(browser, MEMBER, async ({ page }) => {
      const list = page.waitForResponse(
        (r) =>
          new URL(r.url()).pathname === '/api/v1/notification-type-preferences' &&
          r.request().method() === 'GET',
      )
      await open(page, '/settings/notifications')
      expect((await list).headers()[VIEW_HEADER.toLowerCase()], '一覧の表示版').toBe('CLOSED')
      const main = page.locator('main')
      await expect(
        main.getByText('スケジュール作成通知', { exact: true }),
        '範囲内の種別は出る',
      ).toBeVisible()
      await page.waitForLoadState('networkidle')
      for (const label of [
        '予約確定通知',
        '予約時間リマインド',
        '送信 Webhook の停止',
        'ベータ特典付与通知',
      ]) {
        await expect(
          main.getByText(label, { exact: true }),
          `範囲外の種別「${label}」は出ない`,
        ).toHaveCount(0)
      }
      expect
        .soft(wordsIn(await main.innerText(), OUT_WORDS), '通知設定の本文に範囲外の語が無い')
        .toEqual([])
      const saved = page.waitForResponse(
        (r) =>
          new URL(r.url()).pathname === '/api/v1/notification-type-preferences' &&
          r.request().method() === 'PUT',
      )
      await main.getByRole('button', { name: '設定を保存' }).click()
      const res = await saved
      expect(res.status(), '画面の保存').toBe(200)
      expect(res.request().headers()[VIEW_HEADER.toLowerCase()], '保存に閉鎖の表示版を添える').toBe(
        'CLOSED',
      )
      const sent = (
        res.request().postDataJSON() as { preferences: { notificationType: string }[] }
      ).preferences.map((p) => p.notificationType)
      expect(
        sent.filter((t) => /^(RESERVATION_|WEBHOOK_|BETA_PERK_|RECRUITMENT_)/.test(t)),
        '範囲外の種別を送らない',
      ).toEqual([])
    })
    await withApi(browser, MEMBER, async (req) => {
      const res = await req.put(`${API}/api/v1/notification-type-preferences`, {
        data: {
          preferences: [
            { notificationType: 'RESERVATION_CONFIRMED', channelOverride: false, isEnabled: false },
          ],
        },
        headers: { [VIEW_HEADER]: 'CLOSED' },
      })
      expect(res.status(), '範囲外の種別を含む PUT').toBe(403)
      expect(await errorCode(res)).toBe('FEATURE_GATE_001')
    })
  } finally {
    restoreNotificationPreferenceRows(before)
  }
})

test('A47R-09a 閉鎖中・チーム管理者: 権限グループの作成ダイアログで範囲外の権限は選べず、範囲外の語を描画しない', async ({
  browser,
}) => {
  await withPage(browser, ADMIN, async ({ page }) => {
    await open(page, `/teams/${TEAM}/permission-groups`)
    await page.getByTestId('permission-group-create').click()
    const dialog = page.getByRole('dialog')
    await expect(
      dialog.getByTestId(`permission-option-${PERM_SCHEDULES}`),
      '範囲内の権限は選べる',
    ).toBeVisible()
    for (const id of [PERM_SHIFTS, PERM_FILES]) {
      await expect(
        dialog.getByTestId(`permission-option-${id}`),
        `範囲外の権限 ${id} は選べない`,
      ).toHaveCount(0)
    }
    expect
      .soft(wordsIn(await dialog.innerText(), OUT_WORDS), '作成ダイアログに範囲外の語が無い')
      .toEqual([])
    await dialog.getByTestId('pf-cancel').click()
  })
})

test('A47R-13 閉鎖中: 組織の翻訳管理は閉鎖表示で翻訳 API を呼ばず、サイドバーに入口が無い（ロール横断・URL 直打ち）', async ({
  browser,
}) => {
  const cases: { account: Account | null; path: string }[] = [
    { account: ADMIN, path: `/organizations/${ORG}/translations` },
    { account: ORG_MEMBER, path: `/organizations/${MEMBER_ORG}/translations` },
    { account: OTHER, path: `/organizations/${ORG}/translations` },
    { account: null, path: `/organizations/${ORG}/translations` },
  ]
  for (const c of cases) {
    await withPage(browser, c.account, async ({ page, apiCalls }) => {
      const res = await page.goto(c.path, { waitUntil: 'domcontentloaded' })
      await waitForHydration(page)
      const who = c.account?.label ?? '未ログイン'
      await expect(page.getByText(CLOSED_TITLE), `${who}: 閉鎖表示`).toBeVisible()
      expect(res?.status(), `${who}: HTTP 404`).toBe(404)
      await page.waitForLoadState('networkidle')
      expect(
        apiCalls().filter((x) => /translations/.test(x)),
        `${who}: 翻訳 API を呼ばない`,
      ).toEqual([])
    })
  }
  await withPage(browser, ADMIN, async ({ page }) => {
    await open(page, `/organizations/${ORG}`)
    await page.waitForLoadState('networkidle')
    const sidebar = await openSidebar(page)
    await expect(
      sidebar.getByRole('link', { name: '組織の使い方・上限' }),
      'サイドバーが描画されている（偽の緑の防止）',
    ).toBeVisible()
    await expect(
      page.locator(`a[href$="/organizations/${ORG}/translations"]`),
      '入口（サイドバーの翻訳）が無い',
    ).toHaveCount(0)
  })
})

test('A47R-14 閉鎖中: 印鑑設定は範囲内で開き、押印履歴（WORKFLOW の文言）を描画しない', async ({
  browser,
}) => {
  await withPage(browser, MEMBER, async ({ page, apiCalls }) => {
    await open(page, '/settings/seals')
    await expect(page.getByTestId('seal-tab-preview'), '印鑑設定は範囲内で開く').toBeVisible({
      timeout: 60_000,
    })
    await page.waitForLoadState('networkidle')
    await expect(page.getByTestId('seal-tab-history'), '押印履歴のタブは出ない').toHaveCount(0)
    expect
      .soft(
        wordsIn(await page.locator('main').innerText(), ['ワークフロー']),
        'WORKFLOW の文言を描画しない',
      )
      .toEqual([])
    expect(
      apiCalls().filter((c) => /seal-stamps|stamp-logs|\/seals\/history/.test(c)),
      '押印履歴 API を呼ばない',
    ).toEqual([])
  })
})

test('A47R-15 閉鎖中: サポート閲覧の許可の使い方に範囲外の語（決済）を描画しない（T9 台帳の要確認）', async ({
  browser,
}) => {
  await withPage(browser, MEMBER, async ({ page }) => {
    await open(page, '/settings/support-access')
    const main = page.locator('main')
    await main
      .getByRole('button', { name: /使い方|ヘルプ/ })
      .first()
      .click()
    const dialog = page.getByRole('dialog', { name: 'サポート閲覧の許可の使い方' })
    await expect(dialog).toBeVisible()
    await expect(dialog.getByText('運営にできること・できないこと')).toBeVisible()
    const text = await dialog.innerText()
    console.log(
      `A47R-15 limits 本文: ${text.split('\n').find((l) => l.includes('許可から24時間だけ')) ?? ''}`,
    )
    expect.soft(wordsIn(text, OUT_WORDS), '使い方の本文に範囲外の語が無い').toEqual([])
  })
})

test('A47R-16 閉鎖中: フォームの雛形（検証文言 formTemplateSchema を使う唯一の画面）は閉鎖表示で、エディタを描画しない', async ({
  browser,
}) => {
  for (const path of [`/teams/${TEAM}/forms/templates`, `/organizations/${ORG}/forms/templates`]) {
    await withPage(browser, ADMIN, async ({ page }) => {
      const res = await page.goto(path, { waitUntil: 'domcontentloaded' })
      await waitForHydration(page)
      await expect(page.getByText(CLOSED_TITLE), `${path}: 閉鎖表示`).toBeVisible()
      expect(res?.status(), `${path}: HTTP 404`).toBe(404)
      await expect(
        page.getByTestId(/form-template-editor/),
        `${path}: エディタを描画しない`,
      ).toHaveCount(0)
    })
  }
})

test('A47R-17 閉鎖中: 活動記録の添付は活動記録の口で一覧を出し、汎用のファイル API を呼ばない（他テナントは見られない）', async ({
  browser,
}) => {
  const fixture = createAttachmentFixture()
  try {
    for (const account of [ADMIN, MEMBER]) {
      await withPage(browser, account, async ({ page, apiCalls }) => {
        const list = page.waitForResponse(
          (r) => new URL(r.url()).pathname === `/api/v1/activities/${ACTIVITY_ID}/attachments`,
        )
        await open(page, `/activities/${ACTIVITY_ID}`)
        expect((await list).status(), `${account.label}: 添付の一覧`).toBe(200)
        const buttons = page.getByTestId('activity-attachment')
        await expect(buttons, `${account.label}: 添付 2 件`).toHaveCount(2)
        for (const name of fixture.names)
          await expect(
            page.getByRole('button', { name }),
            `${account.label}: 添付名「${name}」`,
          ).toBeVisible()
        await page.waitForLoadState('networkidle')
        expect(
          apiCalls().filter((c) => /^\w+ \/api\/v1\/files(\/|$)/.test(c)),
          `${account.label}: 汎用のファイル API を呼ばない`,
        ).toEqual([])
      })
    }
    await withPage(browser, OTHER, async ({ page, apiCalls }) => {
      await open(page, `/activities/${ACTIVITY_ID}`)
      await page.waitForLoadState('networkidle')
      for (const name of fixture.names)
        await expect(page.getByText(name), `他テナント: 添付名「${name}」が出ない`).toHaveCount(0)
      console.log(
        `A47R-17 他テナント /activities/${ACTIVITY_ID} -> ${new URL(page.url()).pathname} calls=${apiCalls()
          .filter((c) => c.includes('/activities/'))
          .join(',')}`,
      )
    })
    await withApi(browser, OTHER, async (req) => {
      const res = await req.get(`${API}/api/v1/activities/${ACTIVITY_ID}/attachments`)
      // 活動記録の閲覧認可（requireReadableAttachments）で拒否されること。ダウンロード URL は、権限のある利用者でも
      // この環境ではストレージの前提不足で 404 FILE_SHARING_002 になるので、404 を合格にせず 403 COMMON_002 だけを認める
      expect(res.status(), '他テナント: 添付の一覧の直送は拒否').toBe(403)
      expect(await errorCode(res)).toBe('COMMON_002')
      const dl = await req.get(
        `${API}/api/v1/activities/${ACTIVITY_ID}/attachments/${fixture.fileIds[0]}/download-url`,
      )
      expect(dl.status(), '他テナント: ダウンロード URL の直送は活動記録の認可で拒否').toBe(403)
      expect(await errorCode(dl)).toBe('COMMON_002')
    })
  } finally {
    removeAttachmentFixture(fixture)
  }
})

// ===========================================================================
// 権限グループ（閉鎖と開放をまたぐ。前段の状態を後段が使うので serial）
// ===========================================================================

test.describe('権限グループの閉鎖をまたぐ操作（AC-8・AC-15・AC-18）', () => {
  test.describe.configure({ mode: 'serial' })

  test.afterAll(async ({ browser }) => {
    // 後始末: 作った権限グループの割当を外して削除する（念のため開放中に行う。閉鎖キーはファイル末尾の afterAll が戻す）。
    // 判定は BE が閉鎖キーから行うので、FE の追従は待たない（FE が止まっていても後始末を最後まで行う）
    await putClosureFlag(browser, true)
    await withApi(browser, ADMIN, async (req) => {
      const ids = await memberGroupIds(req, MEMBER_USER_ID)
      for (const g of await ownGroups(req)) createdGroupIds.add(g.id)
      const remain = ids.filter((id) => !createdGroupIds.has(id))
      if (remain.length !== ids.length) {
        const view = (await teamGroups(req)).view
        const res = await req.put(
          `${API}/api/v1/teams/${TEAM}/members/${MEMBER_USER_ID}/permission-groups`,
          {
            data: { groupIds: remain },
            headers: view ? { [VIEW_HEADER]: view } : {},
          },
        )
        expect(res.status(), '後始末: 割当を外す').toBeLessThan(300)
      }
      for (const id of createdGroupIds) {
        const res = await req.delete(`${API}/api/v1/teams/${TEAM}/permission-groups/${id}`)
        expect([204, 200, 404], `後始末: 権限グループ ${id} を削除`).toContain(res.status())
      }
      expect(await ownGroups(req), '後始末: この実行の権限グループが残らない').toEqual([])
    })
  })

  test('A47R-09 閉鎖中・チーム管理者: 権限グループの新規作成で範囲外の権限は選べず、範囲内だけで作れる。範囲外を含む作成の直送は 403', async ({
    browser,
  }) => {
    const name = `${RUN}-in`
    await withPage(browser, ADMIN, async ({ page }) => {
      await open(page, `/teams/${TEAM}/permission-groups`)
      await page.getByTestId('permission-group-create').click()
      const dialog = page.getByRole('dialog')
      await expect(
        dialog.getByTestId(`permission-option-${PERM_SCHEDULES}`),
        '範囲内の権限は選べる',
      ).toBeVisible()
      for (const id of [PERM_SHIFTS, PERM_FILES]) {
        await expect(
          dialog.getByTestId(`permission-option-${id}`),
          `範囲外の権限 ${id} は選べない`,
        ).toHaveCount(0)
      }
      await dialog.getByTestId('pf-name').fill(name)
      await dialog.getByTestId(`pf-perm-${PERM_SCHEDULES}`).click()
      const created = page.waitForResponse(
        (r) =>
          r.request().method() === 'POST' &&
          new URL(r.url()).pathname === `/api/v1/teams/${TEAM}/permission-groups`,
      )
      await dialog.getByTestId('pf-submit').click()
      const res = await created
      expect(res.status(), '範囲内だけの作成').toBe(201)
      expect(res.request().headers()[VIEW_HEADER.toLowerCase()], '作成に表示版を添える').toBe(
        'CLOSED',
      )
      await expect(dialog.getByTestId('pf-saved'), '作成の完了表示').toBeVisible()
    })
    await withApi(browser, ADMIN, async (req) => {
      const groups = await ownGroups(req)
      const g = groups.find((x) => x.name === name)
      expect(g, '作ったグループが一覧にある').toBeDefined()
      createdGroupIds.add(g!.id)
      expect(g!.permissions).toEqual(['MANAGE_SCHEDULES'])
      const before = groups.length
      const res = await createTeamGroup(req, `${RUN}-out`, [PERM_SCHEDULES, PERM_SHIFTS], 'CLOSED')
      expect(res.status(), '範囲外を含む作成の直送').toBe(403)
      expect(await errorCode(res)).toBe('FEATURE_GATE_001')
      expect((await ownGroups(req)).length, '作られない').toBe(before)
    })
    // 権限なし・他テナント: 画面に作成の入口が無く、直送も拒否される
    for (const account of [MEMBER, OTHER]) {
      await withPage(browser, account, async ({ page }) => {
        await open(page, `/teams/${TEAM}/permission-groups`)
        await page.waitForLoadState('networkidle')
        await expect(
          page.getByTestId('permission-group-create'),
          `${account.label}: 作成ボタンが出ない`,
        ).toHaveCount(0)
        await expect(
          page.getByText(name, { exact: true }),
          `${account.label}: グループ名が出ない`,
        ).toHaveCount(0)
        console.log(
          `A47R-09 ${account.label} /teams/${TEAM}/permission-groups -> ${new URL(page.url()).pathname}`,
        )
      })
      await withApi(browser, account, async (req) => {
        const res = await createTeamGroup(req, `${RUN}-neg`, [PERM_SCHEDULES], 'CLOSED')
        expect([403, 404], `${account.label}: 作成の直送は拒否`).toContain(res.status())
      })
    }
  })

  test('A47R-10 開放中（前提）: 範囲外を含むグループを用意し一般メンバーに割り当てる。作成ダイアログには範囲外の権限が出る（対照）', async ({
    browser,
  }) => {
    await setClosureOpen(browser, true)
    await withPage(browser, ADMIN, async ({ page }) => {
      await open(page, `/teams/${TEAM}/permission-groups`)
      await page.getByTestId('permission-group-create').click()
      const dialog = page.getByRole('dialog')
      await expect(
        dialog.getByTestId(`permission-option-${PERM_SHIFTS}`),
        '開放中は範囲外の権限が選べる',
      ).toBeVisible()
      await expect(dialog.getByTestId(`permission-option-${PERM_FILES}`)).toBeVisible()
      await dialog.getByTestId('pf-cancel').click()
    })
    await withApi(browser, ADMIN, async (req) => {
      // 割当の PUT はスコープ内の全置換。既存の割当があると消してしまうので、空でなければ何も変えずに止める
      expect(
        await memberGroupIds(req, MEMBER_USER_ID),
        `前提: 利用者 ${MEMBER_USER_ID} に ${TEAM} の権限グループの割当が無い（あると全置換で消えるため、ここで止める）`,
      ).toEqual([])
      for (const [suffix, ids] of [
        ['mixed', [PERM_SCHEDULES, PERM_SHIFTS]],
        ['mixed2', [PERM_POSTS, PERM_FILES]],
      ] as const) {
        const res = await createTeamGroup(req, `${RUN}-${suffix}`, [...ids], 'OPEN')
        expect(res.status(), `前提: ${suffix} の作成（開放中）`).toBe(201)
        createdGroupIds.add(((await res.json()) as { data: { id: number } }).data.id)
      }
      const mixed = (await ownGroups(req)).find((g) => g.name === `${RUN}-mixed`)!
      const view = (await teamGroups(req)).view
      const res = await req.put(
        `${API}/api/v1/teams/${TEAM}/members/${MEMBER_USER_ID}/permission-groups`,
        {
          data: { groupIds: [mixed.id] },
          headers: view ? { [VIEW_HEADER]: view } : {},
        },
      )
      expect(res.status(), '前提: 一般メンバーに mixed を割り当てる').toBeLessThan(300)
      expect(await memberGroupIds(req, MEMBER_USER_ID)).toEqual([mixed.id])
    })
    await setClosureOpen(browser, false)
  })

  test('A47R-11 閉鎖中・チーム管理者: 範囲外を含むグループは制限の印付きで、名前を変えても範囲外の権限は残る。複製は 403、範囲内だけの複製は全部写す', async ({
    browser,
  }) => {
    const groups = await withApi(browser, ADMIN, ownGroups)
    const mixed = groups.find((g) => g.name === `${RUN}-mixed`)!
    const inOnly = groups.find((g) => g.name === `${RUN}-in`)!
    expect(mixed.restrictedByExtendedScope, '閉鎖中の応答は制限の印').toBe(true)
    expect(mixed.permissions, '閉鎖中の応答に範囲外の名前は出ない').toEqual(['MANAGE_SCHEDULES'])

    const renamed = `${RUN}-mixed-renamed`
    await withPage(browser, ADMIN, async ({ page }) => {
      await open(page, `/teams/${TEAM}/permission-groups`)
      await expect(page.getByTestId(`group-restricted-${mixed.id}`), '制限の印').toBeVisible()
      await page.getByTestId(`group-edit-${mixed.id}`).click()
      const dialog = page.getByRole('dialog')
      await expect(
        dialog.getByTestId('pf-extended-scope-restricted'),
        '範囲外を含む旨の表示',
      ).toBeVisible()
      await expect(
        dialog.getByTestId(`permission-option-${PERM_SHIFTS}`),
        '範囲外の権限は出ない',
      ).toHaveCount(0)
      await dialog.getByTestId('pf-name').fill(renamed)
      const saved = page.waitForResponse(
        (r) =>
          r.request().method() === 'PATCH' &&
          new URL(r.url()).pathname === `/api/v1/teams/${TEAM}/permission-groups/${mixed.id}`,
      )
      await dialog.getByTestId('pf-submit').click()
      const res = await saved
      expect(res.status(), '名前の変更').toBe(200)
      expect(res.request().headers()[VIEW_HEADER.toLowerCase()], '更新に閉鎖の表示版を添える').toBe(
        'CLOSED',
      )
    })

    await withApi(browser, ADMIN, async (req) => {
      const dupMixed = await req.post(
        `${API}/api/v1/admin/permission-groups/${mixed.id}/duplicate`,
        { headers: { [VIEW_HEADER]: 'CLOSED' } },
      )
      expect(dupMixed.status(), '範囲外を含むグループの複製').toBe(403)
      expect(await errorCode(dupMixed)).toBe('FEATURE_GATE_001')
      const before = (await ownGroups(req)).length
      const dupIn = await req.post(`${API}/api/v1/admin/permission-groups/${inOnly.id}/duplicate`, {
        headers: { [VIEW_HEADER]: 'CLOSED' },
      })
      expect(dupIn.status(), '範囲内だけのグループの複製').toBe(201)
      const copyId = ((await dupIn.json()) as { data: { id: number } }).data.id
      createdGroupIds.add(copyId)
      const after = await ownGroups(req)
      expect(after.length, '範囲外を含む複製は作られず、範囲内だけの複製は 1 件増える').toBe(
        before + 1,
      )
      expect(after.find((g) => g.id === copyId)!.permissions, '複製は全権限を写す').toEqual(
        inOnly.permissions,
      )
      // 実効は変わらない: 一般メンバーの割当は残っている
      expect(await memberGroupIds(req, MEMBER_USER_ID), '割当は残る').toEqual([mixed.id])
    })
    await withApi(browser, MEMBER, async (req) => {
      const res = await req.get(`${API}/api/v1/teams/${TEAM}/me/permissions`)
      const perms = ((await res.json()) as { data: { permissions: string[] } }).data.permissions
      console.log(`A47R-11 閉鎖中の一般メンバーの /me/permissions: ${perms.join(',')}`)
      expect(perms, '既存の割当の範囲内の実効').toContain('MANAGE_SCHEDULES')
    })
  })

  test('A47R-12 閉鎖中・管理用の権限グループ画面: ファイル管理の選択肢が無く、範囲外を含むグループは複製・割当できない。単件の割当・解除で他の割当が消えない', async ({
    browser,
  }) => {
    const groups = await withApi(browser, ADMIN, ownGroups)
    const mixed = groups.find((g) => g.name.startsWith(`${RUN}-mixed-renamed`))!
    const mixed2 = groups.find((g) => g.name === `${RUN}-mixed2`)!
    const inOnly = groups.find((g) => g.name === `${RUN}-in`)!
    const scopeInit = `localStorage.setItem('currentScope', ${JSON.stringify(JSON.stringify({ type: 'team', id: String(TEAM_ID), name: 'FC東京U-18' }))})`

    await withPage(
      browser,
      ADMIN,
      async ({ page }) => {
        const list = page.waitForResponse(
          (r) =>
            new URL(r.url()).pathname === '/api/v1/admin/permission-groups' &&
            r.request().method() === 'GET',
        )
        await open(page, '/admin/permission-groups')
        expect((await list).headers()[VIEW_HEADER.toLowerCase()], '一覧の表示版').toBe('CLOSED')
        await expect(
          page.getByTestId(`permission-group-duplicate-${mixed.id}`),
          '範囲外を含むグループの複製ボタン',
        ).toBeDisabled()
        await expect(
          page.getByTestId(`permission-group-assign-${mixed.id}`),
          '範囲外を含むグループの割当ボタン',
        ).toBeDisabled()
        await expect(
          page.getByTestId(`permission-group-assign-${inOnly.id}`),
          '範囲内だけのグループは割り当てられる',
        ).toBeEnabled()

        await page.getByTestId('permission-group-create').click()
        const form = page.getByRole('dialog')
        await expect(form.getByTestId(`permission-option-${PERM_SCHEDULES}`)).toBeVisible()
        await expect(
          form.getByTestId(`permission-option-${PERM_FILES}`),
          'AC-15: ファイル管理の選択肢は 0',
        ).toHaveCount(0)
        await form.getByTestId('pf-cancel').click()

        // 単件の割当（画面）: 既に mixed を持つ一般メンバーへ inOnly を割り当てる
        await page.getByTestId(`permission-group-assign-${inOnly.id}`).click()
        const assign = page.getByRole('dialog')
        await assign.getByRole('textbox').first().fill(String(MEMBER_USER_ID))
        const assigned = page.waitForResponse(
          (r) =>
            r.request().method() === 'PATCH' &&
            new URL(r.url()).pathname ===
              `/api/v1/admin/permission-groups/${inOnly.id}/assign/${MEMBER_USER_ID}`,
        )
        await page.locator('#admin-pg-assign-submit').click()
        expect((await assigned).status(), '単件の割当').toBe(200)
      },
      { init: scopeInit },
    )

    await withApi(browser, ADMIN, async (req) => {
      expect(await memberGroupIds(req, MEMBER_USER_ID), '単件の割当の後、既存の割当も残る').toEqual(
        [mixed.id, inOnly.id].sort((a, b) => a - b),
      )
      // 単件の解除（画面に入口が無いので API）: inOnly だけを外す
      const un = await req.patch(
        `${API}/api/v1/admin/permission-groups/${inOnly.id}/unassign/${MEMBER_USER_ID}?scopeType=TEAM&scopeId=${TEAM_ID}`,
      )
      expect(un.status(), '単件の解除').toBe(200)
      expect(await memberGroupIds(req, MEMBER_USER_ID), '単件の解除の後、他の割当は残る').toEqual([
        mixed.id,
      ])
      // 割当済みの範囲外を含むグループの再割当は 200・不変。未割当の範囲外を含むグループの新規割当は 403
      const again = await req.patch(
        `${API}/api/v1/admin/permission-groups/${mixed.id}/assign/${MEMBER_USER_ID}?scopeType=TEAM&scopeId=${TEAM_ID}`,
        { headers: { [VIEW_HEADER]: 'CLOSED' } },
      )
      expect(again.status(), '割当済みの再割当').toBe(200)
      const fresh = await req.patch(
        `${API}/api/v1/admin/permission-groups/${mixed2.id}/assign/${MEMBER_USER_ID}?scopeType=TEAM&scopeId=${TEAM_ID}`,
        { headers: { [VIEW_HEADER]: 'CLOSED' } },
      )
      expect(fresh.status(), '範囲外を含むグループの新規の単件割当').toBe(403)
      expect(await errorCode(fresh)).toBe('FEATURE_GATE_001')
      expect(await memberGroupIds(req, MEMBER_USER_ID), '拒否の後も割当は変わらない').toEqual([
        mixed.id,
      ])
    })
  })

  test('A47R-19 開放中（対照）: 閉鎖中に名前を変えたグループに範囲外の権限が残り、複製は範囲外を含めて全部写す。範囲外モジュールの状態は変わっていない', async ({
    browser,
  }) => {
    await setClosureOpen(browser, true)
    await withApi(browser, ADMIN, async (req) => {
      const { view, groups } = await teamGroups(req)
      expect(view).toBe('OPEN')
      const mixed = groups.find((g) => g.name === `${RUN}-mixed-renamed`)
      expect(mixed, '閉鎖中の名前の変更が保存されている').toBeDefined()
      expect(mixed!.permissions, '範囲外の権限（MANAGE_SHIFTS）が残る').toEqual([
        'MANAGE_SCHEDULES',
        'MANAGE_SHIFTS',
      ])
      const dup = await req.post(`${API}/api/v1/admin/permission-groups/${mixed!.id}/duplicate`, {
        headers: { [VIEW_HEADER]: 'OPEN' },
      })
      expect(dup.status(), '開放中の複製').toBe(201)
      const copyId = ((await dup.json()) as { data: { id: number } }).data.id
      createdGroupIds.add(copyId)
      const copy = (await teamGroups(req)).groups.find((g) => g.id === copyId)!
      expect(copy.permissions, '複製は範囲外を含めて全部写す').toEqual([
        'MANAGE_SCHEDULES',
        'MANAGE_SHIFTS',
      ])
      const catalog = await req.get(`${API}/api/v1/teams/${TEAM}/modules/catalog`)
      const shift = (
        (await catalog.json()) as { data: { modules: { slug: string; isEnabled: boolean }[] } }
      ).data.modules.find((m) => m.slug === 'shift')
      expect(shift?.isEnabled, '閉鎖中の切替の直送で shift は変わっていない').toBe(false)
    })
    await withApi(browser, MEMBER, async (req) => {
      const res = await req.get(`${API}/api/v1/teams/${TEAM}/me/permissions`)
      const perms = ((await res.json()) as { data: { permissions: string[] } }).data.permissions
      expect(perms, '既存の割当の範囲外の実効（MANAGE_SHIFTS）はそのまま').toContain(
        'MANAGE_SHIFTS',
      )
    })
  })
})

// ===========================================================================
// 開放中（対照）
// ===========================================================================

test('A47R-18 開放中（対照）: 同じ画面に範囲外のモジュール・有料の札・料金入りの使い方・予約の補足・ファイル管理・翻訳の入口が出る', async ({
  browser,
}) => {
  await setClosureOpen(browser, true)
  await withPage(browser, ADMIN, async ({ page }) => {
    await open(page, `/teams/${TEAM}/modules`)
    const main = page.locator('main')
    await expect(
      main.getByText('シフト管理', { exact: true }).first(),
      '範囲外のモジュールが出る',
    ).toBeVisible()
    await expect(main.getByText('決済', { exact: true }).first()).toBeVisible()
    await expect(
      main.getByText('チームの使い方・料金・上限をメンバーに表示').first(),
      '表示設定の項目名は料金入り',
    ).toBeVisible()
    const sidebar = await openSidebar(page)
    await expect(
      sidebar.getByRole('link', { name: 'チームの使い方・料金・上限' }),
      'サイドバーは料金入り',
    ).toBeVisible()
    await sidebar.getByRole('button', { name: '閉じる' }).click()
    await main.getByRole('button', { name: '使い方', exact: true }).click()
    await expect(
      page
        .getByRole('dialog', { name: '機能設定の使い方' })
        .getByText(/「有料プラン」… 有料プランに加入すると使える機能です。/),
      '開放中は有料の説明',
    ).toBeVisible()
  })
  await withPage(browser, ADMIN, async ({ page }) => {
    await open(page, `/teams/${TEAM}/admin`)
    await expect(
      page
        .locator('main')
        .getByText('チームの予約・予算・承認待ち・メンバー・設定をまとめて管理します', {
          exact: true,
        }),
      '開放中の見出し',
    ).toBeVisible()
  })
  await withPage(
    browser,
    ADMIN,
    async ({ page }) => {
      await open(page, `/teams/${TEAM}`)
      const dialog = page.getByTestId('member-permission-setup')
      await expect(dialog).toBeVisible()
      await expect(dialog.getByRole('switch'), '開放中は 3 件').toHaveCount(3)
      await expect(dialog.getByText('ファイル管理', { exact: true })).toBeVisible()
      await expect(page.getByTestId('member-permission-setup-note')).toContainText(
        '機能や料金の詳しい説明は',
      )
      await page.getByTestId('member-permission-setup-later').click()
    },
    { keepSetupDialog: true },
  )
  await withPage(browser, ADMIN, async ({ page }) => {
    await open(page, `/teams/${TEAM}/info`)
    await expect(
      page.getByTestId('team-timezone-help-reservation'),
      '開放中は予約の補足',
    ).toBeVisible()
    await page.getByTestId('team-visibility-select').click()
    await page.getByRole('option', { name: 'メンバー限定' }).click()
    await page.getByTestId('team-visibility-save').click()
    const confirm = page.getByTestId('team-visibility-confirm-dialog')
    await expect(
      confirm.getByTestId('team-visibility-confirm-tokens-notice'),
      '開放中は注意書き',
    ).toBeVisible()
    await confirm.getByTestId('team-visibility-confirm-cancel').click()
  })
  await withPage(browser, ADMIN, async ({ page }) => {
    await open(page, `/organizations/${ORG}`)
    await page.waitForLoadState('networkidle')
    const sidebar = await openSidebar(page)
    await expect(
      sidebar.locator(`a[href$="/organizations/${ORG}/translations"]`),
      '開放中は翻訳の入口',
    ).toBeVisible()
    await sidebar.getByRole('button', { name: '閉じる' }).click()
    await open(page, `/organizations/${ORG}/translations`)
    await expect(page.getByText(CLOSED_TITLE), '開放中は閉鎖表示にならない').toHaveCount(0)
  })
  await withPage(browser, MEMBER, async ({ page }) => {
    await open(page, '/settings/notifications')
    await expect(
      page.locator('main').getByText('予約確定通知', { exact: true }),
      '開放中は範囲外の種別',
    ).toBeVisible()
  })
  await withPage(browser, MEMBER, async ({ page }) => {
    await open(page, `/teams/${TEAM}/guide`)
    const guide = page.locator('main').getByTestId('scope-guide')
    await expect(
      guide.getByText('有料になるのはどんなときですか？'),
      '開放中は料金の Q&A',
    ).toBeVisible()
  })
})

// ===========================================================================
// 横断検索（T14。PR #6831）。開放中に共有ファイルが出ることを確かめてから閉じる（前段の前提データを後段が使うので serial）
// ===========================================================================

/** 検索語。ngram の BOOLEAN MODE で演算子にならないよう英数字だけにする（RUN の `-` は除外演算子になる）。 */
const SEARCH_WORD = `${RUN.replace(/-/g, '')}kensaku`
const SEARCH_FILE_NAME = `${SEARCH_WORD}.pdf`
/** 横断検索の確認で検索する（＝本人の検索履歴が増える）利用者。 */
const SEARCH_ACCOUNTS = [ADMIN, MEMBER, ORG_MEMBER, OTHER]
/** 1 利用者の検索履歴の上限（BE の SearchHistoryService.MAX_HISTORIES）。 */
const SEARCH_HISTORY_MAX = 50

interface SearchApiResult {
  status: number
  view: string | undefined
  cacheControl: string | undefined
  typeCounts: Record<string, number>
  fileResults: { id: number; title: string }[]
  total: number
}

async function searchApi(
  req: APIRequestContext,
  params: Record<string, string>,
): Promise<SearchApiResult> {
  const res = await req.get(`${API}/api/v1/search?${new URLSearchParams(params).toString()}`)
  const status = res.status()
  if (status !== 200)
    return {
      status,
      view: undefined,
      cacheControl: undefined,
      typeCounts: {},
      fileResults: [],
      total: 0,
    }
  const body = (await res.json()) as {
    data: {
      results: { type: string; id: number; title: string }[]
      typeCounts: Record<string, number>
    }
    meta: { total: number }
  }
  return {
    status,
    view: res.headers()[VIEW_HEADER.toLowerCase()],
    cacheControl: res.headers()['cache-control'],
    typeCounts: body.data.typeCounts,
    fileResults: body.data.results.filter((r) => r.type === 'FILE'),
    total: body.meta.total,
  }
}

interface SearchFixture {
  folderId: number
  fileId: number
}

/** チーム fc-u-18 の共有フォルダに、最低可視ロール・個別権限なしの共有ファイルを 1 件入れる（MySQL 直。理由は冒頭の注記）。 */
function createSearchFixture(): SearchFixture {
  // 1 接続・1 トランザクションで入れる（途中で失敗しても作りかけのフォルダを残さない）
  const ids = insertedIds(
    sql(
      `START TRANSACTION;
     INSERT INTO shared_folders (scope_type, team_id, name, created_by, created_at, updated_at)
     VALUES ('TEAM', ${TEAM_ID}, '${RUN}-search-folder', 4, NOW(6), NOW(6));
     SET @folder = LAST_INSERT_ID();
     INSERT INTO shared_files (folder_id, name, file_key, file_size, content_type, created_by, created_at, updated_at)
     VALUES (@folder, '${SEARCH_FILE_NAME}', 'e2e/${RUN}/search', 1024, 'application/pdf', 4, NOW(6), NOW(6));
     SET @file = LAST_INSERT_ID();
     COMMIT;
     SELECT @folder, @file;`,
    ),
    2,
  )
  return { folderId: ids[0]!, fileId: ids[1]! }
}

function removeSearchFixture(f: SearchFixture): void {
  sql(`DELETE FROM shared_files WHERE id = ${f.fileId} AND name = '${SEARCH_FILE_NAME}';`)
  sql(`DELETE FROM shared_folders WHERE id = ${f.folderId} AND name = '${RUN}-search-folder';`)
}

test.describe('横断検索の範囲外の種別（ファイル共有。T14）', () => {
  test.describe.configure({ mode: 'serial' })

  let fixture: SearchFixture | undefined

  test.beforeAll(async ({ browser }) => {
    // 検索のたびに本人の履歴へ検索語が 1 件入り、上限（SearchHistoryService.MAX_HISTORIES = 50）を超えると最古の既存履歴が
    // 消える。後始末で戻せないので、上限に届いている利用者がいれば何も変えずに止める
    for (const account of SEARCH_ACCOUNTS) {
      const userId = await withApi(browser, account, async (req) => {
        const res = await req.get(`${API}/api/v1/users/me`)
        expect(res.status(), `${account.label}: 本人の取得`).toBe(200)
        return ((await res.json()) as { data: { id: number } }).data.id
      })
      const count = Number(sql(`SELECT COUNT(*) FROM search_histories WHERE user_id = ${userId};`))
      expect(
        count,
        `前提: ${account.label} の検索履歴が上限 ${SEARCH_HISTORY_MAX} 件未満（届いていると既存の履歴が消えるため止める）`,
      ).toBeLessThan(SEARCH_HISTORY_MAX)
    }
    fixture = createSearchFixture()
  })

  test.afterAll(async ({ browser }) => {
    if (fixture) removeSearchFixture(fixture)
    // 検索画面の検索で本人の履歴に残った検索語（SEARCH_WORD）だけを消す（他の履歴は残す）
    for (const account of SEARCH_ACCOUNTS) {
      await withApi(browser, account, async (req) => {
        const res = await req.get(`${API}/api/v1/search/recent`)
        expect(res.status(), `${account.label}: 検索履歴の一覧`).toBe(200)
        const rows = ((await res.json()) as { data: { id: number; query: string }[] }).data
        for (const row of rows.filter((r) => r.query === SEARCH_WORD)) {
          const del = await req.delete(`${API}/api/v1/search/recent/${row.id}`)
          expect(del.status(), `${account.label}: 検索履歴 ${row.id} の削除`).toBeLessThan(300)
        }
      })
    }
  })

  test('A47R-20 開放中（対照）: 共有ファイルが検索 API・検索画面の「ファイル」タブと結果に出る（権限あり・一般メンバー）。他テナントには出ない', async ({
    browser,
  }) => {
    await setClosureOpen(browser, true)
    const fileId = fixture!.fileId
    for (const account of [ADMIN, MEMBER]) {
      await withApi(browser, account, async (req) => {
        const all = await searchApi(req, { q: SEARCH_WORD })
        expect(all.status, `${account.label}: 検索 API`).toBe(200)
        expect(all.view, `${account.label}: 表示版`).toBe('OPEN')
        expect(all.typeCounts.FILE, `${account.label}: FILE の件数`).toBe(1)
        expect(
          all.fileResults.map((r) => r.id),
          `${account.label}: FILE の結果`,
        ).toEqual([fileId])
        const detail = await searchApi(req, { q: SEARCH_WORD, type: 'FILE' })
        expect(detail.total, `${account.label}: type=FILE の総件数`).toBe(1)
        expect(detail.fileResults.map((r) => r.id)).toEqual([fileId])
      })
    }
    await withApi(browser, OTHER, async (req) => {
      const all = await searchApi(req, { q: SEARCH_WORD })
      expect(all.status, '他テナント: 検索 API').toBe(200)
      expect(all.typeCounts.FILE ?? 0, '他テナント: 開放中も FILE は 0 件').toBe(0)
      expect(all.fileResults, '他テナント: 開放中も FILE の結果なし').toEqual([])
    })
    await withPage(browser, ADMIN, async ({ page }) => {
      await open(page, `/search?q=${SEARCH_WORD}`)
      await expect(
        page.getByTestId('global-search-tab-FILE'),
        '開放中は「ファイル」タブ',
      ).toBeVisible()
      await expect(
        page.getByTestId(`global-search-result-FILE-${fileId}`),
        '開放中はファイルの結果カード',
      ).toBeVisible()
      await expect(page.locator('main').getByText(SEARCH_FILE_NAME).first()).toBeVisible()
    })
  })

  test('A47R-21 閉鎖中・検索 API: 共有ファイルの件数・結果・typeCounts のキーが無く、type=FILE は 0 件（権限あり・一般メンバー・他テナント・未ログイン）', async ({
    browser,
  }) => {
    await setClosureOpen(browser, false)
    for (const account of [ADMIN, MEMBER, ORG_MEMBER, OTHER]) {
      await withApi(browser, account, async (req) => {
        const all = await searchApi(req, { q: SEARCH_WORD })
        expect(all.status, `${account.label}: 検索 API`).toBe(200)
        expect(all.view, `${account.label}: 表示版`).toBe('CLOSED')
        expect(all.cacheControl ?? '', `${account.label}: no-store`).toContain('no-store')
        expect(
          Object.keys(all.typeCounts),
          `${account.label}: typeCounts に FILE のキーが無い`,
        ).not.toContain('FILE')
        expect(all.fileResults, `${account.label}: FILE の結果なし`).toEqual([])
        const detail = await searchApi(req, { q: SEARCH_WORD, type: 'FILE' })
        expect(detail.status, `${account.label}: type=FILE は 400 にしない`).toBe(200)
        expect(detail.total, `${account.label}: type=FILE の総件数は 0`).toBe(0)
        expect(detail.fileResults, `${account.label}: type=FILE の結果なし`).toEqual([])
        expect(Object.keys(detail.typeCounts)).not.toContain('FILE')
        const sug = await req.get(
          `${API}/api/v1/search/suggestions?${new URLSearchParams({ q: SEARCH_WORD }).toString()}`,
        )
        expect(sug.status(), `${account.label}: サジェスト API`).toBe(200)
        const items = (
          (await sug.json()) as { data: { suggestions: { type: string; text: string }[] } }
        ).data.suggestions
        expect(
          items.filter((i) => i.type === 'FILE' || i.text.includes(SEARCH_FILE_NAME)),
          `${account.label}: サジェストにファイルが無い`,
        ).toEqual([])
      })
    }
    const anon = await browser.newContext({ storageState: { cookies: [], origins: [] } })
    try {
      const res = await anon.request.get(`${API}/api/v1/search?q=${SEARCH_WORD}&type=FILE`)
      expect(res.status(), '未ログイン: 検索 API は 401').toBe(401)
    } finally {
      await anon.close()
    }
  })

  test('A47R-22 閉鎖中・検索画面: 「ファイル」タブ・結果が出ず、?type=FILE の直打ちでも FILE で検索しない。ヘッダの検索候補にもファイルが出ない（ロール横断）', async ({
    browser,
  }) => {
    await setClosureOpen(browser, false)
    for (const account of [ADMIN, MEMBER, OTHER]) {
      await withPage(browser, account, async ({ page }) => {
        const searchQueries: string[] = []
        page.on('request', (r) => {
          const u = new URL(r.url())
          if (u.pathname === '/api/v1/search') searchQueries.push(u.search)
        })
        const main = page.locator('main')

        // 検索語だけ: 概要ビューに「ファイル」タブ・ファイルの結果・ファイル名が無い
        await open(page, `/search?q=${SEARCH_WORD}`)
        await expect(
          page.getByTestId('global-search-tab-ALL'),
          `${account.label}: 検索が終わって種別タブが出る`,
        ).toBeVisible()
        await page.waitForLoadState('networkidle')
        await expect(
          page.getByTestId('global-search-tab-FILE'),
          `${account.label}: 「ファイル」タブなし`,
        ).toHaveCount(0)
        await expect(
          page.locator('[data-testid^="global-search-result-FILE-"]'),
          `${account.label}: ファイルの結果カードなし`,
        ).toHaveCount(0)
        await expect(
          main.getByText(SEARCH_FILE_NAME),
          `${account.label}: ファイル名なし`,
        ).toHaveCount(0)

        // ?type=FILE の直打ち: FILE で検索せず、ファイルの結果もタブも出ない
        searchQueries.length = 0
        // 閉鎖中の ?type=FILE は種別なし（全種別）の検索になる。その検索が成功して概要ビューを描いたことを先に確かめる
        const overview = page.waitForResponse((r) => {
          const u = new URL(r.url())
          return (
            u.pathname === '/api/v1/search' &&
            u.searchParams.get('q') === SEARCH_WORD &&
            !u.searchParams.has('type')
          )
        })
        await open(page, `/search?q=${SEARCH_WORD}&type=FILE`)
        const overviewRes = await overview
        expect(overviewRes.status(), `${account.label}: 直打ちで種別なしの検索が通る`).toBe(200)
        expect(
          ((await overviewRes.json()) as { meta: { viewMode: string } }).meta.viewMode,
          `${account.label}: 直打ちの検索は概要ビュー`,
        ).toBe('OVERVIEW')
        await expect(
          page.getByTestId('global-search-tab-ALL'),
          `${account.label}: 直打ちでも検索結果の種別タブ（すべて）が出る`,
        ).toBeVisible()
        await page.waitForLoadState('networkidle')
        await expect(
          page.getByTestId('global-search-tab-FILE'),
          `${account.label}: 直打ちでもタブなし`,
        ).toHaveCount(0)
        await expect(
          page.locator('[data-testid^="global-search-result-FILE-"]'),
          `${account.label}: 直打ちでも結果カードなし`,
        ).toHaveCount(0)
        await expect(
          main.getByText(SEARCH_FILE_NAME),
          `${account.label}: 直打ちでもファイル名なし`,
        ).toHaveCount(0)
        expect(
          searchQueries.filter((s) =>
            new URLSearchParams(s).get('type')?.split(',').includes('FILE'),
          ),
          `${account.label}: type=FILE の検索要求を出さない`,
        ).toEqual([])
        console.log(
          `A47R-22 ${account.label} type=FILE 直打ち -> ${new URL(page.url()).search} 要求=${JSON.stringify(searchQueries)}`,
        )

        // ヘッダの検索候補（デスクトップ幅）: 候補にファイルの種別・ファイル名が出ない
        const input = page.getByTestId('header-search-input')
        await expect(input, `${account.label}: ヘッダの検索欄`).toBeVisible()
        const suggest = page.waitForResponse(
          (r) => new URL(r.url()).pathname === '/api/v1/search/suggestions',
        )
        await input.fill(SEARCH_WORD)
        const sres = await suggest
        expect(sres.status(), `${account.label}: 候補の取得`).toBe(200)
        const items = (
          (await sres.json()) as { data: { suggestions: { type: string; text: string }[] } }
        ).data.suggestions
        console.log(`A47R-22 ${account.label} ヘッダの候補=${JSON.stringify(items)}`)
        expect(
          items.filter((i) => i.type === 'FILE' || i.text.includes(SEARCH_FILE_NAME)),
          `${account.label}: 候補の応答にファイルが無い`,
        ).toEqual([])
        // 直前の検索が本人の履歴に残るので、候補には検索語（KEYWORD）が出る。候補 UI が描画されたうえでファイルが無いことを見る
        expect(
          items.some((i) => i.type === 'KEYWORD' && i.text === SEARCH_WORD),
          `${account.label}: 候補に検索語が出る`,
        ).toBe(true)
        const list = page.getByTestId('header-search-suggestions')
        await expect(list.getByText(SEARCH_WORD).first(), `${account.label}: 候補 UI`).toBeVisible()
        await expect(
          list.getByText('ファイル', { exact: true }),
          `${account.label}: 候補にファイルの種別なし`,
        ).toHaveCount(0)
        await expect(
          list.getByText(SEARCH_FILE_NAME),
          `${account.label}: 候補にファイル名なし`,
        ).toHaveCount(0)
      })
    }
  })
})
