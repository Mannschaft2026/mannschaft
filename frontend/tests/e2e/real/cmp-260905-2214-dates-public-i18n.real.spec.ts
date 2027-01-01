/**
 * 日付の書式と公開ページなどの i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * 対象: タイムライン・製品紹介・公開プロフィール・村の歳時記・シフト詳細・募集フィード。API モックなし。
 *   - 6言語それぞれで、見出し・年月・曜日・時刻の範囲が、その言語の書き方で出る
 *   - ロール横断: 未ログインは公開プロフィールを見られ、非公開に戻すと見られない。
 *     シフト詳細は、一般メンバーは開けるが、別チームの利用者・SYSTEM_ADMIN・未ログインは URL を直打ちしても見られない
 *
 * 村のロビーの過去日の会話・名前が空の村・投稿者名の無い公開投稿・募集フィードの掲載日時は、
 * 実データを画面や API から用意できないので単体テスト（dates-public-i18n.spec.ts）で確かめる。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-dates-public-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Browser, type Locator, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import {
  BE, LANGS, OPERATOR, PASSWORD, TEAM_ADMIN, expectTranslated, messages, open, shot, switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.describe.configure({ mode: 'serial' })
test.setTimeout(900_000)

const MEMBER = 'e2e-user@test.mannschaft.local'
/** 別のチームにだけ属する利用者（他テナント）。 */
const OUTSIDER = 'e2e-dummy-10@test.mannschaft.local'
const INTL: Record<Lang, string> = { ja: 'ja-JP', en: 'en-US', zh: 'zh-CN', ko: 'ko-KR', es: 'es-ES', de: 'de-DE' }
/** 募集フィードの空の文言（recruitment のロケールは JSON ではなく .ts なので、共通の messages では読めない）。 */
const NO_FEED: Record<Lang, string> = {
  ja: '新着募集はありません', en: 'No new recruitments', zh: '暂无最新招募', ko: '새 모집이 없습니다',
  es: 'No hay nuevas convocatorias', de: 'Keine neuen Ausschreibungen',
}
/** 2027-06-07 は月曜日。 */
const SHIFT_DAY = '2027-06-07'
const DAY: Record<Lang, RegExp> = {
  ja: /6\/7\s*\(月\)/, en: /Jun 7\s*\(Mon\)/, zh: /6月7日\s*\(周一\)/, ko: /6월 7일\s*\(월\)/, es: /7 jun\s*\(lun\)/, de: /7\. Juni?\s*\(Mo\)/,
}

type Team = { id: number; slug: string; role: string }

const month = (lang: Lang, ymd: string) =>
  new Intl.DateTimeFormat(INTL[lang], { year: 'numeric', month: 'long', timeZone: 'UTC' }).format(new Date(`${ymd.slice(0, 7)}-01T00:00:00Z`))
const setPublicProfile = async (page: Page, enabled: boolean) =>
  expect((await page.request.patch(`${BE}/api/v1/users/me/public-profile`, { data: { publicProfileEnabled: enabled } })).status()).toBe(204)
const expectFits = async (target: Locator) =>
  expect(await target.evaluate((e) => e.scrollWidth - e.clientWidth)).toBeLessThanOrEqual(1)
const getPublicProfile = async (page: Page) =>
  ((await (await page.request.get(`${BE}/api/v1/users/me`)).json()) as { data: { publicProfileEnabled: boolean } }).data.publicProfileEnabled
/** 言語だけを Cookie で決めた、未ログインの画面。 */
async function guest(browser: Browser, baseURL: string, lang: Lang): Promise<Page> {
  const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  await context.addCookies([{ name: 'i18n_locale', value: lang, url: baseURL }])
  return context.newPage()
}
const deleteShift = async (page: Page, id: number) =>
  expect((await page.request.delete(`${BE}/api/v1/shifts/schedules/${id}`)).ok(), 'シフトの後始末').toBe(true)
/** 枠が1つあり、一般メンバーにも見える（希望収集中の）シフト。途中で失敗したら作ったシフトを消す。 */
async function createShift(page: Page, teamId: number): Promise<number> {
  const created = await page.request.post(`${BE}/api/v1/shifts/schedules?teamId=${teamId}`, {
    data: { title: `i18n-${Date.now()}`, startDate: SHIFT_DAY, endDate: SHIFT_DAY },
  })
  expect(created.ok(), `シフトの作成 ${created.status()} ${await created.text()}`).toBe(true)
  const { id } = ((await created.json()) as { data: { id: number } }).data
  try {
    const slot = await page.request.post(`${BE}/api/v1/shifts/schedules/${id}/slots`, {
      data: { slotDate: SHIFT_DAY, startTime: '09:00:00', endTime: '12:00:00', requiredCount: 1, note: null },
    })
    expect(slot.ok(), `枠の作成 ${slot.status()} ${await slot.text()}`).toBe(true)
    const moved = await page.request.post(`${BE}/api/v1/shifts/schedules/${id}/transition?status=COLLECTING`)
    expect(moved.ok(), `希望収集の開始 ${moved.status()} ${await moved.text()}`).toBe(true)
    return id
  }
  catch (error) {
    await deleteShift(page, id)
    throw error
  }
}

test('6言語で見出しと日付がその言語の書き方で出る', async ({ page, browser, baseURL }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const me = ((await (await page.request.get(`${BE}/api/v1/users/me`)).json()) as { data: { id: number } }).data
  const team = ((await (await page.request.get(`${BE}/api/v1/me/teams`)).json()) as { data: Team[] }).data.find((t) => t.role === 'ADMIN')!
  const search = await page.request.get(`${BE}/api/v1/villages/search?page=0&size=1`)
  const village = ((await search.json()) as { content: { id: string }[] }).content[0]!
  const wasPublic = await getPublicProfile(page)
  const shiftId = await createShift(page, team.id)
  let current: Lang = 'ja'
  try {
    await setPublicProfile(page, true)
    const { memberSince, displayName } = (await (await page.request.get(`${BE}/api/v1/public/users/${me.id}`)).json()) as { memberSince: string; displayName: string }
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const main = page.getByRole('main').last()

      await open(page, '/timeline', lang)
      await expect(main.getByRole('heading', { name: messages(lang, 'settings', 'nav').timeline as unknown as string, exact: true })).toBeVisible({ timeout: 60_000 })

      await open(page, `/villages/${village.id}/calendar`, lang)
      // 画面は利用者のタイムゾーン（seed は Asia/Tokyo）の今月を出す
      const label = page.getByText(month(lang, new Date().toLocaleDateString('sv-SE', { timeZone: 'Asia/Tokyo' })), { exact: true })
      await expect(label).toBeVisible({ timeout: 60_000 })
      await expectFits(label.locator('..'))
      await shot(page, info, `${lang}-calendar`)

      await open(page, `/shift/${shiftId}`, lang)
      const row = page.getByTestId('shift-overview-calendar').locator('tbody tr').first()
      await expect(row).toContainText(DAY[lang], { timeout: 60_000 })
      await expect(row).toContainText(lang === 'ja' ? '09:00〜12:00' : '09:00 – 12:00')
      await expectTranslated(page, row, lang)
      await expectFits(row.locator('xpath=ancestor::table/..'))
      await shot(page, info, `${lang}-shift`)

      await open(page, '/me/recruitment-feed', lang)
      await expect(main).toContainText(NO_FEED[lang], { timeout: 60_000 })
      await expectTranslated(page, main, lang)

      const visitor = await guest(browser, baseURL!, lang)
      await open(visitor, '/product', lang)
      const back = visitor.getByRole('link', { name: messages(lang, 'landing', 'landing').features_detail!.back_to_top!, exact: true })
      await expect(back).toHaveAttribute('href', '/')
      await open(visitor, `/public/users/${me.id}`, lang)
      const profile = visitor.getByTestId('public-user-profile')
      const since = (messages(lang, 'public').userProfile as Record<string, string>).memberSince!.replace('{date}', month(lang, memberSince))
      await expect(profile).toContainText(since)
      await expectTranslated(visitor, profile, lang, [displayName])
      await shot(visitor, info, `${lang}-profile`)
      await visitor.context().close()
    }
  }
  finally {
    const results = await Promise.allSettled([
      page.request.put(`${BE}/api/v1/users/me`, { data: { locale: 'ja' } }).then((r) => expect(r.ok(), '言語の後始末').toBe(true)),
      setPublicProfile(page, wasPublic),
      deleteShift(page, shiftId),
    ])
    expect(results.filter((r) => r.status === 'rejected')).toEqual([])
  }
})

test('ロール横断: 公開をやめたプロフィールと、属さないチームのシフトは見られない', async ({ page, browser, baseURL }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const me = ((await (await page.request.get(`${BE}/api/v1/users/me`)).json()) as { data: { id: number } }).data
  const team = ((await (await page.request.get(`${BE}/api/v1/me/teams`)).json()) as { data: Team[] }).data.find((t) => t.role === 'ADMIN')!
  const wasPublic = await getPublicProfile(page)
  const shiftId = await createShift(page, team.id)
  try {
    await setPublicProfile(page, false)
    const visitor = await guest(browser, baseURL!, 'ja')
    const response = await visitor.goto(`/public/users/${me.id}`)
    expect(response!.status()).toBe(404)
    await expect(visitor.getByTestId('public-user-profile')).toHaveCount(0)
    await visitor.goto(`/shift/${shiftId}`)
    await visitor.waitForURL(/\/login/, { timeout: 60_000 })
    await visitor.context().close()

    for (const email of [OUTSIDER, OPERATOR]) {
      const other = await guest(browser, baseURL!, 'ja')
      await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
      expect([403, 404], email).toContain((await other.request.get(`${BE}/api/v1/shifts/schedules/${shiftId}`)).status())
      await open(other, `/shift/${shiftId}`, 'ja')
      await expect(other.getByTestId('shift-load-error'), email).toBeVisible({ timeout: 60_000 })
      await expect(other.getByTestId('shift-overview-calendar'), email).toHaveCount(0)
      await other.context().close()
    }

    const member = await guest(browser, baseURL!, 'ja')
    await loginViaApi(member, { email: MEMBER, password: PASSWORD }, { apiBaseUrl: BE })
    const teams = ((await (await member.request.get(`${BE}/api/v1/me/teams`)).json()) as { data: Team[] }).data
    expect(teams.find((t) => t.id === team.id)?.role, '一般メンバーの前提').toBe('MEMBER')
    await open(member, '/timeline', 'ja')
    await expect(member.getByRole('heading', { name: 'タイムライン', exact: true })).toBeVisible({ timeout: 60_000 })
    // 同じシフトを所属メンバーは開ける（他の利用者が見られないのは未公開だからではない）
    await open(member, `/shift/${shiftId}`, 'ja')
    await expect(member.getByTestId('shift-overview-calendar')).toContainText('09:00〜12:00', { timeout: 60_000 })
    await member.context().close()
  }
  finally {
    const results = await Promise.allSettled([setPublicProfile(page, wasPublic), deleteShift(page, shiftId)])
    expect(results.filter((r) => r.status === 'rejected')).toEqual([])
  }
})
