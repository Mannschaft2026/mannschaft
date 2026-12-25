import {
  expect,
  test,
  type APIRequestContext,
  type Browser,
  type BrowserContext,
  type Page,
} from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'
import { cloneProtectedUser, type FixtureSqlValue } from './helpers/protected-user-clone'
// 閉鎖先の判定は実装と同じ生成定数・判定関数を使う（パターンを spec に写すと閉鎖表の変更に追従しない）。
import { matchesExtendedScopeClosure } from '../../../app/constants/featureGates'

/**
 * CMP-261201-2347 陣 A4-2: 範囲内の画面から範囲外（閉鎖先）への導線を消すことの実機E2E（実BE・実FE・MySQL・Valkey。モックなし）。
 *
 * 仕様は docs/features/early_release/README.md の「A4-2（範囲内画面から範囲外への導線を消す）」。モックの巡回
 * （early-release-closed-links-patrol.spec.ts）が BE を持たないため確かめられない次を、実際のログインセッションで踏む。
 *
 * - 未ログイン: LP（/）の範囲外チップ・閉じた用途行・料金 CTA は隠さず「工事中」の札付きで押せない（a[href]・button でなく、
 *   押してもダイアログが開かない。陣 A4-5 T10）。料金注記と FAQ が工事中の文言（英語でも文間の空白が残る）。
 *   公開チーム／公開組織ページは 200 で、公開イベントのタブ・FAQ 節・FAQPage の JSON-LD が無い。
 * - 一般メンバー（権限なし）・組織の一般メンバー・チーム管理者・組織管理者（権限あり）・SYSTEM_ADMIN・他テナントのメンバー:
 *   代表画面の <main> とサイドバー・ナビ（<main> の外）に閉鎖先への a[href] が 0 件。フォローボタン・サポーター数が無い。
 *   閉鎖中に呼ばない API（follow/status・supporters・onboarding/progresses/me・公開 events・公開 faqs）をブラウザが要求しない。
 * - URL 直打ち: 閉鎖先（/my/onboarding・/teams/{slug}/supporters・/pricing ほか）は A4-1 の閉鎖表示（HTTP 404）。
 * - 対照（偽の緑の防止）: 閉鎖キーを開くと、同じ画面に閉鎖先への導線・公開 FAQ・公開イベントのタブが出て、該当 API を呼ぶ。
 *   公開 FAQ と公開設定を用意したまま閉じ直し、データがあっても公開ページに出ない・取りに行かないことを確かめる。
 *
 * 【前提】seed-e2e-data.js 投入済み（e2e-operator / e2e-admin / e2e-user / e2e-dummy-6 / e2e-dummy-11、
 * チーム fc-u-18・fc-a、組織 JFA・FC東京ユースアカデミー）。閉鎖キーは開始時に管理 API で閉（OFF）にそろえ、終了時に開始前の値へ戻す。
 * 対照のために作る公開 FAQ（チーム fc-u-18・組織 JFA）と公開設定（timelinePostsPublic・publicEventsEnabled）は、
 * 終了時に開始前の内容へ戻す（FAQ の更新 API は閉鎖中は 403 なので、戻す間だけ閉鎖キーを開く）。
 * API を使うのはログイン・フラグの切り替え・前提データ（FAQ・公開設定）の用意と後始末・前提の確認だけ。
 * 判定はすべて画面（DOM）とブラウザが出した要求で行う。
 *
 * 陣 A4-5 T11 で足したもの（陣立て書 §5.3。AC-3・AC-8l/8m/8p・AC-0d）:
 * - LP: SSR の HTML に札が出て、JSON-LD は SoftwareApplication だけ、og:description は閉鎖用の文（AC-8m）。
 *   開放中は /product・/use-cases/school も札 0 件で、/product は 8 リンク＋/pricing（AC-8l の対照）。
 * - 印鑑・回覧板（Q1）: 閉鎖中に一般メンバーが /settings/seals で印鑑を再生成し（既定・押印履歴のタブは無く、範囲外の
 *   印鑑 API を要求しない）、回覧板の受信文書を画面で自分の印鑑で押印できる。対照として開放中も同じ流れ（再生成→押印）が
 *   通り、印鑑設定に既定・押印履歴のタブが出る。認可は API 直叩きで 3 区分（本人は成功、他人・他テナントの印鑑 ID は
 *   同じ 400 CIRCULATION_023 で受信者行が変わらない、他人・他テナントの利用者の印鑑 API は 403 COMMON_002、未認証は 401）。
 * - URL 直打ち: /settings/seals は範囲内で開く（一般メンバー・管理者・他テナント。未ログインはログインへ）。
 *   隣の範囲外 /settings/ad-preferences は閉鎖表示（404）のまま（AC-0d）。
 * - 活動記録の添付（Q3）は実機では見ない: seed（seed-e2e-data.js）に添付付きの活動記録が無く、この検証環境に
 *   R2 互換ストレージ（MinIO）も無いため。BE の IT（ストレージの presign はモック）とモック巡回
 *   （early-release-closed-links-patrol.spec.ts）で担保する。
 * 印鑑の再生成は利用者ごとに 1 時間に 3 回まで（SEAL_011・429。陣 A4-5 T9）で、印鑑を消しても枠は戻らない。
 * そこで印鑑を作る利用者（押印する一般メンバー・同じチームの他人・他テナントの利用者）は実行ごとに新しく作り、
 * 実行をまたいで枠を共有しない（1 実行で 1 人あたり最大 2 回）。何度続けて流しても回数制限に当たらない。
 * 専用利用者は seed と同じく MySQL へ直接作る（`docker exec`。コンテナ名は CMP2347_MYSQL_CONTAINER、既定 mannschaft-mysql）。
 * 印鑑のテストは 1 本ずつ --grep で単独に流せる（専用利用者・印鑑・回覧はテストの中で用意する）。
 * 前提データ（回覧・印鑑・専用利用者）はこの spec が作ったものだけを終了時に片付ける: 回覧は取消→削除、印鑑は削除、
 * 専用利用者はチームから外して招待トークンを消し、退会させる（退会は受付直後に個人情報を消去し、30 日後に物理削除される）。
 * 削除 API の一部は閉鎖中は 403 なので、閉鎖キーを開いた間に行う。
 */

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })

const API = process.env.API_BASE_URL ?? 'http://localhost:8081'
const BASE = process.env.BASE_URL ?? 'http://localhost:3001'
const PASSWORD = 'TestPass2026!'
const CLOSURE_KEY = 'FEATURE_EXTENDED_SCOPE_ENABLED'

/** 閉鎖文言（ja の loadErrorState.states.featureDisabled）。 */
const CLOSED_TITLE = '現在この機能は提供していません'

const OWN_TEAM = 'fc-u-18'
/** 他テナントのチーム（e2e-dummy-11 が MEMBER。e2e-user・e2e-admin は非所属）。 */
const OTHER_TEAM = 'fc-a'
/** 日本サッカー協会（テスト）。e2e-admin が ADMIN。 */
const ADMIN_ORG = 's-f78916b0'
/** FC東京ユースアカデミー（テスト）。e2e-dummy-6 が MEMBER。 */
const MEMBER_ORG = 's-98024ad7'

interface Account {
  label: string
  email: string
}
const OPERATOR: Account = { label: 'SYSTEM_ADMIN', email: 'e2e-operator@test.mannschaft.local' }
const ADMIN: Account = { label: 'チーム管理者・組織管理者（権限あり）', email: 'e2e-admin@test.mannschaft.local' }
const MEMBER: Account = { label: 'チームの一般メンバー（権限なし）', email: 'e2e-user@test.mannschaft.local' }
const ORG_MEMBER: Account = { label: '組織の一般メンバー（権限なし）', email: 'e2e-dummy-6@test.mannschaft.local' }
const OTHER: Account = { label: '他テナントのメンバー', email: 'e2e-dummy-11@test.mannschaft.local' }

/** 閉鎖中に範囲内の画面から呼ばない API（A4-2 T3・T5・T6）。 */
const CLOSED_APIS: { name: string; re: RegExp }[] = [
  { name: 'follow/status', re: /^\/api\/v1\/(teams|organizations)\/[^/]+\/follow\/status$/ },
  { name: 'supporter-entry', re: /^\/api\/v1\/(teams|organizations)\/[^/]+\/supporter-entry$/ },
  { name: 'supporters', re: /^\/api\/v1\/(teams|organizations)\/[^/]+\/supporters$/ },
  { name: 'onboarding/progresses/me', re: /^\/api\/v1\/onboarding\/progresses\/me$/ },
  { name: '公開 events', re: /^\/api\/v1\/public\/(teams|organizations)\/[^/]+\/events$/ },
  { name: '公開 faqs', re: /^\/api\/v1\/public\/(teams|organizations)\/[^/]+\/faqs$/ },
]

// ---------------------------------------------------------------------------
// ログイン状態（同一メールの連続ログイン制限に当たらないよう、アカウントごとに 1 回だけ作る）
// ---------------------------------------------------------------------------
type SessionState = Awaited<ReturnType<BrowserContext['storageState']>>
const sessionStates = new Map<string, Promise<SessionState>>()

async function createSession(browser: Browser, account: Account): Promise<SessionState> {
  const ctx = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  try {
    await loginViaApi(await ctx.newPage(), { email: account.email, password: PASSWORD }, { apiBaseUrl: API })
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
  /** ブラウザが要求した、閉鎖中に呼ばない API（名前とパス）。 */
  closedApiCalls: () => string[]
}

/** 未ログイン（account が null）またはログイン済みの独立コンテキストで fn を実行する。 */
async function withPage(
  browser: Browser,
  account: Account | null,
  fn: (w: Watched) => Promise<void>,
  options: { locale?: string } = {},
): Promise<void> {
  const ctx = await browser.newContext({
    storageState: account ? await stateOf(browser, account) : { cookies: [], origins: [] },
  })
  try {
    if (options.locale) {
      await ctx.addCookies([{ name: 'i18n_locale', value: options.locale, url: BASE }])
    }
    const page = await ctx.newPage()
    page.setDefaultTimeout(30_000)
    page.setDefaultNavigationTimeout(120_000)
    const calls: string[] = []
    page.on('request', (r) => {
      const { pathname } = new URL(r.url())
      const hit = CLOSED_APIS.find((a) => a.re.test(pathname))
      if (hit) calls.push(`${hit.name}: ${pathname}`)
    })
    await fn({ page, closedApiCalls: () => [...calls] })
  } finally {
    await ctx.close()
  }
}

// ---------------------------------------------------------------------------
// フラグ・前提データ（API はログイン・前提・後始末にだけ使う）
// ---------------------------------------------------------------------------
async function withApi<T>(browser: Browser, account: Account, fn: (req: APIRequestContext) => Promise<T>): Promise<T> {
  const ctx = await browser.newContext({ storageState: await stateOf(browser, account) })
  try {
    return await fn(ctx.request)
  } finally {
    await ctx.close()
  }
}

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

async function writeClosureFlag(browser: Browser, enabled: boolean): Promise<void> {
  await withApi(browser, OPERATOR, async (req) => {
    const res = await req.put(`${API}/api/v1/system-admin/feature-flags/${CLOSURE_KEY}`, {
      data: { isEnabled: enabled },
    })
    expect(res.status(), `${CLOSURE_KEY} を ${enabled} に更新`).toBe(200)
  })
}

/** FE サーバー middleware の閉鎖判定（5 秒 TTL）が切り替わり、/pricing の HTTP 応答が期待値になるまで待つ。 */
async function waitForSsrClosure(request: APIRequestContext, expected: 404 | 200): Promise<void> {
  await expect
    .poll(
      async () =>
        (await request.get('/pricing', { headers: { Accept: 'text/html' }, maxRedirects: 0 })).status(),
      { message: `FE サーバーの閉鎖判定が切り替わる（/pricing が ${expected}）`, timeout: 60_000, intervals: [1_000, 2_000] },
    )
    .toBe(expected)
}

async function setClosure(browser: Browser, request: APIRequestContext, open: boolean): Promise<void> {
  await writeClosureFlag(browser, open)
  await waitForSsrClosure(request, open ? 200 : 404)
}

type ScopeKind = 'teams' | 'organizations'
interface PublicSettings {
  timelinePostsPublic: boolean
  publicEventsEnabled: boolean
}
interface FaqEditor {
  fixedQuestions: { questionKey: string; answer: string | null }[]
  customFaqs: { id: string | null; questionText: string; answer: string; displayOrder: number }[]
}

async function getPublicSettings(req: APIRequestContext, kind: ScopeKind, slug: string): Promise<PublicSettings> {
  const res = await req.get(`${API}/api/v1/admin/${kind}/${slug}/public-settings`)
  expect(res.status(), `${kind}/${slug} の公開設定を読む`).toBe(200)
  const d = ((await res.json()) as { data: PublicSettings }).data
  return { timelinePostsPublic: d.timelinePostsPublic, publicEventsEnabled: d.publicEventsEnabled }
}

async function patchPublicSettings(
  req: APIRequestContext,
  kind: ScopeKind,
  slug: string,
  body: PublicSettings,
): Promise<void> {
  const res = await req.patch(`${API}/api/v1/admin/${kind}/${slug}/public-settings`, { data: body })
  expect(res.status(), `${kind}/${slug} の公開設定を更新`).toBeLessThan(300)
}

async function getFaqEditor(req: APIRequestContext, kind: ScopeKind, slug: string): Promise<FaqEditor> {
  const res = await req.get(`${API}/api/v1/admin/${kind}/${slug}/faqs`)
  expect(res.status(), `${kind}/${slug} の FAQ を読む（閉鎖キー開）`).toBe(200)
  const body = (await res.json()) as FaqEditor | { data: FaqEditor }
  return 'data' in body ? body.data : body
}

async function putFaq(req: APIRequestContext, kind: ScopeKind, slug: string, editor: FaqEditor): Promise<void> {
  const res = await req.put(`${API}/api/v1/admin/${kind}/${slug}/faqs`, {
    data: {
      fixedAnswers: editor.fixedQuestions
        .filter((q) => q.answer !== null && q.answer !== '')
        .map((q) => ({ questionKey: q.questionKey, answer: q.answer! })),
      customFaqs: editor.customFaqs,
    },
  })
  expect(res.status(), `${kind}/${slug} の FAQ を保存`).toBeLessThan(300)
}

// ---------------------------------------------------------------------------
// 印鑑・回覧板の前提データ（陣 A4-5 T11。API は前提・後始末・状態の確認だけに使う）
// ---------------------------------------------------------------------------
interface Seal {
  sealId: number
  variant: string
}
interface Recipient {
  userId: number
  status: string
  sealId: number | null
  sealVariant: string | null
}

async function myUserId(req: APIRequestContext): Promise<number> {
  const res = await req.get(`${API}/api/v1/users/me`)
  expect(res.status(), '自分の利用者情報').toBe(200)
  return ((await res.json()) as { data: { id: number } }).data.id
}

async function listSeals(req: APIRequestContext, userId: number): Promise<Seal[]> {
  const res = await req.get(`${API}/api/v1/users/${userId}/seals`)
  expect(res.status(), `利用者 ${userId} の印鑑一覧（本人）`).toBe(200)
  return ((await res.json()) as { data: Seal[] }).data
}

// ---- 実行ごとの専用利用者 ----
// 印鑑の再生成は利用者ごとに 1 時間 3 回まで（SEAL_011・429。陣 A4-5 T9）。seed の利用者で再生成すると、印鑑を消しても
// 枠は戻らず、続けて流すと 429 で赤になる。そこで印鑑を作る利用者は実行ごとに新しく作り（枠を共有しない）、終了時に
// チームから外して退会させる。作成は seed と同じく MySQL へ直接入れる（登録 API は確認メールと IP 単位の回数制限が
// あり、回数制限を共有する点で同じ問題になるため）。パスワードと暗号化済みの氏名は seed の利用者 e2e-dummy-1 から写す
// （印影は写した氏名で作られる）。コンテナ名は CMP2347_MYSQL_CONTAINER で変えられる。
const MYSQL_CONTAINER = process.env.CMP2347_MYSQL_CONTAINER ?? 'mannschaft-mysql'
const MYSQL_DATABASE = process.env.CMP2347_MYSQL_DATABASE ?? 'mannschaft'
const RUN = `${Date.now().toString(36)}${Math.random().toString(36).slice(2, 6)}`
/** fc-a（OTHER_TEAM）の ADMIN（他テナントの専用利用者を招くためだけに使う）。 */
const OTHER_TEAM_ADMIN: Account = { label: '他テナントのチーム管理者', email: 'e2e-dummy-10@test.mannschaft.local' }

function sql(statement: string): string {
  return execFileSync(
    'docker',
    ['exec', '-i', MYSQL_CONTAINER, 'sh', '-c',
      'MYSQL_PWD="${MYSQL_ROOT_PASSWORD:-root}" exec mysql -uroot --default-character-set=utf8mb4 -N -B --raw "$1"',
      'mysql', MYSQL_DATABASE],
    { input: statement, encoding: 'utf8', timeout: 60_000 },
  ).trim()
}

function bindFixtureValues(statement: string, values: FixtureSqlValue[]): string {
  const segments = statement.split('?')
  if (segments.length !== values.length + 1) throw new Error('合成利用者SQLの引数数が不正です')
  return values.reduce<string>((query, value, index) => {
    const literal = value === null
      ? 'NULL'
      : typeof value === 'number'
        ? String(value)
        : `CONVERT(X'${Buffer.from(value, 'utf8').toString('hex')}' USING utf8mb4)`
    return query + literal + segments[index + 1]
  }, segments[0]!)
}

interface RunActor extends Account {
  userId: number
}
interface RunActors {
  /** fc-u-18 の一般メンバー（押印する本人）。 */
  member: RunActor
  /** fc-u-18 の一般メンバー（同じチームの他人）。 */
  peer: RunActor
  /** fc-a の一般メンバー（他テナント）。 */
  outsider: RunActor
}
/** 後始末の記録（作った順）。 */
const createdUsers: RunActor[] = []
const createdMemberships: { admin: Account; teamSlug: string; userId: number; tokenId: number }[] = []
let runActors: Promise<RunActors> | null = null

async function insertRunUser(role: string): Promise<RunActor> {
  const email = `e2e-a45-${role}-${RUN}@test.mannschaft.local`
  const userId = await cloneProtectedUser({
    scalar(statement, values) {
      return sql(bindFixtureValues(statement, values)) || null
    },
    insert(statement, values) {
      const [affectedRows, insertId] = sql(bindFixtureValues(statement, values)
        + '; SELECT ROW_COUNT(), LAST_INSERT_ID();').split('\t').map(Number)
      return { affectedRows: affectedRows ?? 0, insertId: insertId ?? 0 }
    },
  }, {
    email,
    templateEmail: 'e2e-dummy-1@test.mannschaft.local',
    displayName: `A45${role}${RUN}`,
    searchable: false,
  })
  const actor = { label: `専用利用者（${role}）`, email, userId }
  createdUsers.push(actor)
  return actor
}

/** 管理者が招待トークン（MEMBER・1 回限り）を出し、専用利用者が参加する。 */
async function joinTeam(browser: Browser, admin: Account, teamSlug: string, actor: RunActor): Promise<void> {
  const issued = await withApi(browser, admin, async (req) => {
    const res = await req.post(`${API}/api/v1/teams/${teamSlug}/invite-tokens`, { data: { roleId: 4, maxUses: 1, expiresIn: '1d' } })
    expect(res.status(), `${teamSlug} の招待トークン`).toBe(201)
    return ((await res.json()) as { data: { id: number; token: string } }).data
  })
  createdMemberships.push({ admin, teamSlug, userId: actor.userId, tokenId: issued.id })
  await withApi(browser, actor, async (req) => {
    const res = await req.post(`${API}/api/v1/invite/${issued.token}/join`)
    expect(res.status(), `${actor.label} が ${teamSlug} に参加`).toBe(200)
  })
}

/** この実行の専用利用者（初めて要るときに作る。--grep でどのテストを単独で流しても用意される）。 */
function runActorsOf(browser: Browser): Promise<RunActors> {
  runActors ??= (async () => {
    const member = await insertRunUser('member')
    const peer = await insertRunUser('peer')
    const outsider = await insertRunUser('outsider')
    await joinTeam(browser, ADMIN, OWN_TEAM, member)
    await joinTeam(browser, ADMIN, OWN_TEAM, peer)
    await joinTeam(browser, OTHER_TEAM_ADMIN, OTHER_TEAM, outsider)
    return { member, peer, outsider }
  })()
  return runActors
}

/** 本人の印鑑を API で取る。無ければ再生成（初回生成）して用意する。この spec が作った ID は後始末の対象に載せる。 */
async function ensureOwnSeals(browser: Browser, actor: RunActor): Promise<Seal[]> {
  return withApi(browser, actor, async (req) => {
    const current = await listSeals(req, actor.userId)
    if (current.length > 0) return current
    const res = await req.post(`${API}/api/v1/users/${actor.userId}/seals/regenerate`)
    expect(res.status(), `${actor.label} の印鑑の再生成（本人）`).toBe(200)
    const seals = ((await res.json()) as { data: Seal[] }).data
    expect(seals.length, `${actor.label} の印鑑が 1 件以上ある`).toBeGreaterThan(0)
    rememberCreatedSeals(actor, actor.userId, seals, new Set())
    return seals
  })
}

function rememberCreatedSeals(account: Account, userId: number, seals: Seal[], before: Set<number>): void {
  for (const seal of seals) {
    if (!before.has(seal.sealId) && !createdSeals.some((c) => c.sealId === seal.sealId)) {
      createdSeals.push({ account, userId, sealId: seal.sealId })
    }
  }
}

/** チーム管理者が回覧（順番回覧・受信者は一般メンバー→管理者）を作って開始する。後始末の対象に載せる。 */
async function createActiveCirculation(browser: Browser, title: string, recipientUserIds: number[]): Promise<number> {
  return withApi(browser, ADMIN, async (req) => {
    const created = await req.post(`${API}/api/v1/teams/${OWN_TEAM}/circulations`, {
      data: {
        title,
        body: 'CMP-261201-2347 A4-5 実機E2E の前提データ',
        circulationMode: 'SEQUENTIAL',
        priority: 'NORMAL',
        recipients: recipientUserIds.map((userId, i) => ({ userId, sortOrder: i + 1 })),
      },
    })
    expect(created.status(), `回覧「${title}」の作成`).toBe(201)
    const doc = ((await created.json()) as { data: { id: number; scopeId: number } }).data
    createdCirculations.push({ scopeId: doc.scopeId, id: doc.id })
    const activated = await req.post(`${API}/api/v1/teams/${OWN_TEAM}/circulations/${doc.id}/activate`)
    expect(activated.status(), `回覧「${title}」の開始`).toBe(200)
    return doc.id
  })
}

async function recipientsOf(browser: Browser, documentId: number): Promise<Recipient[]> {
  return withApi(browser, ADMIN, async (req) => {
    const res = await req.get(`${API}/api/v1/circulations/${documentId}/recipients`)
    expect(res.status(), `回覧 ${documentId} の受信者一覧`).toBe(200)
    return ((await res.json()) as { data: Recipient[] }).data
  })
}

/** 回覧を後始末する（回覧中なら取消してから削除。既に無ければ何もしない）。 */
async function deleteCirculation(req: APIRequestContext, scopeId: number, id: number): Promise<void> {
  const base = `${API}/api/v1/teams/${scopeId}/circulations/${id}`
  const detail = await req.get(base)
  if (detail.status() === 404) return
  const status = detail.ok() ? ((await detail.json()) as { data: { status: string } }).data.status : null
  if (status === 'ACTIVE') {
    const cancelled = await req.post(`${base}/cancel`)
    expect(cancelled.status(), `回覧 ${id} の取消`).toBe(200)
  }
  const deleted = await req.delete(base)
  expect([200, 204, 404], `回覧 ${id} の削除`).toContain(deleted.status())
}

async function errorCodeOf(res: { json: () => Promise<unknown> }): Promise<string | undefined> {
  const body = (await res.json()) as { error?: { code?: string } }
  return body.error?.code
}

// ---------------------------------------------------------------------------
// 判定
// ---------------------------------------------------------------------------
/** href が閉鎖先（閉鎖表に当たる自ドメインのパス）か。 */
function closedPathOf(href: string): string | null {
  let path = href
  if (!href.startsWith('/')) {
    // 絶対 URL は自ドメインのものだけパスで照合する（mailto:・tel:・# などアプリ内の遷移でないものは対象外）
    if (!/^https?:\/\//.test(href)) return null
    const url = new URL(href)
    if (url.origin !== new URL(BASE).origin) return null
    path = url.pathname
  }
  path = path.split(/[?#]/)[0]!
  return matchesExtendedScopeClosure(path) ? path : null
}

async function hrefs(page: Page, selector: string): Promise<string[]> {
  return page.locator(selector).evaluateAll((els) => els.map((e) => e.getAttribute('href') ?? ''))
}

/** <main> 内と <main> の外（サイドバー・ヘッダー・ナビ）の閉鎖先リンク。 */
async function closedLinks(page: Page): Promise<{ main: string[]; outside: string[]; mainTotal: number }> {
  const inMain = await hrefs(page, 'main a[href]')
  const all = await hrefs(page, 'a[href]')
  const mainClosed = inMain.map(closedPathOf).filter((p): p is string => p !== null)
  const allClosed = all.map(closedPathOf).filter((p): p is string => p !== null)
  const outside = [...allClosed]
  for (const p of mainClosed) outside.splice(outside.indexOf(p), 1)
  return { main: mainClosed, outside, mainTotal: inMain.length }
}

async function waitForNuxtReady(page: Page): Promise<void> {
  await waitForHydration(page)
  await page.waitForFunction(
    () => {
      const el = document.querySelector('#__nuxt') as
        | (Element & { __vue_app__?: { config: { globalProperties: { $nuxt?: { isHydrating?: boolean } } } } })
        | null
      return el?.__vue_app__?.config.globalProperties.$nuxt?.isHydrating === false
    },
    undefined,
    { timeout: 60_000 },
  )
}

interface Screen {
  path: string
  name: string
  /** 画面本体が描かれたことを示す要素（空描画の 0 件を合格にしない）。 */
  ready: (page: Page) => ReturnType<Page['locator']>
  /** 閉鎖中は <main> に a[href] を持たない画面（カレンダー・ヘルプ Q&A）。描画完了は ready だけで見る。 */
  noMainLinks?: boolean
}

const h1 = (name: string) => (page: Page) => page.locator('main').getByRole('heading', { level: 1, name }).first()
const mainLink = (href: string) => (page: Page) => page.locator(`main a[href="${href}"]`).first()
const mainTestId = (id: string) => (page: Page) => page.locator('main').getByTestId(id).first()

/** 画面を開き、描画完了を待って、閉鎖先リンク 0 件・フォロー系の表示なし・閉鎖中に呼ばない API の要求なしを確かめる。 */
async function expectNoClosedLinks(w: Watched, screen: Screen): Promise<void> {
  const { page } = w
  const res = await page.goto(screen.path, { waitUntil: 'domcontentloaded' })
  expect(res?.status(), `${screen.name}（${screen.path}）は HTTP 200`).toBe(200)
  await waitForNuxtReady(page)
  await expect(screen.ready(page), `${screen.name} の画面本体が描かれている`).toBeVisible({ timeout: 60_000 })
  await page.waitForLoadState('networkidle')
  // Vite の dev サーバーは初回に依存を最適化し直すと画面を再読み込みする。数える直前に画面本体がまだ描かれていることを
  // 確かめ直す（読み込み中の空の画面で 0 件になる偽の緑を防ぐ）。
  await expect(screen.ready(page), `${screen.name} の画面本体が（数える時点でも）描かれている`).toBeVisible({ timeout: 60_000 })
  await expect(page.getByTestId('error-page')).toHaveCount(0)
  if (!screen.noMainLinks) {
    await expect
      .poll(async () => (await closedLinks(page)).mainTotal, {
        message: `${screen.name} の <main> に範囲内のリンクがある（空描画でない）`,
        timeout: 60_000,
      })
      .toBeGreaterThan(0)
  }
  const links = await closedLinks(page)
  expect(links.main, `${screen.name} の <main> に閉鎖先へのリンクが無い`).toEqual([])
  expect(links.outside, `${screen.name} のサイドバー・ナビに閉鎖先へのリンクが無い`).toEqual([])
  await expect(page.getByTestId('scope-header-supporter-count'), 'サポーター数を出さない').toHaveCount(0)
  await expect(page.locator('[data-testid^="follow-"]'), 'フォロー系のボタン・状態を出さない').toHaveCount(0)
  expect(w.closedApiCalls(), `${screen.name} で閉鎖中に呼ばない API を要求しない`).toEqual([])
}

const MY: Screen = { path: '/my', name: 'マイページ', ready: h1('マイページ') }
const SETTINGS: Screen = { path: '/settings', name: '設定ハブ', ready: h1('設定') }
const CALENDAR: Screen = { path: '/calendar', name: 'カレンダー', ready: mainTestId('calendar-body'), noMainLinks: true }
// ヘルプ Q&A の <main> の a[href] は開放中のチュートリアル誘導（/my/onboarding）だけで、閉鎖中は 0 件が正しい。
const HELP_QA: Screen = { path: '/help/qa', name: 'ヘルプ Q&A', ready: h1('よくある質問（Q&A）'), noMainLinks: true }
const DASHBOARD: Screen = { path: '/dashboard', name: 'ダッシュボード', ready: mainTestId('scope-carousel') }
const team = (slug: string, sub = ''): Screen => ({
  path: `/teams/${slug}${sub}`,
  name: `チーム ${slug}${sub}`,
  ready: mainLink(`/teams/${slug}/members`),
})
const org = (slug: string, sub = ''): Screen => ({
  path: `/organizations/${slug}${sub}`,
  name: `組織 ${slug}${sub}`,
  // 基本情報のタブ（非所属の閲覧者にもメンバーにも出る。メンバーのタブは非所属には出ない）
  ready: mainLink(`/organizations/${slug}/info`),
})
/** 管理の設定ハブ（AdminSettingsHub）。<main> 内のリンクが描かれたことを待つ。 */
const adminSettings = (kind: ScopeKind, slug: string): Screen => ({
  path: `/${kind}/${slug}/admin/settings`,
  name: `${kind}/${slug} の管理設定ハブ`,
  ready: (page) => page.locator('main a[href]').first(),
})

// ---------------------------------------------------------------------------
// 開始時・終了時
// ---------------------------------------------------------------------------
let originalClosure: boolean | null = null
const originalPublicSettings = new Map<string, PublicSettings>()
const originalFaqs = new Map<string, FaqEditor>()
const FAQ_TARGETS: { kind: ScopeKind; slug: string }[] = [
  { kind: 'teams', slug: OWN_TEAM },
  { kind: 'organizations', slug: ADMIN_ORG },
]
/** 印鑑・回覧板の前提データ（この spec が作ったものだけ。終了時に消す）。 */
const createdCirculations: { scopeId: number; id: number }[] = []
const createdSeals: { account: Account; userId: number; sealId: number }[] = []
const FAQ_QUESTION = 'CMP2347-A42 実機E2E の質問'
const FAQ_ANSWER = 'CMP2347-A42 実機E2E の回答'

test.beforeAll(async ({ browser, request }) => {
  originalClosure = await readClosureFlag(browser)
  await setClosure(browser, request, false)
})

/**
 * 後始末の各手順を最後まで走らせる。1 つが失敗してもほかの手順（とくに閉鎖キーの復元）を止めず、
 * 失敗はすべて集めて最後にまとめて投げる（握りつぶさず、テストとしては赤にする）。
 */
async function runCleanupSteps(steps: { name: string; run: () => Promise<void> }[]): Promise<void> {
  const failures: string[] = []
  for (const step of steps) {
    try {
      await step.run()
    } catch (error) {
      failures.push(`${step.name}: ${error instanceof Error ? error.message : String(error)}`)
    }
  }
  if (failures.length > 0) {
    throw new Error(`後始末に失敗した手順があります（${failures.length} 件）:\n${failures.join('\n')}`)
  }
}

test.afterAll(async ({ browser, request }) => {
  // 対照で用意した FAQ・公開設定を開始前へ戻す（FAQ の更新 API は閉鎖中は 403 なので、戻す間だけ開く）。
  // 閉鎖キーの復元は、ほかの手順の成否にかかわらず必ず最後に行う（finally）。
  const steps: { name: string; run: () => Promise<void> }[] = []
  const needsOpen =
    originalFaqs.size > 0 ||
    originalPublicSettings.size > 0 ||
    createdCirculations.length > 0 ||
    createdSeals.length > 0 ||
    createdUsers.length > 0
  if (needsOpen) {
    steps.push({ name: '閉鎖キーを一時的に開く（FAQ の復元・印鑑の削除のため）', run: () => writeClosureFlag(browser, true) })
    // 回覧（受信者行が印鑑 ID を持つ）を先に消し、そのあと印鑑を消す
    for (const doc of createdCirculations) {
      steps.push({
        name: `回覧 ${doc.id} を取消・削除`,
        run: () => withApi(browser, ADMIN, (req) => deleteCirculation(req, doc.scopeId, doc.id)),
      })
    }
    for (const seal of createdSeals) {
      steps.push({
        name: `${seal.account.label} の印鑑 ${seal.sealId} を削除`,
        run: () =>
          withApi(browser, seal.account, async (req) => {
            const res = await req.delete(`${API}/api/v1/users/${seal.userId}/seals/${seal.sealId}`)
            expect([204, 200, 404], `印鑑 ${seal.sealId} の削除`).toContain(res.status())
          }),
      })
    }
    // 専用利用者: チームから外し、招待トークンを消し、退会させる（退会は受付直後に個人情報を消去し、30 日後に物理削除される）。
    // 外す処理とトークンを消す処理は別ステップにし、片方が失敗しても他方を必ず実行して失敗を報告する。
    for (const m of createdMemberships) {
      steps.push({
        name: `${m.teamSlug} から利用者 ${m.userId} を外す`,
        run: () =>
          withApi(browser, m.admin, async (req) => {
            const removed = await req.delete(`${API}/api/v1/teams/${m.teamSlug}/members/${m.userId}`)
            expect([200, 204, 404], `${m.teamSlug} から ${m.userId} を外す`).toContain(removed.status())
          }),
      })
      steps.push({
        name: `${m.teamSlug} の招待トークン ${m.tokenId} を消す`,
        run: () =>
          withApi(browser, m.admin, async (req) => {
            const token = await req.delete(`${API}/api/v1/teams/${m.teamSlug}/invite-tokens/${m.tokenId}`)
            expect([200, 204, 404], `招待トークン ${m.tokenId} を消す`).toContain(token.status())
          }),
      })
    }
    for (const user of createdUsers) {
      steps.push({
        name: `${user.label}（${user.userId}）を退会させる`,
        run: () =>
          withApi(browser, user, async (req) => {
            const res = await req.delete(`${API}/api/v1/users/me`, { data: { currentPassword: PASSWORD } })
            expect(res.status(), `${user.label} の退会`).toBe(200)
          }),
      })
    }
    for (const { kind, slug } of FAQ_TARGETS) {
      const faq = originalFaqs.get(`${kind}/${slug}`)
      if (faq) {
        steps.push({
          name: `${kind}/${slug} の FAQ を開始前へ戻す`,
          run: () => withApi(browser, ADMIN, (req) => putFaq(req, kind, slug, faq)),
        })
      }
      const settings = originalPublicSettings.get(`${kind}/${slug}`)
      if (settings) {
        steps.push({
          name: `${kind}/${slug} の公開設定を開始前へ戻す`,
          run: () => withApi(browser, ADMIN, (req) => patchPublicSettings(req, kind, slug, settings)),
        })
      }
    }
  }
  try {
    await runCleanupSteps(steps)
  } finally {
    if (originalClosure !== null) await setClosure(browser, request, originalClosure)
  }
})

// ---------------------------------------------------------------------------
test.describe('前提', () => {
  test('ロールと所属（ラベルだけを信じない）', async ({ browser }) => {
    // GET /{kind}/{slug}/me/permissions は所属の有無にかかわらず 200 を返す。roleName は
    // DefaultAccessControlService#getRoleName（resolveEffectiveRoleName）の値で、user_roles と memberships の
    // どちらにも行が無ければ null（非所属）。障害・認証エラーを「非所属」と取り違えないよう、200 を確かめてから読む。
    interface MyPermissions {
      roleName: string | null
      scopeAdminOrDeputy: boolean
    }
    const permsOf = async (account: Account, kind: ScopeKind, slug: string): Promise<MyPermissions> =>
      withApi(browser, account, async (req) => {
        const res = await req.get(`${API}/api/v1/${kind}/${slug}/me/permissions`)
        expect(res.status(), `${account.label} の ${kind}/${slug} の権限取得は 200`).toBe(200)
        const data = ((await res.json()) as { data: MyPermissions }).data
        return { roleName: data.roleName ?? null, scopeAdminOrDeputy: data.scopeAdminOrDeputy }
      })
    expect((await permsOf(ADMIN, 'teams', OWN_TEAM)).roleName).toBe('ADMIN')
    expect((await permsOf(ADMIN, 'organizations', ADMIN_ORG)).roleName).toBe('ADMIN')
    expect((await permsOf(MEMBER, 'teams', OWN_TEAM)).roleName).toBe('MEMBER')
    expect((await permsOf(ORG_MEMBER, 'organizations', MEMBER_ORG)).roleName).toBe('MEMBER')
    expect((await permsOf(OTHER, 'teams', OTHER_TEAM)).roleName).toBe('MEMBER')
    // 他テナント: e2e-dummy-11 は fc-u-18・JFA のどちらにも所属しない（ロール名 null。SUPPORTER・GUEST も無い）
    for (const [kind, slug] of [
      ['teams', OWN_TEAM],
      ['organizations', ADMIN_ORG],
    ] as const) {
      expect(await permsOf(OTHER, kind, slug), `${OTHER.label} は ${kind}/${slug} に非所属`).toEqual({
        roleName: null,
        scopeAdminOrDeputy: false,
      })
    }
    // 直打ちに使う閉鎖先が閉鎖表に当たる（閉鎖表が変わったら気づけるように）
    for (const p of ['/my/onboarding', `/teams/${OWN_TEAM}/supporters`, `/organizations/${ADMIN_ORG}/supporters`, '/pricing']) {
      expect(matchesExtendedScopeClosure(p), `${p} は閉鎖表に当たる`).toBe(true)
    }
  })
})

test.describe('未ログイン: LP と公開ページ', () => {
  // 札の対象は機能の BE パッケージが範囲内かで決める（frontend/app/utils/lpUnderConstruction.ts。陣 A4-5 T10）。
  // 予約管理・ファイル共有は範囲外なので札あり、アンケート・投票（survey）と回覧板・電子印鑑は範囲内なので札なし。
  const CLOSED_CHIPS = ['予約管理', 'シフト管理', 'ファイル共有', '会費・決済', 'マッチング・大会', 'ポイントカードウォレット', 'カルテ', '村（コミュニティ）']
  const OPEN_CHIPS = ['チーム・組織管理', 'スケジュール・出欠', 'チャット', 'アンケート・投票', '回覧板・電子印鑑']
  const CLOSED_USE_CASES = ['整骨院', '美容室', 'ジム', '飲食店', 'マンション管理組合']
  const BADGE = '[data-testid="under-construction-badge"]'

  test('LP（/）: 範囲外チップ・閉じた用途行・料金 CTA は工事中の札付きで押せず、料金注記と FAQ が工事中の文言', async ({ browser }) => {
    await withPage(browser, null, async (w) => {
      const { page } = w
      const res = await page.goto('/', { waitUntil: 'domcontentloaded' })
      expect(res?.status()).toBe(200)
      await waitForNuxtReady(page)
      await expect(page.locator('#lp-features h2')).toBeVisible()
      await expect(page.locator('#lp-cta')).toBeAttached()
      const chips = page.locator('#lp-features button')
      for (const name of OPEN_CHIPS) await expect(chips.filter({ hasText: name }), `範囲内チップ ${name}`).toHaveCount(1)
      const closedChips = page.locator('#lp-features [aria-disabled="true"]')
      for (const name of CLOSED_CHIPS) {
        await expect(chips.filter({ hasText: name }), `範囲外チップ ${name} は button でない`).toHaveCount(0)
        const chip = closedChips.filter({ hasText: name })
        await expect(chip, `範囲外チップ ${name} は札付きで出る`).toHaveCount(1)
        await expect(chip.locator(BADGE)).toHaveCount(1)
        await chip.click()
        await expect(page.getByRole('dialog'), `範囲外チップ ${name} を押してもダイアログが開かない`).toHaveCount(0)
      }
      const useCases = page.locator('#lp-usecases button')
      await expect(useCases.filter({ hasText: '学校' }), '範囲内の用途 学校').toHaveCount(1)
      const closedUseCases = page.locator('#lp-usecases [aria-disabled="true"]')
      for (const name of CLOSED_USE_CASES) {
        await expect(useCases.filter({ hasText: name }), `閉じた用途 ${name} は button でない`).toHaveCount(0)
        const row = closedUseCases.filter({ hasText: name })
        await expect(row.locator(BADGE), `閉じた用途 ${name} は札付きで出る`).toHaveCount(1)
        await row.click()
        await expect(page.getByRole('dialog'), `閉じた用途 ${name} を押してもダイアログが開かない`).toHaveCount(0)
      }
      await expect(page.locator('a[href="/pricing"]'), '料金への導線を出さない').toHaveCount(0)
      await expect(page.getByRole('link', { name: '料金プランを見る' })).toHaveCount(0)
      const pricing = page.getByTestId('lp-cta-pricing-under-construction')
      await expect(pricing).toContainText('料金プランを見る')
      await expect(pricing.locator(BADGE)).toHaveCount(1)
      const note = page.locator('#lp-features p').filter({ has: page.locator('i.pi-info-circle') })
      await expect(note).toHaveText('現在は基本機能を無料で提供しています。有料プランは工事中です。')
      const faq0 = page.locator('details').filter({ hasText: '無料で使えますか？' })
      await faq0.locator('summary').click()
      await expect(faq0.locator('p').first()).toHaveText('現在は基本機能を無料で提供しています。有料プランは工事中です。')
      const faq8 = page.locator('details').filter({ hasText: '18歳未満でも使えますか？' })
      await faq8.locator('summary').click()
      await expect(faq8.locator('p').first()).toContainText('会費の代理支払いは現在工事中です。')
      const faq9 = page.locator('details').filter({ hasText: '高齢の家族を見守ることはできますか？' })
      await faq9.locator('summary').click()
      await expect(faq9.locator('p').first()).toContainText('不在アラートの自動通知は、現在工事中です。')
      const links = await closedLinks(page)
      expect([...links.main, ...links.outside], 'LP に閉鎖先へのリンクが無い').toEqual([])
      expect(w.closedApiCalls()).toEqual([])
    })
  })

  test('/product と /use-cases/school: 範囲外は工事中の札付きで、閉鎖先へのリンクが無い', async ({ browser }) => {
    await withPage(browser, null, async ({ page }) => {
      expect((await page.goto('/product', { waitUntil: 'domcontentloaded' }))?.status()).toBe(200)
      await waitForNuxtReady(page)
      await expect(page.locator('h1')).toBeVisible()
      const cards = page.getByTestId('product-feature-card')
      await expect(cards).toHaveCount(8)
      await expect(page.locator('[data-testid="product-feature-card"][aria-disabled="true"]').locator(BADGE)).toHaveCount(4)
      await expect(page.locator('a[href="/pricing"]')).toHaveCount(0)
      await expect(page.getByTestId('product-pricing-section').locator(BADGE).first()).toBeVisible()
      let links = await closedLinks(page)
      expect([...links.main, ...links.outside], '/product に閉鎖先へのリンクが無い').toEqual([])

      expect((await page.goto('/use-cases/school', { waitUntil: 'domcontentloaded' }))?.status()).toBe(200)
      await waitForNuxtReady(page)
      await expect(page.locator('h1')).toBeVisible()
      await expect(page.locator('ol li').first()).toBeVisible()
      await expect(page.locator(BADGE)).toHaveCount(5)
      links = await closedLinks(page)
      expect([...links.main, ...links.outside], '/use-cases/school に閉鎖先へのリンクが無い').toEqual([])
    })
  })

  test('LP の SSR（AC-8m）: HTML に工事中の札が出て、JSON-LD は SoftwareApplication だけ、og:description は閉鎖用の文', async ({ request }) => {
    for (const path of ['/', '/product', '/use-cases/school']) {
      const res = await request.get(path, { headers: { Accept: 'text/html' } })
      expect(res.status(), `${path} の SSR は 200`).toBe(200)
      const html = await res.text()
      expect(html, `${path} の SSR の HTML に工事中の札が出る`).toContain('data-testid="under-construction-badge"')
      expect(html, `${path} の SSR の HTML に /pricing へのリンクが無い`).not.toMatch(/<a[^>]+href="\/pricing"/)
    }
    const html = await (await request.get('/', { headers: { Accept: 'text/html' } })).text()
    const ldTypes = [...html.matchAll(/<script[^>]*type="application\/ld\+json"[^>]*>([\s\S]*?)<\/script>/g)].map(
      (m) => (JSON.parse(m[1]!) as { '@type': string })['@type'],
    )
    expect(ldTypes, 'LP の JSON-LD は SoftwareApplication だけ（機能の一覧を構造化データに載せない）').toEqual(['SoftwareApplication'])
    const og = html.match(/<meta[^>]+property="og:description"[^>]+content="([^"]*)"/)?.[1]
    expect(og, 'og:description は閉鎖用の文（決済に触れない）').toBe('チーム管理のすべてをひとつに。メンバー管理・スケジュール・チャットまで。')
  })

  test('LP（英語）: 料金注記と FAQ の閉鎖文言で文間の空白が詰まらない', async ({ browser }) => {
    await withPage(
      browser,
      null,
      async ({ page }) => {
        await page.goto('/', { waitUntil: 'domcontentloaded' })
        await waitForNuxtReady(page)
        await expect(page.locator('html')).toHaveAttribute('lang', /^en/)
        const note = page.locator('#lp-features p').filter({ has: page.locator('i.pi-info-circle') })
        // innerText は描画どおり（inline-block の末尾空白が消えると「free.Paid」になる）
        await expect
          .poll(async () => (await note.innerText()).replace(/\s+/g, ' ').trim())
          .toBe('Core features are currently free. Paid plans are under construction.')
        const faq0 = page.locator('details').filter({ hasText: 'Is it free to use?' })
        await faq0.locator('summary').click()
        await expect(faq0.locator('p').first()).toHaveText(
          'Core features are currently free to use. Paid plans are under construction.',
        )
        await expect(page.locator('a[href="/pricing"]')).toHaveCount(0)
      },
      { locale: 'en' },
    )
  })

  for (const { kind, slug } of [
    { kind: 'teams' as const, slug: OWN_TEAM },
    { kind: 'organizations' as const, slug: ADMIN_ORG },
  ]) {
    test(`公開ページ /public/${kind}/${slug}: 200 で、公開イベントのタブ・FAQ 節・FAQPage JSON-LD が無い`, async ({ browser }) => {
      await withPage(browser, null, async (w) => {
        await expectPublicPageClosed(w, kind, slug)
      })
    })
  }
})

/**
 * ページの JSON-LD（script[type="application/ld+json"]）の中身。本文に加えて children 属性も読む。
 * useSeoPublicPage は unhead v1 の `children` で中身を渡しているが、unhead v2 では `children` が中身として扱われず
 * 属性のまま出力される（A4-2 の範囲外の既存の不具合）。本文だけを見ると FAQPage の有無を判定できないため両方を見る。
 */
async function ldJsonOf(page: Page): Promise<string> {
  const parts = await page
    .locator('script[type="application/ld+json"]')
    .evaluateAll((els) => els.map((e) => `${e.textContent ?? ''}\n${e.getAttribute('children') ?? ''}`))
  return parts.join('\n')
}

async function expectPublicPageClosed(w: Watched, kind: ScopeKind, slug: string): Promise<void> {
  const { page } = w
  const res = await page.goto(`/public/${kind}/${slug}`, { waitUntil: 'domcontentloaded' })
  expect(res?.status(), '公開ページは 200').toBe(200)
  await waitForNuxtReady(page)
  await expect(page.getByRole('tab', { name: '投稿' }), '公開ページ本体（投稿タブ）が描かれている').toBeVisible()
  await page.waitForLoadState('networkidle')
  await expect(page.getByRole('tab', { name: '行事' }), '公開イベント（行事）のタブを出さない').toHaveCount(0)
  await expect(page.getByTestId('public-faq-section'), 'FAQ 節を出さない').toHaveCount(0)
  expect(await ldJsonOf(page), 'FAQPage の JSON-LD を出さない').not.toContain('FAQPage')
  expect(w.closedApiCalls(), '公開 events・faqs をブラウザから要求しない').toEqual([])
  const links = await closedLinks(page)
  expect([...links.main, ...links.outside], '公開ページに閉鎖先へのリンクが無い').toEqual([])
}

test.describe('ログイン済み: 範囲内の画面に閉鎖先への導線が無く、閉鎖中に呼ばない API を呼ばない', () => {
  const cases: { viewer: Account; screens: Screen[] }[] = [
    {
      viewer: MEMBER,
      screens: [DASHBOARD, MY, SETTINGS, CALENDAR, HELP_QA, team(OWN_TEAM), team(OWN_TEAM, '/info')],
    },
    { viewer: ORG_MEMBER, screens: [MY, org(MEMBER_ORG), org(MEMBER_ORG, '/info')] },
    {
      viewer: ADMIN,
      screens: [
        team(OWN_TEAM),
        team(OWN_TEAM, '/info'),
        adminSettings('teams', OWN_TEAM),
        org(ADMIN_ORG),
        org(ADMIN_ORG, '/info'),
        adminSettings('organizations', ADMIN_ORG),
      ],
    },
    {
      viewer: OPERATOR,
      screens: [
        { path: '/system-admin', name: '運営コンソール', ready: h1('システム管理ダッシュボード') },
        { path: '/admin/dashboard', name: '管理ダッシュボード', ready: h1('管理者ダッシュボード') },
      ],
    },
    // 他テナント: 自チームと、所属しない他テナントのチーム・組織（フォローボタンが出うる立場）
    { viewer: OTHER, screens: [MY, team(OTHER_TEAM), team(OWN_TEAM), org(ADMIN_ORG)] },
  ]
  for (const { viewer, screens } of cases) {
    for (const screen of screens) {
      test(`${viewer.label} ${screen.path}`, async ({ browser }) => {
        await withPage(browser, viewer, async (w) => {
          await expectNoClosedLinks(w, screen)
        })
      })
    }
  }
})

test.describe('URL 直打ち: 閉鎖先は A4-1 の閉鎖表示（HTTP 404）', () => {
  const cases: { viewer: Account | null; paths: string[] }[] = [
    { viewer: null, paths: ['/pricing', `/teams/${OWN_TEAM}/supporters`] },
    { viewer: MEMBER, paths: ['/my/onboarding', `/teams/${OWN_TEAM}/supporters`, '/pricing'] },
    { viewer: ADMIN, paths: [`/teams/${OWN_TEAM}/supporters`, `/organizations/${ADMIN_ORG}/supporters`] },
    { viewer: OTHER, paths: [`/teams/${OWN_TEAM}/supporters`, '/my/onboarding'] },
  ]
  for (const { viewer, paths } of cases) {
    for (const path of paths) {
      test(`${viewer?.label ?? '未ログイン'} ${path}`, async ({ browser }) => {
        await withPage(browser, viewer, async ({ page }) => {
          const res = await page.goto(path, { waitUntil: 'domcontentloaded' })
          expect(res?.status(), `${path} の直打ちは HTTP 404`).toBe(404)
          await waitForHydration(page)
          await expect(page.getByTestId('error-page-feature-disabled')).toBeAttached()
          await expect(page.getByTestId('error-page-title')).toHaveText(CLOSED_TITLE)
          expect(new URL(page.url()).pathname, 'URL はそのまま（/login・/dashboard へ飛ばない）').toBe(path)
        })
      })
    }
  }
})

test.describe('URL 直打ち: /settings/seals は範囲内で開き、隣の範囲外の設定は閉鎖表示（陣 A4-5 Q1。AC-0d）', () => {
  test('前提: /settings/seals は閉鎖表に当たらず、/settings/ad-preferences は当たる', () => {
    expect(matchesExtendedScopeClosure('/settings/seals')).toBe(false)
    expect(matchesExtendedScopeClosure('/settings/ad-preferences')).toBe(true)
  })
  for (const viewer of [MEMBER, ADMIN, OTHER]) {
    test(`${viewer.label} /settings/seals は 200 でプレビューが出て、既定・押印履歴のタブが無い`, async ({ browser }) => {
      await withPage(browser, viewer, async ({ page }) => {
        const res = await page.goto('/settings/seals', { waitUntil: 'domcontentloaded' })
        expect(res?.status(), '/settings/seals の直打ちは HTTP 200').toBe(200)
        await waitForNuxtReady(page)
        await expect(page.getByTestId('seal-tab-preview')).toBeVisible({ timeout: 60_000 })
        await expect(page.getByTestId('seal-regenerate')).toBeVisible()
        await expect(page.getByTestId('error-page-feature-disabled')).toHaveCount(0)
        await expect(page.getByTestId('seal-tab-defaults')).toHaveCount(0)
        await expect(page.getByTestId('seal-tab-history')).toHaveCount(0)
      })
    })
    test(`${viewer.label} /settings/ad-preferences は閉鎖表示（HTTP 404）`, async ({ browser }) => {
      await withPage(browser, viewer, async ({ page }) => {
        const res = await page.goto('/settings/ad-preferences', { waitUntil: 'domcontentloaded' })
        expect(res?.status()).toBe(404)
        await waitForHydration(page)
        await expect(page.getByTestId('error-page-feature-disabled')).toBeAttached()
      })
    })
  }
  test('未ログイン /settings/seals は閉鎖表示でなくログインへ誘導される', async ({ browser }) => {
    await withPage(browser, null, async ({ page }) => {
      const res = await page.goto('/settings/seals', { waitUntil: 'domcontentloaded' })
      expect(res?.status(), '閉鎖表示（404）にならない').not.toBe(404)
      await waitForHydration(page)
      await expect.poll(() => new URL(page.url()).pathname, { timeout: 60_000 }).toBe('/login')
      await expect(page.getByTestId('error-page-feature-disabled')).toHaveCount(0)
    })
  })
})

/**
 * 範囲外の印鑑 API への要求か。印鑑・押印・運営の印鑑 API のうち、範囲内は一覧（GET .../seals）と
 * 再生成（POST .../seals/regenerate）の 2 本だけで、作成（POST .../seals）・既定・個別の取得/更新/削除・
 * 押印履歴・運営の一括操作はメソッドを問わず範囲外（モック巡回の isOutOfScopeSealCall と同じ判定）。
 */
function isOutOfScopeSealCall(method: string, path: string): boolean {
  const sealApi = /^\/api\/v1\/(users\/\d+\/(seals|stamps)(\/.*)?|admin\/seals(\/.*)?)$/
  if (!sealApi.test(path)) return false
  if (method === 'GET' && /^\/api\/v1\/users\/\d+\/seals$/.test(path)) return false
  if (method === 'POST' && /^\/api\/v1\/users\/\d+\/seals\/regenerate$/.test(path)) return false
  return true
}

/**
 * 一般メンバー（この実行の専用利用者）が画面で印鑑を再生成し、回覧板の受信文書を画面で自分の印鑑で押印する。
 * 押印した印鑑と、範囲外の印鑑 API の要求を返す。open は開放中（既定・押印履歴のタブが出る）か。
 */
async function stampOnScreen(
  browser: Browser,
  actor: RunActor,
  documentId: number,
  title: string,
  { open }: { open: boolean },
): Promise<{ stamped: Seal; outOfScopeCalls: string[] }> {
  let result: { stamped: Seal; outOfScopeCalls: string[] } | null = null
  await withPage(browser, actor, async ({ page }) => {
    const outOfScope: string[] = []
    page.on('request', (r) => {
      const { pathname } = new URL(r.url())
      if (isOutOfScopeSealCall(r.method(), pathname)) outOfScope.push(`${r.method()} ${pathname}`)
    })
    const before = new Set((await listSeals(page.context().request, actor.userId)).map((x) => x.sealId))

    // 印鑑設定: プレビューと再生成（開放中だけ既定・押印履歴のタブ）
    const res = await page.goto('/settings/seals', { waitUntil: 'domcontentloaded' })
    expect(res?.status(), '/settings/seals は HTTP 200').toBe(200)
    await waitForNuxtReady(page)
    await expect(page.getByTestId('seal-tab-preview')).toBeVisible({ timeout: 60_000 })
    await expect(page.getByTestId('seal-tab-defaults')).toHaveCount(open ? 1 : 0)
    await expect(page.getByTestId('seal-tab-history')).toHaveCount(open ? 1 : 0)
    const regenerated = page.waitForResponse(
      (r) => r.url().endsWith(`/api/v1/users/${actor.userId}/seals/regenerate`) && r.request().method() === 'POST',
    )
    await page.getByTestId('seal-regenerate').click()
    const regenerateRes = await regenerated
    expect(regenerateRes.status(), '画面からの再生成は 200').toBe(200)
    const seals = ((await regenerateRes.json()) as { data: Seal[] }).data
    expect(seals.length, '再生成で印鑑が 1 件以上できる').toBeGreaterThan(0)
    rememberCreatedSeals(actor, actor.userId, seals, before)
    await expect(page.locator('main svg').first(), '印鑑のプレビューが出る').toBeVisible()

    // 回覧板: 受信文書を開き、自分の印鑑を選んで押印する
    await page.goto(`/teams/${OWN_TEAM}/circulation`, { waitUntil: 'domcontentloaded' })
    await waitForNuxtReady(page)
    const item = page.getByTestId(`circulation-item-${documentId}`)
    await expect(item, `受信文書「${title}」が一覧に出る`).toBeVisible({ timeout: 60_000 })
    await item.click()
    await page.getByTestId('stamp-open').click()
    const target = seals[seals.length - 1]!
    const sealButton = page.getByTestId(`stamp-seal-${target.sealId}`)
    await expect(sealButton, '押印の候補に自分の印鑑が出る').toBeVisible()
    await expect(page.getByTestId('stamp-no-seal')).toHaveCount(0)
    await expect(page.locator('[data-testid^="stamp-seal-"]')).toHaveCount(seals.length)
    await sealButton.click()
    const stampRes = page.waitForResponse(
      (r) => r.url().endsWith(`/api/v1/circulations/${documentId}/stamp`) && r.request().method() === 'POST',
    )
    await page.getByTestId('stamp-submit').click()
    expect((await stampRes).status(), '画面からの押印は 200').toBe(200)
    await page.waitForLoadState('networkidle')
    result = { stamped: target, outOfScopeCalls: [...outOfScope] }
  })
  return result!
}

test.describe('印鑑・回覧板の押印（陣 A4-5 Q1。AC-3a・3c・3d・3e・3k・3l）', () => {
  // 各テストは単独で流せる（--grep）。必要な専用利用者・印鑑・回覧はテストの中で用意する。
  test('閉鎖中: 一般メンバーが /settings/seals で印鑑を再生成し、回覧板の受信文書に自分の印鑑で押印できる', async ({ browser }) => {
    const { member } = await runActorsOf(browser)
    const adminId = await withApi(browser, ADMIN, myUserId)
    const title = `CMP2347-A45 閉鎖中の押印 ${RUN}`
    const documentId = await createActiveCirculation(browser, title, [member.userId, adminId])

    const { stamped, outOfScopeCalls } = await stampOnScreen(browser, member, documentId, title, { open: false })
    expect(outOfScopeCalls, '閉鎖中は範囲外の印鑑 API（既定・押印履歴ほか）を要求しない').toEqual([])
    const row = (await recipientsOf(browser, documentId)).find((r) => r.userId === member.userId)
    expect(row?.status, '一般メンバーの受信者行が押印済みになる').toBe('STAMPED')
    expect(row?.sealId, '受信者行に自分の印鑑が入る').toBe(stamped.sealId)
    expect(row?.sealVariant, 'バリアントは印鑑の値').toBe(stamped.variant)
  })

  test('閉鎖中の認可（API 直叩き）: 本人は押印できる、他人・他テナントの印鑑 ID は同じ 400 で拒否、他人の印鑑 API は 403、未認証は 401', async ({
    browser,
    playwright,
  }) => {
    const { member, peer, outsider } = await runActorsOf(browser)
    const memberSeals = await ensureOwnSeals(browser, member)
    const peerSeals = await ensureOwnSeals(browser, peer)
    const outsiderSeals = await ensureOwnSeals(browser, outsider)
    const adminId = await withApi(browser, ADMIN, myUserId)
    const title = `CMP2347-A45 押印の認可 ${RUN}`
    const documentId = await createActiveCirculation(browser, title, [member.userId, adminId])
    const memberRow = async () => (await recipientsOf(browser, documentId)).find((r) => r.userId === member.userId)

    await withApi(browser, member, async (req) => {
      // 他人（同じチームのメンバー）・他テナントの利用者・存在しない ID の印鑑は、区別なく同じ 400 で拒否する
      for (const [label, sealId] of [
        ['他人（同じチームのメンバー）の印鑑', peerSeals[0]!.sealId],
        ['他テナントの利用者の印鑑', outsiderSeals[0]!.sealId],
        ['存在しない印鑑 ID', 2_000_000_000],
      ] as const) {
        const res = await req.post(`${API}/api/v1/circulations/${documentId}/stamp`, { data: { sealId, sealVariant: 'LAST_NAME' } })
        expect(res.status(), `${label}で押印すると 400`).toBe(400)
        expect(await errorCodeOf(res), `${label}: 存在を区別しない同じコード`).toBe('CIRCULATION_023')
        const row = await memberRow()
        expect(row?.status, `${label}: 受信者行は変わらない`).toBe('PENDING')
        expect(row?.sealId ?? null).toBeNull()
      }
      // 他人の利用者 ID で印鑑の一覧・再生成を呼ぶと 403（印鑑は作られない）
      for (const res of [
        await req.get(`${API}/api/v1/users/${peer.userId}/seals`),
        await req.post(`${API}/api/v1/users/${peer.userId}/seals/regenerate`),
      ]) {
        expect(res.status(), '他人の印鑑 API は 403').toBe(403)
        expect(await errorCodeOf(res)).toBe('COMMON_002')
      }
    })

    await withApi(browser, outsider, async (req) => {
      // 他テナントの利用者: 一般メンバーの印鑑 API は 403、受信者でない文書へ自分の印鑑で押印しても通らない
      for (const res of [
        await req.get(`${API}/api/v1/users/${member.userId}/seals`),
        await req.post(`${API}/api/v1/users/${member.userId}/seals/regenerate`),
      ]) {
        expect(res.status(), '他テナントの利用者から一般メンバーの印鑑 API は 403').toBe(403)
        expect(await errorCodeOf(res)).toBe('COMMON_002')
      }
      const res = await req.post(`${API}/api/v1/circulations/${documentId}/stamp`, {
        data: { sealId: outsiderSeals[0]!.sealId, sealVariant: outsiderSeals[0]!.variant },
      })
      // 自分の印鑑の確認を通ったあと、受信者でないため CirculationStampService.findRecipientOrThrow が RECIPIENT_NOT_FOUND（404）を返す
      expect(res.status(), '他テナントの利用者は受信者でない文書に押印できない（404）').toBe(404)
      expect(await errorCodeOf(res), '受信者でない押印は CIRCULATION_002（受信者なし）で拒否される').toBe('CIRCULATION_002')
    })
    expect((await memberRow())?.status, '他テナントの押印の試みで受信者行は変わらない').toBe('PENDING')
    expect((await withApi(browser, peer, (req) => listSeals(req, peer.userId))).length, '他人の再生成の試みで印鑑は増えない')
      .toBe(peerSeals.length)

    // 未認証は 401
    const anonymous = await playwright.request.newContext()
    try {
      expect((await anonymous.get(`${API}/api/v1/users/${member.userId}/seals`)).status(), '未認証の印鑑一覧は 401').toBe(401)
      expect((await anonymous.post(`${API}/api/v1/users/${member.userId}/seals/regenerate`)).status(), '未認証の再生成は 401').toBe(401)
    } finally {
      await anonymous.dispose()
    }

    // 本人: 自分の印鑑なら通り、受信者行に入る（クライアントが送ったバリアントでなく印鑑の値が入る）
    const own = memberSeals[0]!
    const wrongVariant = own.variant === 'LAST_NAME' ? 'FIRST_NAME' : 'LAST_NAME'
    await withApi(browser, member, async (req) => {
      const res = await req.post(`${API}/api/v1/circulations/${documentId}/stamp`, { data: { sealId: own.sealId, sealVariant: wrongVariant } })
      expect(res.status(), '本人の印鑑での押印は 200').toBe(200)
    })
    const row = await memberRow()
    expect(row?.status).toBe('STAMPED')
    expect(row?.sealId).toBe(own.sealId)
    expect(row?.sealVariant, 'バリアントは印鑑の値（クライアントの値を使わない）').toBe(own.variant)
  })

  test('対照（開放中）: 同じ流れで再生成・押印でき、印鑑設定には既定・押印履歴のタブも出る', async ({ browser, request }) => {
    const { member } = await runActorsOf(browser)
    await setClosure(browser, request, true)
    try {
      const adminId = await withApi(browser, ADMIN, myUserId)
      const title = `CMP2347-A45 開放中の押印 ${RUN}`
      const documentId = await createActiveCirculation(browser, title, [member.userId, adminId])
      const { stamped } = await stampOnScreen(browser, member, documentId, title, { open: true })
      const row = (await recipientsOf(browser, documentId)).find((r) => r.userId === member.userId)
      expect(row?.status).toBe('STAMPED')
      expect(row?.sealId).toBe(stamped.sealId)
    } finally {
      await setClosure(browser, request, false)
    }
  })
})

test.describe('対照: 閉鎖キーを開くと導線・公開 FAQ・公開イベントが出て、閉じ直すとデータがあっても出ない', () => {
  test('開放中: 同じ画面に閉鎖先への導線が出て、該当 API を呼ぶ', async ({ browser, request }) => {
    await setClosure(browser, request, true)
    // 前提データ: 公開 FAQ と公開設定（開始前の値を覚えて終了時に戻す）
    await withApi(browser, ADMIN, async (req) => {
      for (const { kind, slug } of FAQ_TARGETS) {
        const key = `${kind}/${slug}`
        const faq = await getFaqEditor(req, kind, slug)
        originalFaqs.set(key, faq)
        await putFaq(req, kind, slug, {
          fixedQuestions: faq.fixedQuestions,
          customFaqs: [...faq.customFaqs, { id: null, questionText: FAQ_QUESTION, answer: FAQ_ANSWER, displayOrder: faq.customFaqs.length + 1 }],
        })
        originalPublicSettings.set(key, await getPublicSettings(req, kind, slug))
        await patchPublicSettings(req, kind, slug, { timelinePostsPublic: true, publicEventsEnabled: true })
      }
    })

    // LP: 範囲外チップ・用途・料金 CTA が押せる形で出て、工事中の札が 0
    await withPage(browser, null, async ({ page }) => {
      await page.goto('/', { waitUntil: 'domcontentloaded' })
      await waitForNuxtReady(page)
      await expect(page.locator('#lp-features button').filter({ hasText: 'シフト管理' })).toHaveCount(1)
      await expect(page.locator('#lp-features button').filter({ hasText: '予約管理' })).toHaveCount(1)
      await expect(page.locator('#lp-usecases button').filter({ hasText: '整骨院' })).toHaveCount(1)
      await expect(page.locator('a[href="/pricing"]').first()).toBeAttached()
      await expect(page.locator('[data-testid="under-construction-badge"]')).toHaveCount(0)
    })
    // /product・/use-cases/school も開放中は札 0 件。/product は 8 件すべてリンクで、料金節に /pricing へのリンク（AC-8l・8i の対照）
    await withPage(browser, null, async ({ page }) => {
      await page.goto('/product', { waitUntil: 'domcontentloaded' })
      await waitForNuxtReady(page)
      await expect(page.getByTestId('product-feature-card')).toHaveCount(8)
      await expect(page.locator('a[data-testid="product-feature-card"]')).toHaveCount(8)
      await expect(page.getByTestId('product-pricing-section').locator('a[href="/pricing"]')).toHaveCount(1)
      await expect(page.locator('[data-testid="under-construction-badge"]')).toHaveCount(0)
      await page.goto('/use-cases/school', { waitUntil: 'domcontentloaded' })
      await waitForNuxtReady(page)
      await expect(page.getByTestId('lp-usecase-chip').first()).toBeVisible()
      await expect(page.locator('[data-testid="under-construction-badge"]')).toHaveCount(0)
    })

    // 公開ページ: イベントのタブ・FAQ 節・FAQPage JSON-LD が出て、公開 events・faqs を要求しうる
    for (const { kind, slug } of FAQ_TARGETS) {
      await withPage(browser, null, async ({ page }) => {
        const res = await page.goto(`/public/${kind}/${slug}`, { waitUntil: 'domcontentloaded' })
        expect(res?.status()).toBe(200)
        await waitForNuxtReady(page)
        // 行事タブの対照は組織だけで取る。公開チームの応答（GET /api/v1/public/teams/{slug}）は timelinePostsPublic を
        // 返さない（BE の PublicTeamResponse に項目が無い。A4-2 の範囲外の既存の不具合）ため、公開チームページの行事タブは
        // 閉鎖キーにかかわらず出ない。閉鎖中に出ないこと自体は expectPublicPageClosed がチームでも確かめる。
        if (kind === 'organizations') {
          await expect(page.getByRole('tab', { name: '行事' }), `開放中は /public/${kind}/${slug} に行事のタブ`).toBeVisible()
        }
        await expect(page.getByTestId('public-faq-section')).toContainText(FAQ_QUESTION)
        expect(await ldJsonOf(page), `開放中は /public/${kind}/${slug} に FAQPage の JSON-LD`).toContain('FAQPage')
      })
    }

    // 一般メンバーのマイページ: 閉鎖先（/my/... のカード）へのリンクが出て、オンボーディング進捗を取りに行く
    await withPage(browser, MEMBER, async (w) => {
      await w.page.goto('/my', { waitUntil: 'domcontentloaded' })
      await waitForNuxtReady(w.page)
      await expect(h1('マイページ')(w.page)).toBeVisible()
      await w.page.waitForLoadState('networkidle')
      expect((await closedLinks(w.page)).main.length, '開放中は /my に閉鎖先へのリンクが出る').toBeGreaterThan(0)
      expect(w.closedApiCalls().some((c) => c.startsWith('onboarding/progresses/me'))).toBe(true)
    })

    // チーム管理者のチーム画面: サポーターのタブが出る
    await withPage(browser, ADMIN, async ({ page }) => {
      await page.goto(`/teams/${OWN_TEAM}`, { waitUntil: 'domcontentloaded' })
      await waitForNuxtReady(page)
      await expect(mainLink(`/teams/${OWN_TEAM}/members`)(page)).toBeVisible()
      await page.waitForLoadState('networkidle')
      await expect(page.locator(`a[href="/teams/${OWN_TEAM}/supporters"]`).first(), '開放中はサポーターのタブ').toBeAttached()
    })

    // 他テナントのメンバーが所属しないチームを見る: フォロー系の表示が出て、follow/status を取りに行く
    await withPage(browser, OTHER, async (w) => {
      await w.page.goto(`/teams/${OWN_TEAM}`, { waitUntil: 'domcontentloaded' })
      await waitForNuxtReady(w.page)
      await expect(mainLink(`/teams/${OWN_TEAM}/members`)(w.page)).toBeVisible()
      await w.page.waitForLoadState('networkidle')
      expect(w.closedApiCalls().some((c) => c.startsWith('follow/status'))).toBe(true)
      await expect(w.page.locator('[data-testid^="follow-"]').first(), '開放中はフォロー系の表示').toBeVisible()
    })
  })

  test('閉じ直す: 公開 FAQ・公開設定があっても公開ページにイベントのタブ・FAQ が出ず、取りに行かない', async ({
    browser,
    request,
  }) => {
    await setClosure(browser, request, false)
    for (const { kind, slug } of FAQ_TARGETS) {
      await withPage(browser, null, async (w) => {
        await expectPublicPageClosed(w, kind, slug)
      })
    }
    // ログイン済み（他テナント）の閲覧でも同じ
    await withPage(browser, OTHER, async (w) => {
      await expectPublicPageClosed(w, 'teams', OWN_TEAM)
    })
  })
})
