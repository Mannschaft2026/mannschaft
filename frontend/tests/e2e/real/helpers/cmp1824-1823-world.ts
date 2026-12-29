/**
 * CMP-261216-1824（利用者の地域コード）/ CMP-261216-1823（広告の年齢除外）実機 E2E の共通部品。
 *
 * 前提: 検証専用の BE・FE・MySQL（application-ci.yml のテスト用固定鍵で起動したもの）。
 * - 接続先は環境変数から取る（8080 等に固定しない）: BASE_URL / API_BASE_URL / E2E_DB_PORT / BE_LOG_PATH
 * - DB は前提データ作成・照合・後始末だけに使う。対象操作は画面で行う。
 * - 暗号鍵・HMAC 鍵は backend/src/main/resources/application-ci.yml のテスト専用固定値（seed-e2e-data.js と同じ）。
 *   本番・共有環境の鍵ではない。鍵が違う BE に向けると照合で必ず失敗する。
 */
import { createHash, createDecipheriv, createHmac, randomBytes } from 'node:crypto'
import { createRequire } from 'node:module'
import { readFileSync, statSync } from 'node:fs'
import { expect, request as pwRequest, type Page } from '@playwright/test'

const setupRequire = createRequire(new URL('../../../../../backend/scripts/seed-e2e-data.js', import.meta.url))

/** application-ci.yml のテスト専用固定値（seed-e2e-data.js の F18_ENCRYPTION_KEY_BASE64 と同じ）。 */
const CI_ENCRYPTION_KEY = Buffer.from('pE8ozQmki8gdQ1nCFC86zcK1SSNJuVRLd7uhdpO4ihc=', 'base64')
/** application-ci.yml の mannschaft.encryption.hmac-key（テスト専用固定値）。 */
const CI_HMAC_KEY = Buffer.from('Y2ktaG1hYy1naXRodWItYWN0aW9ucy1rZXktZml4ZWQ=', 'base64')

export const PASSWORD = 'TestPass2026!'
export const PRIVACY_POLICY_VERSION = '1.1.2'

export function env(name: string): string {
  const v = process.env[name]
  if (!v) throw new Error(`環境変数 ${name} を設定すること（検証用 BE/FE/DB の組）`)
  return v
}
export const API = () => `${env('API_BASE_URL')}/api/v1`

/** 地域コードのブラインドインデックス（EncryptionService#hmac と同じ式）。 */
export function regionHash(code: string): string {
  return createHmac('sha256', CI_HMAC_KEY).update(code, 'utf8').digest('hex')
}

/** EncryptionService#encrypt の出力（Base64(IV12 || 暗号文 || tag16)）を復号する。 */
export function decrypt(value: Buffer | string | null): string | null {
  if (value === null) return null
  let b = Buffer.isBuffer(value) ? value : Buffer.from(value, 'utf8')
  const s = b.toString('utf8')
  if (/^[A-Za-z0-9+/=]+$/.test(s)) b = Buffer.from(s, 'base64')
  const d = createDecipheriv('aes-256-gcm', CI_ENCRYPTION_KEY, b.subarray(0, 12))
  d.setAuthTag(b.subarray(b.length - 16))
  return Buffer.concat([d.update(b.subarray(12, b.length - 16)), d.final()]).toString('utf8')
}

type Row = Record<string, unknown>
export type Db = {
  execute(sql: string, params?: unknown[]): Promise<[Row[] & { affectedRows?: number }, unknown]>
  end(): Promise<void>
}

/** 先頭行（無ければ失敗）。 */
export function first(rows: Row[], what: string): Row {
  const r = rows[0]
  if (!r) throw new Error(`${what} が見つからない`)
  return r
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

export type RegionRow = {
  prefHash: string | null
  cityHash: string | null
  prefCode: string | null
  cityCode: string | null
}

export async function regionOf(db: Db, userId: number): Promise<RegionRow> {
  const [rows] = await db.execute(
    'SELECT prefecture_code_hash, city_code_hash, prefecture_code, city_code FROM users WHERE id = ?',
    [userId],
  )
  const r = first(rows, `users.id=${userId}`)
  return {
    prefHash: (r.prefecture_code_hash as string | null) ?? null,
    cityHash: (r.city_code_hash as string | null) ?? null,
    prefCode: decrypt((r.prefecture_code as string | null) ?? null),
    cityCode: decrypt((r.city_code as string | null) ?? null),
  }
}

/** 地域コードは AFTER_COMMIT で書かれるため、期待値になるまで待つ。 */
export async function expectRegion(
  db: Db,
  userId: number,
  expected: { pref: string | null; city: string | null },
  message: string,
): Promise<void> {
  await expect
    .poll(async () => {
      const r = await regionOf(db, userId)
      return { pref: r.prefCode, city: r.cityCode, prefHash: r.prefHash, cityHash: r.cityHash }
    }, { message, timeout: 20_000 })
    .toEqual({
      pref: expected.pref,
      city: expected.city,
      prefHash: expected.pref === null ? null : regionHash(expected.pref),
      cityHash: expected.city === null ? null : regionHash(expected.city),
    })
}

export type Mail = { verifyUrl: string; body: string; subject: string }

/** email_outbox の最新メール（復号済み JSON）。確認メール・保護者同意・エクスポート完了の受信を模す。 */
export async function latestMail(db: Db, userId: number, kind: string): Promise<Mail> {
  let found: Mail | null = null
  await expect
    .poll(async () => {
      const [rows] = await db.execute(
        'SELECT payload_json FROM email_outbox WHERE user_id = ? AND template_kind = ? ORDER BY created_at DESC LIMIT 1',
        [userId, kind],
      )
      if (rows.length === 0) return false
      found = JSON.parse(decrypt(first(rows, kind).payload_json as Buffer) as string)
      return true
    }, { message: `${kind} メールが outbox に入る`, timeout: 20_000 })
    .toBe(true)
  return found as unknown as Mail
}

export async function userIdByDisplayName(db: Db, displayName: string): Promise<number> {
  const [rows] = await db.execute('SELECT id FROM users WHERE BINARY display_name = ?', [displayName])
  expect(rows.length, `表示名 ${displayName} の利用者が一意に存在する`).toBe(1)
  return Number(first(rows, displayName).id)
}

export type Persona = { id: number; email: string; displayName: string; token?: string }

export function runTag(): string {
  return `${Date.now().toString(36)}${randomBytes(2).toString('hex')}`
}

export type HttpResult = { status: number; body: string; json: () => { data?: Record<string, unknown> } & Record<string, unknown> }

/**
 * 前提データ・後始末用の API 呼び出し。認証は Bearer だけで行い、毎回 Cookie を持たない新しいコンテキストで送る
 * （ログイン応答の Cookie が溜まると、以後の認証系 POST が CSRF 検査で 403 になるため）。
 */
export async function http(
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE',
  path: string,
  opts: { data?: unknown; token?: string } = {},
): Promise<HttpResult> {
  const ctx = await pwRequest.newContext()
  try {
    const res = await ctx.fetch(path.startsWith('http') ? path : `${API()}${path}`, {
      method,
      data: opts.data,
      headers: opts.token ? { Authorization: `Bearer ${opts.token}` } : {},
    })
    const body = await res.text()
    return { status: res.status(), body, json: () => JSON.parse(body) }
  } finally {
    await ctx.dispose()
  }
}

/** バイナリ取得（エクスポート zip の署名付き URL）。 */
export async function download(url: string): Promise<Buffer> {
  const ctx = await pwRequest.newContext()
  try {
    const res = await ctx.get(url)
    expect(res.status(), `ダウンロード ${url}`).toBe(200)
    return await res.body()
  } finally {
    await ctx.dispose()
  }
}

async function post(path: string, data: unknown, token?: string) {
  return http('POST', path, { data, token })
}

export async function apiLogin(email: string): Promise<string> {
  const res = await post('/auth/login', { email, password: PASSWORD })
  expect(res.status, `ログイン ${email}: ${res.body}`).toBe(200)
  return String(res.json().data?.accessToken)
}

type PersonaSpec = { key: string; birth: string; postal: string; locale?: string; guardian?: Persona }

async function statusOf(db: Db, displayName: string): Promise<{ id: number; status: string } | null> {
  const [rows] = await db.execute(
    'SELECT id, status FROM users WHERE BINARY display_name = ? AND deleted_at IS NULL',
    [displayName],
  )
  expect(rows.length, `${displayName} は高々1人`).toBeLessThanOrEqual(1)
  const r = rows[0]
  return r ? { id: Number(r.id), status: String(r.status) } : null
}

/**
 * 固定名の検証利用者を、無ければ実 API で作る（登録 → 確認メールのトークンで認証 →（18歳未満なら）保護者同意）。
 * 登録 API は接続元 IP ごとに 1 時間 10 件の制限があるため毎回作り直さず再利用し、途中で止まった状態からも再開する。
 * 前提値への巻き戻しは resetProfile。
 */
export async function ensureUser(db: Db, p: PersonaSpec): Promise<Persona> {
  const displayName = `v18e2e${p.key}`
  const email = `v18e2e-${p.key}@test.mannschaft.local`
  let cur = await statusOf(db, displayName)
  if (!cur) {
    const res = await post('/auth/register', {
      email, password: PASSWORD, lastName: '実機', firstName: p.key, nickname: displayName,
      postalCode: p.postal, locale: p.locale ?? 'ja', timezone: 'Asia/Tokyo', birth_date: p.birth,
      privacyPolicyAccepted: true, privacyPolicyVersion: PRIVACY_POLICY_VERSION,
    })
    expect(res.status, `登録 ${email}: ${res.body}`).toBe(201)
    cur = await statusOf(db, displayName)
  }
  if (cur?.status === 'PENDING_VERIFICATION') {
    const mail = await latestMail(db, cur.id, 'VERIFICATION')
    const v = await post('/auth/verify-email', { token: new URL(mail.verifyUrl).searchParams.get('token') })
    expect(v.status, `メール認証: ${v.body}`).toBe(200)
    cur = await statusOf(db, displayName)
  }
  if (cur?.status === 'PENDING_PARENTAL_CONSENT') {
    expect(p.guardian, `${displayName} は18歳未満なので保護者を指定する`).toBeTruthy()
    const guardian = p.guardian as Persona
    const childToken = await apiLogin(email)
    const inv = await post('/parental-consent/invitations', { parentEmail: guardian.email }, childToken)
    // 途中で止まった実行の再開では招待が送信済み（AUTH_068）。そのときは届いている同意メールを使う
    const alreadySent = inv.status === 400 && inv.body.includes('AUTH_068')
    expect(inv.status === 200 || alreadySent, `保護者招待: ${inv.body}`).toBe(true)
    const consentMail = await latestMail(db, guardian.id, 'PARENTAL_CONSENT_INVITATION')
    const consentToken = /token=([A-Za-z0-9_-]+)/.exec(consentMail.body)?.[1]
    expect(consentToken, '同意メールにトークンがある').toBeTruthy()
    const ap = await post('/parental-consent/approve', { token: consentToken }, await apiLogin(guardian.email))
    expect(ap.status, `保護者同意: ${ap.body}`).toBe(200)
    cur = await statusOf(db, displayName)
  }
  expect(cur?.status, `${email} が ACTIVE`).toBe('ACTIVE')
  return { id: (cur as { id: number }).id, email, displayName }
}

/** 前提値へ巻き戻す（本人の API。対象操作ではない）。国は JP に戻し、郵便番号を入れ直して地域コードを再導出させる。 */
export async function resetProfile(
    persona: Persona,
  postal: string,
): Promise<void> {
  const token = await apiLogin(persona.email)
  const res = await http('PUT', '/users/me', {
    token,
    data: { nickname: persona.displayName, countryCode: 'JP', locale: 'ja', timezone: 'Asia/Tokyo', postalCode: postal },
  })
  expect(res.status, `前提値へ戻す ${persona.displayName}: ${res.body}`).toBe(200)
}

/** 年齢不明（birth_date・birth_year 未登録の移行期アカウント）を、検証利用者1人だけで再現する。 */
export async function makeAgeUnknown(db: Db, persona: Persona): Promise<void> {
  await db.execute(
    'UPDATE users SET birth_date = NULL, birth_year = NULL WHERE id = ? AND BINARY display_name = ?',
    [persona.id, persona.displayName],
  )
  const [rows] = await db.execute('SELECT birth_date, birth_year FROM users WHERE id = ?', [persona.id])
  expect(first(rows, persona.displayName)).toEqual({ birth_date: null, birth_year: null })
}

/** JST の今日（yyyymmdd）。1日1回の制限がある操作（データエクスポート）用の利用者の鍵に使う。 */
export function jstDay(): string {
  return new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Tokyo' }).format(new Date()).replaceAll('-', '')
}

/** 18歳以上と確定した利用者か（AdAgeEligibilityService と同じく本人 TZ の暦日、未登録は不適格）。 */
function isEligibleAdult(birthDate: string | null, today: string): boolean {
  if (!birthDate) return false
  const [y = 0, m = 0, d = 0] = birthDate.split('-').map(Number)
  const [ty = 0, tm = 0, td = 0] = today.split('-').map(Number)
  let age = ty - y
  if (tm < m || (tm === m && td < d)) age--
  return age >= 18
}

/** セグメントのハッシュ群に当たる ACTIVE 利用者を数え、年齢除外前後の期待値を返す（UserRepository の検索条件と同じ）。 */
export async function expectedAudience(
  db: Db,
  column: 'prefecture_code_hash' | 'city_code_hash',
  codes: string[],
): Promise<{ matched: number; eligible: number; ids: number[]; eligibleIds: number[] }> {
  const hashes = codes.map(regionHash)
  const [rows] = await db.execute(
    `SELECT id, birth_date FROM users WHERE ${column} IN (${hashes.map(() => '?').join(',')}) AND deleted_at IS NULL AND status = 'ACTIVE'`,
    hashes,
  )
  const today = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Tokyo' }).format(new Date())
  const ids = rows.map((r) => Number(r.id))
  const eligibleIds = rows
    .filter((r) => isEligibleAdult(decrypt((r.birth_date as string | null) ?? null), today))
    .map((r) => Number(r.id))
  return { matched: ids.length, eligible: eligibleIds.length, ids, eligibleIds }
}

/** BE ログの現在位置（このあと出た行だけを読むための印）。 */
export function logMark(): number {
  return statSync(env('BE_LOG_PATH')).size
}

/** AdAudienceResolver の「resolve 最終結果」行（年齢除外前 matchedCount / 除外後 resultCount）を読む。 */
export async function resolveResultFromLog(
  campaignId: string,
  since: number,
): Promise<{ matchedCount: number; resultCount: number }> {
  let result: { matchedCount: number; resultCount: number } | null = null
  await expect
    .poll(() => {
      const buf = readFileSync(env('BE_LOG_PATH'))
      const text = buf.subarray(since).toString('utf8')
      const re = new RegExp(`resolve 最終結果: campaignId=${campaignId}, matchedCount=(\\d+), resultCount=(\\d+)`, 'g')
      let m: RegExpExecArray | null
      let last: RegExpExecArray | null = null
      while ((m = re.exec(text)) !== null) last = m
      if (!last) return false
      result = { matchedCount: Number(last[1]), resultCount: Number(last[2]) }
      return true
    }, { message: `BE ログに campaignId=${campaignId} の resolve 最終結果が出る`, timeout: 20_000 })
    .toBe(true)
  return result as unknown as { matchedCount: number; resultCount: number }
}

/** PrimeVue Select の開いた一覧から、表示文字列が一致する選択肢を選ぶ（aria-label は内部値のことがあるため表示文字列で選ぶ）。 */
export async function pickOption(page: Page, text: string): Promise<void> {
  const escaped = text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  await page.getByRole('option').filter({ hasText: new RegExp(`^\\s*${escaped}\\s*$`) }).first().click()
}

/** label の直後の入力要素（PrimeVue の InputText / InputNumber / Select を含む）。 */
export function fieldAfterLabel(page: Page, scope: ReturnType<Page['locator']> | Page, label: string) {
  return scope.locator('label', { hasText: label }).first().locator('xpath=following-sibling::*[1]')
}

export function sha256(s: string): string {
  return createHash('sha256').update(s).digest('hex')
}

/** 実機の Chrome（Playwright 同梱ブラウザが取得できない環境向け）。未設定なら config の既定ブラウザ。 */
export function chromeLaunchOptions() {
  return {
    executablePath: process.env.PLAYWRIGHT_CHROME || undefined,
    args: ['--host-resolver-rules=MAP localhost 127.0.0.1', '--no-sandbox'],
  }
}

export type SegmentInput = { type: '市区町村' | '都道府県'; codes: string }

/**
 * 広告主がメッセージ型キャンペーンの作成ウィザードを画面で進め、オーディエンス段の「次へ」で DRAFT 保存＋推定リーチ取得、
 * 「下書きとして作成」で詳細へ遷移するまでを踏む。戻り値は詳細 URL から取ったキャンペーン ID と、推定リーチ直前のログ位置。
 */
export async function createMessagingDraftViaWizard(
  page: Page,
  teamSlug: string,
  name: string,
  segment: SegmentInput,
): Promise<{ campaignId: string; mark: number; rangeLabel: string }> {
  await page.goto(`/teams/${teamSlug}/advertiser/messaging-campaigns/new`)
  const card = page.locator('main')
  await expect(page.getByRole('heading', { name: 'キャンペーンを作成' })).toBeVisible({ timeout: 30_000 })
  await fieldAfterLabel(page, card, 'キャンペーン名').fill(name)
  await fieldAfterLabel(page, card, '配信開始時刻').fill('2027-03-01T09:00')
  await fieldAfterLabel(page, card, '配信終了時刻').fill('2027-03-10T09:00')
  await page.getByRole('button', { name: '次へ' }).click()

  // 配信チャネル: お知らせ（ANNOUNCEMENT・ja 既定）に本文を入れて追加
  await fieldAfterLabel(page, card, '本文（Markdown）').fill(`${name} の本文`)
  await page.getByRole('button', { name: 'チャネルを追加' }).click()
  await expect(card.getByText(`${name} の本文`)).toBeVisible()
  await page.getByRole('button', { name: '次へ' }).click()

  // オーディエンス: セグメント種別を選び、コードを入れて追加
  await fieldAfterLabel(page, card, 'セグメント種別を選択').click()
  await pickOption(page, segment.type)
  const codeLabel = segment.type === '市区町村' ? '市区町村コード（カンマ区切り）' : '都道府県コード（カンマ区切り）'
  await fieldAfterLabel(page, card, codeLabel).fill(segment.codes)
  await page.getByRole('button', { name: 'セグメントを追加' }).click()
  await expect(card.getByText(segment.codes)).toBeVisible()

  const mark = logMark()
  await page.getByRole('button', { name: '次へ' }).click()
  // プレビュー段: 推定リーチのレンジが画面に出る
  await expect(card.getByText('推定リーチ数（レンジ）')).toBeVisible({ timeout: 30_000 })
  const rangeLabel = (await card.getByText('推定リーチ数（レンジ）').locator('xpath=following-sibling::*[1]').innerText()).trim()

  await page.getByRole('button', { name: '下書きとして作成' }).click()
  await page.waitForURL(/\/messaging-campaigns\/[0-9a-f-]{36}$/, { timeout: 30_000 })
  const campaignId = /\/messaging-campaigns\/([0-9a-f-]{36})$/.exec(page.url())?.[1] ?? ''
  expect(campaignId, '詳細 URL にキャンペーン ID').not.toBe('')
  await expect(page.getByRole('heading', { name })).toBeVisible({ timeout: 30_000 })
  return { campaignId, mark, rangeLabel }
}
