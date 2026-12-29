/**
 * 個人向けの画面と部品の i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * 対象: 退会の取消・マイパフォーマンス・マイサービス履歴・メンションの4画面と、投票の作成・ウィジェット設定・
 * お気に入りの編集・出欠回答・エラー報告の部品。API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、文言が訳で出る。ja 以外に日本語が残らず、未解決のキーが出ない
 *   - ロール横断: 未ログインは4画面へ入れない。一般メンバーは出欠に回答できる。
 *     別チームの利用者と SYSTEM_ADMIN は、URL を直打ちしても予定も出欠の欄も見られない
 *
 * エラー報告は、不具合を起こさずに表示だけを確かめるため、画面の状態（useState）を直接入れて開く。送信はしない。
 * 失敗の通知・チーム以外のお気に入りの項目名・ロール別の公開設定（画面から開く導線が無い）は単体テスト（personal-pages-i18n.spec.ts）で確かめる。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-personal-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Locator, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { dismissPermissionSetupDialogIfShown } from '../helpers/circulation-real'
import {
  BE, LANGS, OPERATOR, PASSWORD, TEAM_ADMIN, button, expectTranslated as expectNoJapanese, messages, open, shot,
  switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.describe.configure({ mode: 'serial' })
test.setTimeout(900_000)

const MEMBER = 'e2e-user@test.mannschaft.local'
/** 別のチームにだけ属する利用者（他テナント）。 */
const OUTSIDER = 'e2e-dummy-10@test.mannschaft.local'
const PAGES = ['/account-restore', '/my/performance', '/my/service-records', '/mentions']

type Texts = Record<string, Record<string, string>>
type Team = { id: number; slug: string; name: string; role: string }

async function expectTranslated(page: Page, target: Locator, lang: Lang, names: string[] = []) {
  await expectNoJapanese(page, target, lang, names)
  const rawKey = /(personal_pages|swipeWidgets|schedule|settings|event|notification|entity_create|familyTeam|announcement|myPage)\.\w+/
  await expect(target).not.toContainText(rawKey)
  const placeholders = await target.locator('input, textarea').evaluateAll((n) => n.map((e) => e.getAttribute('placeholder') ?? ''))
  expect(placeholders.filter((p) => rawKey.test(p))).toEqual([])
}
/** 訳が長い言語でも、中身が枠からはみ出さず、ボタンの文字も切れない。 */
const expectFits = async (target: Locator) => {
  const cut = await target.evaluate((root) =>
    [root, ...root.querySelectorAll('button')].filter((e) => (e === root || e.textContent?.trim()) && e.scrollWidth - e.clientWidth > 1).map((e) => e.textContent?.trim()))
  expect(cut).toEqual([])
}

async function adminTeam(page: Page): Promise<Team> {
  const res = await page.request.get(`${BE}/api/v1/me/teams`)
  expect(res.ok()).toBe(true)
  const team = ((await res.json()) as { data: Team[] }).data.find((t) => t.role === 'ADMIN')
  expect(team, 'ADMIN を務めるチーム').toBeDefined()
  return team!
}
async function createSchedule(page: Page, slug: string): Promise<number> {
  const at = (hours: number) => new Date(Date.now() + 7 * 86_400_000 + hours * 3_600_000).toISOString()
  const res = await page.request.post(`${BE}/api/v1/teams/${slug}/schedules`, {
    data: {
      title: `i18n-${Date.now()}`, startAt: at(0), endAt: at(1), allDay: false, eventType: 'EVENT', visibility: 'MEMBERS_ONLY',
      minViewRole: 'MEMBER_PLUS', minResponseRole: 'MEMBER_PLUS', attendanceRequired: true, targetMode: 'ALL_MEMBERS',
    },
  })
  expect(res.status(), '予定の作成').toBe(201)
  const { data } = (await res.json()) as { data: { id?: number; schedule?: { id: number } } }
  return (data.id ?? data.schedule?.id)!
}
const deleteSchedule = async (page: Page, slug: string, id: number) =>
  expect((await page.request.delete(`${BE}/api/v1/teams/${slug}/schedules/${id}`)).ok(), '予定の後始末').toBe(true)

/** 予定の詳細にある出欠回答の欄。 */
const attendance = (page: Page, title: string) =>
  page.getByRole('heading', { name: title, exact: true, level: 3 }).locator('..')

test('6言語で個人向けの画面と部品の文言が訳で出る', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = await adminTeam(page)
  const scheduleId = await createSchedule(page, team.slug)
  let favoriteId = ''
  let current: Lang = 'ja'
  try {
    const added = await page.request.post(`${BE}/api/v1/me/favorites`, { data: { entityType: 'TEAM', entityId: String(team.id) } })
    expect(added.status(), 'お気に入りの追加').toBe(201)
    favoriteId = ((await added.json()) as { data: { id: string } }).data.id
    expect(favoriteId).toBeTruthy()
    // 管理者に出る権限の初期設定は、閉じると同じタブでは出なくなる
    await open(page, `/teams/${team.slug}`, 'ja')
    await dismissPermissionSetupDialogIfShown(page)
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const own = messages(lang, 'personal_pages') as unknown as Texts
      const b = button(lang)
      const main = page.getByRole('main').last()

      await open(page, '/account-restore', lang)
      const restore = page.locator('div').filter({ has: page.getByRole('heading', { name: own.account_restore!.title!, exact: true }) }).last().locator('..')
      await expect(restore).toContainText(own.account_restore!.again!, { timeout: 60_000 })
      await expect(restore).toContainText(own.account_restore!.reason!)
      await expectTranslated(page, restore, lang)
      await expectFits(restore)
      await shot(page, info, `${lang}-restore`)

      for (const [path, empty] of [
        ['/my/performance', null], ['/my/service-records', own.service_records!.empty!], ['/mentions', own.mentions!.empty!],
      ] as const) {
        await open(page, path, lang)
        await expect(main.getByRole('heading', { level: 1 }), path).toBeVisible({ timeout: 60_000 })
        if (empty) await expect(main, path).toContainText(empty, { timeout: 30_000 })
        await expectTranslated(page, main, lang)
      }
      await shot(page, info, `${lang}-mentions`)

      await open(page, `/teams/${team.slug}/timeline`, lang)
      await main.locator('button:has(.pi-chart-bar)').first().click()
      const poll = page.getByRole('dialog')
      await expect(poll).toContainText(own.poll!.title!)
      await poll.locator('button:has(.pi-plus)').click()
      await expect(poll.getByPlaceholder(own.poll!.option!.replace('{n}', '3'), { exact: true })).toBeVisible()
      await expectTranslated(page, poll, lang)
      await expectFits(poll)
      await shot(page, info, `${lang}-poll`)
      await poll.getByRole('button', { name: b.cancel!, exact: true }).click()

      await open(page, `/teams/${team.slug}/schedule?eventId=${scheduleId}`, lang)
      const swipe = (messages(lang, 'dashboard', 'swipeWidgets') as unknown as Record<string, Record<string, unknown>>)
      const panel = attendance(page, swipe.preview!.attendance as string)
      await expect(panel).toBeVisible({ timeout: 60_000 })
      const answer = (messages(lang, 'schedule') as unknown as Texts).attendance!
      for (const label of [answer.yes!, answer.no!, answer.maybe!]) await expect(panel).toContainText(label)
      await panel.locator('button:has(.pi-comment)').hover()
      await expect(page.locator('.p-tooltip').getByText(own.attendance!.with_comment!, { exact: true })).toBeVisible()
      await panel.locator('button:has(.pi-comment)').click()
      await panel.locator('input').scrollIntoViewIfNeeded()
      await expectTranslated(page, panel, lang)
      await expectFits(panel)
      await shot(page, info, `${lang}-attendance`)

      const config = messages(lang, 'dashboard').widget_settings!.config_button!
      await open(page, '/dashboard', lang)
      const card = page.getByTestId(`favorite-card-${favoriteId}`)
      // お気に入りは折りたたみの中にある（開閉は利用者ごとに保存される）
      const section = page.getByTestId('personal-dashboard-accordion').locator('button[aria-controls="personal-dashboard-section-content-affiliation"]')
      await expect(section).toBeVisible({ timeout: 60_000 })
      if ((await section.getAttribute('aria-expanded')) !== 'true') await section.click()
      await expect(card).toBeVisible({ timeout: 60_000 })
      await card.locator('button:has(.pi-pencil)').click()
      const edit = page.getByRole('dialog')
      await expect(edit).toContainText(own.favorite_edit!.icon_url!)
      await expectTranslated(page, edit, lang)
      await shot(page, info, `${lang}-favorite`)
      await edit.locator('button').first().click()

      await page.getByRole('button', { name: config }).first().click()
      const widgets = page.getByRole('dialog')
      await expect(widgets).toContainText(own.widget_config!.hint!)
      await expectTranslated(page, widgets, lang)
      await shot(page, info, `${lang}-widgets`)

      // エラー報告。不具合は起こさず、送信済みの状態を画面へ直接入れて開く
      await open(page, '/mentions', lang)
      await page.evaluate(() => {
        const app = (window as unknown as { useNuxtApp: () => { payload: { state: Record<string, unknown> } } }).useNuxtApp()
        app.payload.state.$serrorReport = {
          visible: true, expanded: true, submitting: false, submitted: true, commentSent: false, errorMessage: 'i18n check',
          stackTrace: '', pageUrl: '', userAgent: '', requestId: '', context: '',
        }
      })
      const report = page.locator('body > div.fixed.w-80')
      await expect(report).toContainText(own.error_report!.sent!)
      await expect(report.getByPlaceholder(own.error_report!.comment_placeholder!, { exact: true })).toBeVisible()
      await expectTranslated(page, report, lang)
      await expectFits(report)
      await shot(page, info, `${lang}-error-report`)
    }
  } finally {
    // 1つ失敗しても残りの後始末は行い、最後にまとめて確かめる
    const cleaned = await Promise.allSettled([
      deleteSchedule(page, team.slug, scheduleId),
      favoriteId
        ? page.request.delete(`${BE}/api/v1/me/favorites/${favoriteId}`).then((r) => expect(r.ok(), 'お気に入りの後始末').toBe(true))
        : Promise.resolve(),
      switchLanguage(page, current, 'ja'),
    ])
    expect(cleaned.filter((r) => r.status === 'rejected')).toEqual([])
  }
})

test('ロール横断: 未ログイン・一般メンバー・別チームの利用者・SYSTEM_ADMIN', async ({ page, browser }) => {
  for (const path of PAGES) {
    await page.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
    await page.waitForURL(/\/login/, { timeout: 60_000 })
  }
  const session = async (email: string) => {
    const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
    const p = await context.newPage()
    await loginViaApi(p, { email, password: PASSWORD }, { apiBaseUrl: BE })
    return p
  }
  const admin = await session(TEAM_ADMIN)
  const team = await adminTeam(admin)
  const scheduleId = await createSchedule(admin, team.slug)
  const title = '出欠回答'
  try {
    const member = await session(MEMBER)
    await open(member, `/teams/${team.slug}/schedule?eventId=${scheduleId}`, 'ja')
    const panel = attendance(member, title)
    await expect(panel).toBeVisible({ timeout: 60_000 })
    const [answered] = await Promise.all([
      member.waitForResponse((r) => r.url().endsWith(`/schedules/${scheduleId}/responses`) && r.request().method() === 'PATCH'),
      panel.locator('button:has(.pi-check)').click(),
    ])
    expect(answered.ok(), '一般メンバーの回答').toBe(true)

    for (const email of [OUTSIDER, OPERATOR]) {
      const other = await session(email)
      const res = await other.request.get(`${BE}/api/v1/teams/${team.slug}/schedules/${scheduleId}`)
      expect([403, 404], email).toContain(res.status())
      await other.goto(`/teams/${team.slug}/schedule?eventId=${scheduleId}`, { waitUntil: 'domcontentloaded', timeout: 180_000 })
      // 公開チームなのでカレンダーは出るが、メンバー限定の予定は選ばれない。描画が終わってから確かめる
      await expect(other.getByTestId('scope-not-found').or(other.getByText('イベントを選択してください')).first(), email)
        .toBeVisible({ timeout: 60_000 })
      await other.waitForLoadState('networkidle')
      await expect(other.getByRole('heading', { name: title, exact: true })).toHaveCount(0)
      await expect(other.getByText(/^i18n-\d+$/)).toHaveCount(0)
    }
  } finally {
    await deleteSchedule(admin, team.slug, scheduleId)
  }
})
