/**
 * シフト編集画面の i18n（日付・曜日・時間帯の書式）— 実機 E2E（CMP-260905-2214）
 *
 * 対象: シフトの枠の編集（/shift/{id}/edit）。API モックなし。
 *   - 6言語それぞれで、枠の日付・時間帯、一括作成の曜日の選択肢が、その言語の書き方で出る
 *   - 英語の画面で曜日を選んで一括作成すると、その曜日の枠だけができる
 *   - ロール横断: 一般メンバー・別チームの利用者・SYSTEM_ADMIN・未ログインは、URL を直打ちしても編集できない
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-shift-edit-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Page } from '@playwright/test'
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
/** 2027-06-07 は月曜日。 */
const FIRST_DAY = '2027-06-07'
const LAST_DAY = '2027-06-20'
const DAY: Record<Lang, string> = {
  ja: '6月7日 (月)', en: 'Mon, Jun 7', zh: '6月7日周一', ko: '6월 7일 (월)', es: 'lun, 7 jun', de: 'Mo., 7. Juni',
}
const WEEK: Record<Lang, string[]> = {
  ja: ['日', '月', '火', '水', '木', '金', '土'],
  en: ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'],
  zh: ['周日', '周一', '周二', '周三', '周四', '周五', '周六'],
  ko: ['일', '월', '화', '수', '목', '금', '토'],
  es: ['dom', 'lun', 'mar', 'mié', 'jue', 'vie', 'sáb'],
  de: ['So', 'Mo', 'Di', 'Mi', 'Do', 'Fr', 'Sa'],
}

type Team = { id: number; role: string }
type Slot = { time: { slotDate: string } }

const slotText = (lang: Lang) => messages(lang, 'shift').slot as unknown as Record<string, string>
const deleteShift = async (page: Page, id: number) =>
  expect((await page.request.delete(`${BE}/api/v1/shifts/schedules/${id}`)).ok(), 'シフトの後始末').toBe(true)
const slotDates = async (page: Page, id: number) =>
  ((await (await page.request.get(`${BE}/api/v1/shifts/schedules/${id}/slots`)).json()) as { data: Slot[] }).data.map((s) => s.time.slotDate).sort()

/** 管理者のチームに、枠が1つある希望収集中のシフト（一般メンバーにも見える）を作る。途中で失敗したら消す。 */
async function createShift(page: Page): Promise<number> {
  const teams = ((await (await page.request.get(`${BE}/api/v1/me/teams`)).json()) as { data: Team[] }).data
  const created = await page.request.post(`${BE}/api/v1/shifts/schedules?teamId=${teams.find((t) => t.role === 'ADMIN')!.id}`, {
    data: { title: `i18n-${Date.now()}`, startDate: FIRST_DAY, endDate: LAST_DAY },
  })
  expect(created.ok(), `シフトの作成 ${created.status()} ${await created.text()}`).toBe(true)
  const { id } = ((await created.json()) as { data: { id: number } }).data
  try {
    const slot = await page.request.post(`${BE}/api/v1/shifts/schedules/${id}/slots`, {
      data: { slotDate: FIRST_DAY, startTime: '09:00:00', endTime: '12:00:00', requiredCount: 1, note: null },
    })
    expect(slot.ok(), `枠の作成 ${slot.status()} ${await slot.text()}`).toBe(true)
    const moved = await page.request.post(`${BE}/api/v1/shifts/schedules/${id}/transition?status=COLLECTING`)
    expect(moved.ok(), `希望収集の開始 ${moved.status()}`).toBe(true)
    return id
  }
  catch (error) {
    await deleteShift(page, id)
    throw error
  }
}

test('6言語で日付・時間帯・曜日がその言語の書き方で出て、選んだ曜日の枠だけを作れる', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const shiftId = await createShift(page)
  let current: Lang = 'ja'
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      await open(page, `/shift/${shiftId}/edit`, lang)
      const time = lang === 'ja' ? '09:00 〜 12:00' : '09:00 – 12:00'
      const main = page.getByRole('main').last()
      await expect(main.getByText(DAY[lang], { exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(main.getByText(time, { exact: true })).toBeVisible()
      await expect(main.getByRole('button', { name: slotText(lang).editAria!.replace('{date}', DAY[lang]).replace('{time}', '09:00–12:00') })).toBeVisible()
      await shot(page, info, `${lang}-edit`)

      await main.getByRole('button', { name: slotText(lang).bulkCreate!, exact: true }).first().click()
      const dialog = page.getByRole('dialog')
      const days = dialog.locator('button.rounded-full')
      await expect(days).toHaveText(WEEK[lang])
      await expectTranslated(page, dialog, lang)
      expect(await dialog.evaluate((e) => e.scrollWidth - e.clientWidth)).toBeLessThanOrEqual(1)
      await shot(page, info, `${lang}-bulk`)

      if (lang === 'en') {
        // 表示名が変わっても、送る曜日は変わらない（火曜日を選ぶと、2週間で2枠）
        const dates = dialog.locator('input[type="date"]')
        await dates.nth(0).fill(FIRST_DAY)
        await dates.nth(1).fill(LAST_DAY)
        await days.filter({ hasText: 'Tue' }).click()
        await dialog.getByRole('button').last().click()
        await expect(dialog).toBeHidden({ timeout: 60_000 })
        expect(await slotDates(page, shiftId)).toEqual([FIRST_DAY, '2027-06-08', '2027-06-15'])
      }
    }
  }
  finally {
    const results = await Promise.allSettled([
      page.request.put(`${BE}/api/v1/users/me`, { data: { locale: 'ja' } }).then((r) => expect(r.ok(), '言語の後始末').toBe(true)),
      deleteShift(page, shiftId),
    ])
    expect(results.filter((r) => r.status === 'rejected')).toEqual([])
  }
})

test('ロール横断: 管理者以外は URL を直打ちしても枠を編集できない', async ({ page, browser }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const shiftId = await createShift(page)
  const visit = async (email: string | null) => {
    const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
    const other = await context.newPage()
    if (email) await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
    return other
  }
  const bulk = (target: Page) => target.getByRole('button', { name: slotText('ja').bulkCreate!, exact: true })
  try {
    // 管理者には操作が出る（ほかの利用者に出ないのは、読み込みの失敗などのせいではない）
    await open(page, `/shift/${shiftId}/edit`, 'ja')
    await expect(bulk(page)).toBeVisible({ timeout: 60_000 })

    const member = await visit(MEMBER)
    await open(member, `/shift/${shiftId}/edit`, 'ja')
    await expect(member.getByText(DAY.ja, { exact: true })).toBeVisible({ timeout: 60_000 })
    await expect(bulk(member)).toHaveCount(0)
    await expect(member.getByRole('button', { name: /の枠を(編集|削除)/ })).toHaveCount(0)
    await member.context().close()

    for (const email of [OUTSIDER, OPERATOR]) {
      const other = await visit(email)
      await open(other, `/shift/${shiftId}/edit`, 'ja')
      await expect(other.getByTestId('shift-load-error'), email).toBeVisible({ timeout: 60_000 })
      await expect(other.getByText(DAY.ja, { exact: true }), email).toHaveCount(0)
      await expect(bulk(other), email).toHaveCount(0)
      await other.context().close()
    }

    const visitor = await visit(null)
    await visitor.goto(`/shift/${shiftId}/edit`)
    await visitor.waitForURL(/\/login/, { timeout: 60_000 })
    await visitor.context().close()
    expect(await slotDates(page, shiftId)).toEqual([FIRST_DAY])
  }
  finally {
    await deleteShift(page, shiftId)
  }
})
