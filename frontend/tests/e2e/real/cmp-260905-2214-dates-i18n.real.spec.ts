/**
 * 日付だけの値（期限・活動日など）を画面の言語の書き方で出す — 実機 E2E（CMP-260905-2214）
 *
 * 対象: チームのプロジェクト一覧と年間計画、システム管理の組織一覧と広告料金。API モックなし。プロジェクトと料金は自分で作り、最後に消す。
 */
import { expect, test } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { BE, LANGS, loginAsOperator, open, PASSWORD, shot, switchLanguage, TEAM_ADMIN, type Lang } from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })

const DUE = '2027-04-05'
const EXPECTED: Record<Lang, { date: string; month: RegExp }> = {
  ja: { date: '2027/04/05', month: /^\d{4}年4月$/ },
  en: { date: '04/05/2027', month: /^April \d{4}$/ },
  zh: { date: '2027/04/05', month: /^\d{4}年4月$/ },
  ko: { date: '2027. 04. 05.', month: /^\d{4}년 4월$/ },
  es: { date: '05/04/2027', month: /^abril de \d{4}$/ },
  de: { date: '05.04.2027', month: /^April \d{4}$/ },
}

test('プロジェクトの期限と年間計画の月が、6言語それぞれの書き方で出る', async ({ page }, info) => {
  test.setTimeout(600_000)
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD })
  const me = (await (await page.request.get(`${BE}/api/v1/users/me`)).json()) as { data: { locale: Lang | null } }
  const original = me.data.locale ?? 'ja'
  const teams = (await (await page.request.get(`${BE}/api/v1/me/teams`)).json()) as { data: { slug: string; role: string }[] }
  const team = teams.data.find((t) => t.role === 'ADMIN')!
  const title = `i18n-dates-${Date.now()}`
  const created = await page.request.post(`${BE}/api/v1/teams/${team.slug}/projects`, { data: { title, dueDate: DUE } })
  expect(created.status(), await created.text()).toBe(201)
  const id = ((await created.json()) as { data: { id: number } }).data.id
  let current: Lang = original
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      await open(page, `/teams/${team.slug}/projects`, lang)
      await expect(page.locator('main').getByText(title).first()).toBeVisible({ timeout: 60_000 })
      await expect(page.locator('main').getByText(EXPECTED[lang].date).first()).toBeVisible()
      await expect(page.locator('main').getByText(DUE)).toHaveCount(0)
      await shot(page, info, `projects-${lang}`)

      await open(page, `/teams/${team.slug}/annual-plan`, lang)
      await expect(page.locator('main').getByText(EXPECTED[lang].month).first()).toBeVisible({ timeout: 60_000 })
      expect(await page.locator('main').innerText()).not.toMatch(/\d{4}-\d{2}/)
      await shot(page, info, `annual-plan-${lang}`)
    }
  } finally {
    expect((await page.request.delete(`${BE}/api/v1/teams/${team.slug}/projects/${id}`)).ok(), 'プロジェクトの後始末').toBe(true)
    await switchLanguage(page, current, original)
  }
})

test('システム管理の組織一覧の登録日と広告料金の適用開始日が、6言語それぞれの書き方で出る', async ({ page }, info) => {
  test.setTimeout(600_000)
  await loginAsOperator(page)
  const me = (await (await page.request.get(`${BE}/api/v1/users/me`)).json()) as { data: { locale: Lang | null } }
  const original = me.data.locale ?? 'ja'
  const SHAPE: Record<Lang, RegExp> = {
    ja: /^\d{4}\/\d{2}\/\d{2}$/, en: /^\d{2}\/\d{2}\/\d{4}$/, zh: /^\d{4}\/\d{2}\/\d{2}$/,
    ko: /^\d{4}\. \d{2}\. \d{2}\.$/, es: /^\d{2}\/\d{2}\/\d{4}$/, de: /^\d{2}\.\d{2}\.\d{4}$/,
  }
  const FROM: Record<Lang, string> = {
    ja: '2028/04/05', en: '04/05/2028', zh: '2028/04/05', ko: '2028. 04. 05.', es: '05/04/2028', de: '05.04.2028',
  }
  const created = await page.request.post(`${BE}/api/v1/system-admin/ad-rate-cards`, {
    data: { pricingModel: 'CPM', unitPrice: 777, minDailyBudget: 1000, effectiveFrom: '2028-04-05' },
  })
  expect(created.status(), await created.text()).toBe(201)
  const card = ((await created.json()) as { data: { id: number } }).data.id
  let current: Lang = original
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      await open(page, '/admin/organizations', lang)
      const rows = page.locator('main tbody tr')
      await expect(rows.first().getByText(SHAPE[lang])).toBeVisible({ timeout: 60_000 })
      await expect(rows.getByText(/\d{4}-\d{2}-\d{2}/)).toHaveCount(0)
      await shot(page, info, `organizations-${lang}`)

      await open(page, '/admin/ad-rate-cards', lang)
      await expect(page.locator('main tbody').getByText(FROM[lang], { exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(page.locator('main tbody').getByText(/\d{4}-\d{2}-\d{2}/)).toHaveCount(0)
      await shot(page, info, `ad-rate-cards-${lang}`)
    }
  } finally {
    expect((await page.request.delete(`${BE}/api/v1/system-admin/ad-rate-cards/${card}`)).ok(), '料金の後始末').toBe(true)
    await switchLanguage(page, current, original)
  }
})
