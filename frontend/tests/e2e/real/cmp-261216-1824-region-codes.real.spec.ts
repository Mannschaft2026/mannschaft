/**
 * CMP-261216-1824 利用者の都道府県・市区町村コード（PR #6236）— 実機 E2E（実 BE・実 FE・実 DB、モックなし）。
 *
 * 対象 AC（.claude/campaigns/2026-12-23-user-region-codes.md）:
 *   AC-1 登録時に両コード・両 hash が保存される / AC-2 郵便番号変更で更新（郵便番号を保持したまま別項目を更新しても保たれる）
 *   AC-3 国を海外へ変えると4列空 / AC-4 郵便番号の消去（JP では画面で必須のため消去できないことを確認）
 *   AC-5 マスタ未収録は4列空 / AC-6 同一県内で複数市区町村は県のみ
 *   AC-7 政令市の区の利用者が区コード・市コードどちらの REGION_CITY でも当たる / AC-8 REGION_PREFECTURE・REGION_CITY が実データで対象者を返す
 *   AC-12 未成年は地域コードがあっても対象者に入らない / AC-13 本人データエクスポートに地域コードが入る
 *   プライバシーポリシー第4条の「市区町村」（6言語）
 *   ロール横断: 広告主（権限あり）/ 同チームの一般会員（権限なし）/ 他テナントの広告主・部外者（直打ち）
 *
 * 画面で踏めない AC（AC-9 バックフィル・AC-10 書き込み失敗・AC-11 退会・AC-14 マスタ再取り込み・AC-15 クエリ数）は IT で検証済み。
 * 郵便番号マスタは fixture（backend/src/test/resources/postal/cmp1824/ken_all_v1.csv）と手入れ行（1800004→13203、
 * 合成 1009999→13101/13104）。KEN_ALL の本物は検証環境から取得できない。
 *
 * 推定リーチは100人未満を一律のレンジで表示するため、対象操作（ウィザードでの指定と推定リーチ取得）は画面で踏み、
 * 人数の照合は BE ログ「resolve 最終結果 matchedCount / resultCount」と DB（期待値の算出）で行う。
 *
 * 実行（接続先はすべて環境変数。8080/3000 に固定しない）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> E2E_DB_PORT=<MySQL> BE_LOG_PATH=<BE のログ> \
 *   PLAYWRIGHT_CHROME=/usr/bin/google-chrome npx playwright test --config=playwright-real.config.ts --no-deps \
 *     tests/e2e/real/cmp-261216-1824-region-codes.real.spec.ts --reporter=list
 * 前提: FEATURE_EXTENDED_SCOPE_ENABLED を開け、e2e-admin がチーム fc-u-18 の広告主（ACTIVE）であること（beforeAll で確認・準備する）。
 */
import { execFileSync } from 'node:child_process'
import { mkdirSync, writeFileSync } from 'node:fs'
import { test, expect, type Page, type Response } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'
import {
  PASSWORD, apiLogin, download, http, chromeLaunchOptions, createMessagingDraftViaWizard, env, expectRegion, expectedAudience,
  fieldAfterLabel, latestMail, ensureUser, first, jstDay, pickOption, makeAgeUnknown, openDb, resetProfile, regionOf, resolveResultFromLog, runTag,
  userIdByDisplayName, type Db, type Persona,
} from './helpers/cmp1824-1823-world'

test.use({ storageState: { cookies: [], origins: [] }, launchOptions: chromeLaunchOptions() })
test.describe.configure({ mode: 'serial' })

const TEAM = 'fc-u-18'
const ADVERTISER = 'e2e-admin@test.mannschaft.local'
const MEMBER = 'e2e-user@test.mannschaft.local' // fc-u-18 の一般 MEMBER（広告主権限なし）
const OUTSIDER = 'e2e-outsider@test.mannschaft.local'
// 証跡（スクリーンショット・観測 JSON・エクスポート zip）の出力先。Playwright は実行ごとに test-results を消すため外に出せる
const SHOTS = `${process.env.E2E_EVIDENCE_DIR ?? 'test-results'}/cmp-261216-1824`

let db: Db
const tag = runTag()
let A: Persona // 成人・横浜市鶴見区（設定変更・エクスポート）
let W: Persona // 成人・横浜市中区（市コード指定でのみ当たる）
let M: Persona // 17歳・鶴見区（保護者 A）
let U: Persona // 年齢不明・鶴見区
let X: Persona // 成人・武蔵野市（データエクスポート。1日1回の制限があるため日ごとの利用者）
let other: Persona // 他テナントの広告主（成人・武蔵野市）
let otherTeamSlug: string
const createdCampaigns: string[] = []

async function login(page: Page, email: string) {
  await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: env('API_BASE_URL') })
}

function shot(page: Page, name: string) {
  mkdirSync(SHOTS, { recursive: true })
  return page.screenshot({ path: `${SHOTS}/${name}.png`, fullPage: true })
}

function profileSaveButton(page: Page) {
  // プロフィール節（郵便番号欄を含む SectionCard）の保存ボタン
  return page.locator('section, div').filter({ has: page.locator('[data-testid="profile-postal-code"]') })
    .filter({ has: page.getByRole('button', { name: '保存' }) }).last().getByRole('button', { name: '保存' }).first()
}

async function saveProfile(page: Page) {
  const done = page.waitForResponse((r) => r.url().endsWith('/api/v1/users/me') && r.request().method() !== 'GET')
  await profileSaveButton(page).click()
  const res = await done
  expect(res.status(), 'プロフィール保存が成功').toBeLessThan(300)
  await expect(page.getByText('プロフィールを更新しました').first()).toBeVisible()
}

async function openAccount(page: Page) {
  await page.goto('/settings/account')
  await waitForHydration(page)
  await expect(page.locator('[data-testid="profile-postal-code"]')).toBeVisible({ timeout: 30_000 })
}

test.beforeAll(async () => {
  test.setTimeout(180_000)
  db = await openDb()
  // 閉鎖キー（先行リリース範囲外）を開ける。運営 API で前提を整えるだけ
  const op = await apiLogin('e2e-operator@test.mannschaft.local')
  const flag = await http('PUT', '/system-admin/feature-flags/FEATURE_EXTENDED_SCOPE_ENABLED', { token: op, data: { isEnabled: true } })
  expect(flag.status, flag.body).toBe(200)
  const adv = await apiLogin(ADVERTISER)
  const acc = await http('GET', `/teams/${TEAM}/advertiser/account`, { token: adv })
  if (acc.status !== 200 || acc.json().data?.status !== 'ACTIVE') {
    throw new Error('e2e-admin を fc-u-18 の広告主（ACTIVE）にしてから実行すること')
  }

  // 検証利用者（固定名で再利用。無ければ実 API で登録→メール認証→保護者同意まで作る）
  A = await ensureUser(db, { key: 'a', birth: '1990-05-01', postal: '2300051' })
  W = await ensureUser(db, { key: 'w', birth: '1987-04-04', postal: '2310023' })
  M = await ensureUser(db, { key: 'm', birth: '2009-06-01', postal: '2300051', guardian: A })
  U = await ensureUser(db, { key: 'u', birth: '1980-01-01', postal: '2300051' })
  X = await ensureUser(db, { key: `x${jstDay()}`, birth: '1992-02-02', postal: '1800004' })
  other = await ensureUser(db, { key: 'o', birth: '1985-03-15', postal: '1800004' })
  for (const [p, postal] of [[A, '2300051'], [W, '2310023'], [M, '2300051'], [U, '2300051']] as const) {
    await resetProfile(p, postal)
  }
  await makeAgeUnknown(db, U)
  await expectRegion(db, A.id, { pref: '14', city: '14101' }, '前提: A は横浜市鶴見区')
  await expectRegion(db, W.id, { pref: '14', city: '14104' }, '前提: W は横浜市中区')
  await expectRegion(db, M.id, { pref: '14', city: '14101' }, '前提: 17歳 M は鶴見区（地域コードあり）')
  await expectRegion(db, U.id, { pref: '14', city: '14101' }, '前提: 年齢不明 U は鶴見区')

  // 他テナント: other が自分のチームを持ち、そのチームが広告主（運営承認済み）
  const ot = await apiLogin(other.email)
  const [teams] = await db.execute(
    "SELECT slug FROM teams WHERE BINARY name = ? AND deleted_at IS NULL", ['v18e2e他テナント'],
  )
  if (teams.length === 1) {
    otherTeamSlug = String(first(teams, '他テナントのチーム').slug)
  } else {
    const team = await http('POST', '/teams', { token: ot, data: { name: 'v18e2e他テナント', template: 'SPORTS', visibility: 'MEMBERS_AND_ABOVE' } })
    expect(team.status, team.body).toBe(201)
    otherTeamSlug = String(team.json().data?.slug)
    const reg = await http('POST', `/teams/${otherTeamSlug}/advertiser/register`, {
      token: ot,
      data: { companyName: '他テナント広告主', contactEmail: 'v18e2e-o-ads@test.mannschaft.local', billingMethod: 'STRIPE' },
    })
    expect(reg.status, reg.body).toBe(201)
    const ap = await http('PATCH', `/system-admin/advertiser-accounts/${reg.json().data?.id}/approve`, { token: op, data: {} })
    expect(ap.status, ap.body).toBe(200)
  }
})

test.afterAll(async () => {
  // 後始末: 今回の実行で作った下書きキャンペーンを削除（利用者・チームは検証専用 DB に残す）
  {
    const adv = await apiLogin(ADVERTISER)
    for (const id of createdCampaigns) {
      const res = await http('DELETE', `/teams/${TEAM}/advertiser/campaigns/messaging/${id}`, { token: adv })
      expect([204, 404], res.body).toContain(res.status)
    }
  }
  await db?.end()
})

test('AC-1 登録画面から登録すると、郵便番号から都道府県・市区町村コードと hash が保存され、認証後にログインできる', async ({ page }) => {
  test.setTimeout(180_000)
  const nickname = `v18e2er${tag}`
  const email = `v18e2e-r${tag}@test.mannschaft.local`
  await page.goto('/register')
  await waitForHydration(page)
  await page.locator('#email').fill(email)
  await page.locator('#password').fill(PASSWORD)
  await page.locator('#postalCode').fill('2300051')
  await page.locator('#birthDate').fill('1991-07-07')
  await page.locator('#lastName').fill('実機')
  await page.locator('#firstName').fill('登録')
  await page.locator('#displayName').fill(nickname)
  await page.locator('#termsAccepted').click()
  await page.locator('#privacyPolicyAccepted').click()
  const reg = page.waitForResponse((r) => r.url().endsWith('/api/v1/auth/register'))
  await page.getByRole('button', { name: 'アカウント作成' }).click()
  expect((await reg).status(), '登録 API が成功').toBe(201)
  await expect(page.getByText('確認メールを送信しました').first()).toBeVisible({ timeout: 20_000 })

  const id = await userIdByDisplayName(db, nickname)
  await expectRegion(db, id, { pref: '14', city: '14101' }, '登録直後に 14 / 14101 が保存される')

  // 確認メールのリンクを開いて認証 → ログイン画面からログイン
  const mail = await latestMail(db, id, 'VERIFICATION')
  const token = new URL(mail.verifyUrl).searchParams.get('token')
  await page.goto(`/verify-email?token=${token}`)
  await expect(page.getByText('認証が完了しました').first()).toBeVisible({ timeout: 30_000 })
  await page.goto('/login')
  await waitForHydration(page)
  await page.locator('input#email').fill(email)
  await page.locator('input[type="password"]').fill(PASSWORD)
  await page.getByRole('button', { name: 'ログイン', exact: true }).click()
  await page.waitForURL((u) => !u.pathname.includes('/login'), { timeout: 60_000 })
  await expectRegion(db, id, { pref: '14', city: '14101' }, '認証後も地域コードが保たれる')
})

test('AC-7/8/12: 広告主がウィザードで市コード 14100（横浜市）を指定すると、区の利用者が当たり、17歳・年齢不明は外れる', async ({ page }) => {
  test.setTimeout(240_000)
  await login(page, ADVERTISER)
  const r = await createMessagingDraftViaWizard(page, TEAM, `v18e2e市コード${tag}`, { type: '市区町村', codes: '14100' })
  createdCampaigns.push(r.campaignId)
  await shot(page, 'ac7-city-14100-detail')
  const wards = Array.from({ length: 18 }, (_, i) => String(14101 + i))
  const expected = await expectedAudience(db, 'city_code_hash', wards)
  for (const p of [A, W, M, U]) expect(expected.ids, `${p.displayName} は横浜市の区の利用者として当たる`).toContain(p.id)
  expect(expected.eligibleIds).toContain(A.id)
  expect(expected.eligibleIds).toContain(W.id)
  expect(expected.eligibleIds, '17歳は対象外').not.toContain(M.id)
  expect(expected.eligibleIds, '年齢不明は対象外').not.toContain(U.id)
  const log = await resolveResultFromLog(r.campaignId, r.mark)
  expect(log, 'BE の推定リーチ: 除外前は区の利用者全員、除外後は18歳以上だけ').toEqual({ matchedCount: expected.matched, resultCount: expected.eligible })
  expect(r.rangeLabel.length, '推定リーチのレンジが画面に表示される').toBeGreaterThan(0)
})

test('AC-7: 区コード 14101（鶴見区）指定では鶴見区の利用者だけが当たり、中区の利用者は当たらない', async ({ page }) => {
  test.setTimeout(240_000)
  await login(page, ADVERTISER)
  const r = await createMessagingDraftViaWizard(page, TEAM, `v18e2e区コード${tag}`, { type: '市区町村', codes: '14101' })
  createdCampaigns.push(r.campaignId)
  const expected = await expectedAudience(db, 'city_code_hash', ['14101'])
  expect(expected.ids).toEqual(expect.arrayContaining([A.id, M.id, U.id]))
  expect(expected.ids, '中区の利用者は鶴見区指定に当たらない').not.toContain(W.id)
  const log = await resolveResultFromLog(r.campaignId, r.mark)
  expect(log).toEqual({ matchedCount: expected.matched, resultCount: expected.eligible })
})

test('AC-8/12: 都道府県 14（神奈川県）指定で県内の利用者が当たり、17歳・年齢不明は外れる', async ({ page }) => {
  test.setTimeout(240_000)
  await login(page, ADVERTISER)
  const r = await createMessagingDraftViaWizard(page, TEAM, `v18e2e県${tag}`, { type: '都道府県', codes: '14' })
  createdCampaigns.push(r.campaignId)
  const expected = await expectedAudience(db, 'prefecture_code_hash', ['14'])
  expect(expected.ids).toEqual(expect.arrayContaining([A.id, W.id, M.id, U.id]))
  expect(expected.eligibleIds).not.toContain(M.id)
  expect(expected.eligibleIds).not.toContain(U.id)
  const log = await resolveResultFromLog(r.campaignId, r.mark)
  expect(log).toEqual({ matchedCount: expected.matched, resultCount: expected.eligible })
})

test('AC-2: 設定画面で郵便番号を変えると地域コードが変わり、郵便番号を保持したまま表示名だけ更新しても地域が保たれる', async ({ page }) => {
  test.setTimeout(180_000)
  await login(page, A.email)
  await openAccount(page)
  await expect(page.locator('[data-testid="profile-postal-code"]')).toHaveValue('2300051')
  await page.locator('[data-testid="profile-postal-code"]').fill('1800004')
  await saveProfile(page)
  await expectRegion(db, A.id, { pref: '13', city: '13203' }, '郵便番号 1800004 → 東京都・武蔵野市')

  // 作成→保持して更新: 郵便番号はそのまま、表示名だけ変えて保存
  await page.reload()
  await openAccount(page)
  await expect(page.locator('[data-testid="profile-postal-code"]'), '再読込後も郵便番号が保持されている').toHaveValue('1800004')
  const nick = fieldAfterLabel(page, page.locator('main'), '表示名')
  await nick.fill(`${A.displayName}x`)
  await saveProfile(page)
  await expectRegion(db, A.id, { pref: '13', city: '13203' }, '別項目の更新後も地域コードが保たれる')
  await nick.fill(A.displayName)
  await saveProfile(page)
})

test('AC-13: 設定画面からデータエクスポートを要求・ダウンロードすると、account.json に地域コードが入っている', async ({ page }) => {
  test.setTimeout(240_000)
  await login(page, X.email)
  await openAccount(page)
  await expectRegion(db, X.id, { pref: '13', city: '13203' }, '前提: X は武蔵野市')
  // 同じ日に再実行したときは完了済みのエクスポートが既にある（1日1回の制限）。無ければ画面から要求する
  if ((await page.getByText('エクスポート完了').count()) === 0) {
    await page.getByRole('button', { name: '個人データをエクスポート' }).click()
  }
  await expect(page.getByText('エクスポート完了').first(), '完了表示（10秒ごとに再取得）').toBeVisible({ timeout: 120_000 })
  const zipReq = page.context().waitForEvent('request', (r) => r.url().includes('/gdpr-exports/'))
  await page.getByRole('button', { name: 'ダウンロード' }).click()
  const zipUrl = (await zipReq).url()
  await shot(page, 'ac13-export-completed')

  // zip のパスワードは完了メールで届く（受信の代わりに outbox を読む）
  const mail = await latestMail(db, X.id, 'GDPR_EXPORT_READY')
  const password = /ZIPパスワード:\s*<strong>([^<]+)<\/strong>/.exec(mail.body)?.[1]
  expect(password, '完了メールに ZIP パスワードがある').toBeTruthy()
  const zip = await download(zipUrl)
  mkdirSync(SHOTS, { recursive: true })
  const zipPath = `${SHOTS}/export-${X.id}.zip`
  writeFileSync(zipPath, zip)
  // AES 暗号化 zip は Node 標準で開けないため pyzipper で account.json だけ読む
  const py = 'import sys,json,pyzipper\nz=pyzipper.AESZipFile(sys.argv[1]);z.setpassword(sys.argv[2].encode())\nprint(z.read("account.json").decode())'
  const account = JSON.parse(execFileSync('python3', ['-I', '-c', py, zipPath, password ?? '']).toString()) as Record<string, unknown>
  expect({ prefectureCode: account.prefectureCode, cityCode: account.cityCode }).toEqual({ prefectureCode: '13', cityCode: '13203' })
  // 証跡: 地域コードと、既知の不具合（CMP-261223-2110: 郵便番号などが null）の観測値
  writeFileSync(`${SHOTS}/export-account-fields.json`, JSON.stringify({ prefectureCode: account.prefectureCode, cityCode: account.cityCode, postalCode: account.postalCode ?? null }, null, 2))
})

test('AC-5/AC-6: 未収録の郵便番号で4列が空、同一県内で複数市区町村の番号では都道府県だけになる', async ({ page }) => {
  test.setTimeout(180_000)
  await login(page, A.email)
  await openAccount(page)
  await page.locator('[data-testid="profile-postal-code"]').fill('9999999')
  await saveProfile(page)
  await expectRegion(db, A.id, { pref: null, city: null }, 'マスタ未収録 → 4列 NULL（古い値を残さない）')
  await page.locator('[data-testid="profile-postal-code"]').fill('1009999')
  await saveProfile(page)
  await expectRegion(db, A.id, { pref: '13', city: null }, '同一県内で複数市区町村 → 都道府県のみ')
})

test('AC-4: JP の利用者は設定画面で郵便番号を空にできない（必須表示・保存不可）。地域コードは変わらない', async ({ page }) => {
  await login(page, A.email)
  await openAccount(page)
  const before = await regionOf(db, A.id)
  await page.locator('[data-testid="profile-postal-code"]').fill('')
  await expect(page.getByText('郵便番号は必須です').first()).toBeVisible()
  const save = profileSaveButton(page)
  await expect(save, '必須エラー中は保存できない').toBeDisabled()
  await shot(page, 'ac4-postal-required')
  expect(await regionOf(db, A.id)).toEqual(before)
})

test('AC-3: 言語設定で国を海外（United States of America）に変えると4列が空になる', async ({ page }) => {
  test.setTimeout(180_000)
  await login(page, A.email)
  await openAccount(page)
  await page.locator('[data-testid="profile-postal-code"]').fill('2300051')
  await saveProfile(page)
  await expectRegion(db, A.id, { pref: '14', city: '14101' }, '前提: JP の郵便番号で地域コードあり')

  await page.goto('/settings/language')
  await waitForHydration(page)
  const country = fieldAfterLabel(page, page.locator('main'), '祝日表示の国')
  await expect(country).toBeVisible({ timeout: 30_000 })
  await country.click()
  await page.locator('.p-select-overlay input, [role="searchbox"]').first().fill('United States')
  await pickOption(page, 'United States of America')
  const done = page.waitForResponse((r) => r.url().endsWith('/api/v1/users/me') && r.request().method() !== 'GET')
  await page.getByRole('button', { name: '保存' }).click()
  expect((await done).status()).toBeLessThan(300)
  await expect(page.getByText('言語・タイムゾーンを更新しました').first()).toBeVisible()
  await expectRegion(db, A.id, { pref: null, city: null }, '実効国が US → 4列 NULL')
  const [rows] = await db.execute('SELECT country_code FROM users WHERE id = ?', [A.id])
  expect(first(rows, 'A').country_code).toBe('US')
})

test('プライバシーポリシー第4条に「市区町村」（ja・en は画面、他4言語も表示）', async ({ browser }) => {
  test.setTimeout(180_000)
  const words: Record<string, string> = { ja: '市区町村', en: 'municipality', zh: '市区镇村', ko: '시구정촌', es: 'municipio', de: 'Gemeinde' }
  for (const [lang, word] of Object.entries(words)) {
    const ctx = await browser.newContext({ locale: lang })
    await ctx.addCookies([{ name: 'i18n_locale', value: lang, url: env('BASE_URL') }])
    const page = await ctx.newPage()
    await page.goto(`${env('BASE_URL')}/privacy`)
    await expect(page.locator('html')).toHaveAttribute('lang', new RegExp(`^${lang}`), { timeout: 30_000 })
    const section4 = page.getByRole('heading', { level: 2 }).nth(3)
    await expect(section4, `${lang}: 第4条の見出し`).toBeVisible()
    await expect(page.locator('main, body').first(), `${lang}: 第4条に ${word}`).toContainText(word)
    if (lang === 'ja' || lang === 'en') await shot(page, `privacy-${lang}`)
    await ctx.close()
  }
})

test('ロール横断: 一般会員・他テナント広告主・部外者は、他人のキャンペーン（推定リーチを含む）に届かない（直打ちも）', async ({ browser }) => {
  test.setTimeout(240_000)
  const target = createdCampaigns[0]
  expect(target, '前のテストで作ったキャンペーン').toBeTruthy()
  const name = `v18e2e市コード${tag}`

  // 正の視点: 広告主は詳細で名前・推定リーチ取得ボタンが見える
  {
    const ctx = await browser.newContext(); const page = await ctx.newPage()
    await login(page, ADVERTISER)
    await page.goto(`/teams/${TEAM}/advertiser/messaging-campaigns/${target}`)
    await expect(page.getByRole('heading', { name })).toBeVisible({ timeout: 30_000 })
    await expect(page.getByRole('button', { name: '推定リーチを取得' })).toBeVisible()
    await ctx.close()
  }

  const negatives: Array<{ who: string; email: string; urls: string[] }> = [
    { who: 'member', email: MEMBER, urls: [`/teams/${TEAM}/advertiser`, `/teams/${TEAM}/advertiser/messaging-campaigns`, `/teams/${TEAM}/advertiser/messaging-campaigns/${target}`] },
    { who: 'other-tenant', email: other.email, urls: [`/teams/${TEAM}/advertiser/messaging-campaigns/${target}`, `/teams/${otherTeamSlug}/advertiser/messaging-campaigns/${target}`] },
    { who: 'outsider', email: OUTSIDER, urls: [`/teams/${TEAM}/advertiser/messaging-campaigns/${target}`] },
  ]
  const observed: Array<Record<string, unknown>> = []
  for (const n of negatives) {
    const ctx = await browser.newContext(); const page = await ctx.newPage()
    await login(page, n.email)
    for (const url of n.urls) {
      const denied: number[] = []
      const onResponse = (r: Response) => {
        if (r.url().includes('/advertiser') && r.status() >= 400) denied.push(r.status())
      }
      page.on('response', onResponse)
      await page.goto(url)
      await waitForHydration(page)
      // 起動中の「loading」表示が消え、画面（本文 or 拒否表示）が出るまで待つ
      await expect(page.locator('#__nuxt')).not.toContainText(/l\s*o\s*a\s*d\s*i\s*n\s*g/i, { timeout: 30_000 })
      await page.waitForLoadState('networkidle')
      const file = `role-${n.who}-${url.replace(/[^a-z0-9]+/gi, '_')}`
      await shot(page, file)
      const text = (await page.locator('body').innerText()).replace(/\s+/g, ' ').trim()
      observed.push({ who: n.who, url, finalUrl: new URL(page.url()).pathname, denied, text: text.slice(0, 200), screenshot: `${file}.png` })
      await expect(page.getByText(name), `${n.who}: ${url} でキャンペーン名が見えない`).toHaveCount(0)
      await expect(page.getByRole('button', { name: '推定リーチを取得' }), `${n.who}: 推定リーチ操作が出ない`).toHaveCount(0)
      const leftAdvertiser = !new URL(page.url()).pathname.includes('/advertiser')
      expect(denied.some((s) => s === 403 || s === 404) || leftAdvertiser, `${n.who}: ${url} は BE が拒否するか広告主画面から外される`).toBe(true)
      page.off('response', onResponse)
    }
    await ctx.close()
  }
  writeFileSync(`${SHOTS}/role-observed.json`, JSON.stringify(observed, null, 2))

  // 他テナント広告主は自分のキャンペーン一覧に fc-u-18 のキャンペーンが出ない
  const ctx = await browser.newContext(); const page = await ctx.newPage()
  await login(page, other.email)
  await page.goto(`/teams/${otherTeamSlug}/advertiser/messaging-campaigns`)
  await expect(page.getByRole('heading', { name: 'メッセージ型キャンペーン一覧' })).toBeVisible({ timeout: 30_000 })
  await expect(page.getByText('まだキャンペーンはありません。')).toBeVisible()
  await expect(page.getByText(name)).toHaveCount(0)
  // 他人のエクスポートにも届かない: エクスポート API は本人に束縛され、other の画面に A の完了済みエクスポートは出ない
  await openAccount(page)
  await expect(page.getByText('エクスポート完了'), '他人（A）の完了済みエクスポートは表示されない').toHaveCount(0)
  await ctx.close()
})
