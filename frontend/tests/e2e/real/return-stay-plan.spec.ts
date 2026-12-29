import { test, expect, type Page } from '@playwright/test'
import { waitForHydration, waitForSpinnerGone } from '../helpers/wait'

/**
 * chromium-real で実BE・実DBを使う。FEATURE_EXTENDED_SCOPE_ENABLED を開き、個人の帰省・滞在予定を表示しておく。
 * テスト利用者は未終了の予定が20件未満で、先頭の所属チームに共有でき、メンバー一覧の1ページ目に本人がいること。
 * CMP-261123-1334/1335 の検証時は専用BEの JVM を -Duser.timezone=UTC で新規起動し、
 * 初回の DB 接続がプールから入れ替わる前に実行する。ブラウザの時刻帯は Asia/Tokyo のまま。
 */
test.describe.configure({ mode: 'serial' })
test.setTimeout(120_000)

function japanDate(offsetDays: number): string {
  const date = new Date(Date.now() + offsetDays * 24 * 60 * 60 * 1000)
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Tokyo',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).formatToParts(date)
  const values = Object.fromEntries(parts.map(({ type, value }) => [type, value]))
  return `${values.year}-${values.month}-${values.day}`
}

async function showSchedule(page: Page): Promise<void> {
  await waitForHydration(page)
  await waitForSpinnerGone(page)
  const personal = page.getByTestId('scope-segment-PERSONAL')
  if (await personal.getAttribute('aria-selected') === 'false') await personal.click()
  const schedule = page.locator('#personal-dashboard-section-button-schedule')
  if (await schedule.getAttribute('aria-expanded') === 'false') await schedule.click()
  await expect(page.getByTestId('return-stay-plan-add')).toBeVisible({ timeout: 30_000 })
}

async function expectSavedDates(page: Page, planId: string, startDate: string, endDate: string): Promise<void> {
  // 保存応答には永続化前の値が残り得るので、別リクエストで本人の予定を読み直す。
  const response = await page.request.get(`/api/v1/me/return-stay-plans/${planId}`)
  expect(response.status(), '本人の予定詳細は200').toBe(200)
  expect(await response.json()).toMatchObject({ data: { id: planId, startDate, endDate } })

  const card = page.getByTestId(`return-stay-plan-${planId}`)
  const period = `${startDate}–${endDate}`
  await expect(card).toContainText(period)
  await page.reload({ waitUntil: 'domcontentloaded' })
  await showSchedule(page)
  await expect(card).toBeVisible()
  await expect(card).toContainText(period)
}

test('F02.11: 作成・終了日だけの更新で日付がずれず、詳細確認・削除できる', async ({ page }) => {
  const startDate = japanDate(3)
  const endDate = japanDate(10)
  const updatedEndDate = japanDate(12)
  let planId: string | undefined

  try {
    const teamsResponse = await page.request.get('/api/v1/me/teams')
    expect(teamsResponse.status(), '/me/teamsは200').toBe(200)
    const teamsBody = await teamsResponse.json() as { data?: Array<{ id: number; slug: string }> }
    const team = teamsBody.data?.[0]
    expect(team, 'seed済みの所属チームが必要').toBeTruthy()

    await page.goto('/dashboard', { waitUntil: 'domcontentloaded' })
    await showSchedule(page)
    await page.getByTestId('return-stay-plan-add').click()
    const editDialog = page.locator('.return-stay-edit-dialog')
    await page.locator('#return-stay-prefecture').selectOption('13')
    await page.locator('#return-stay-start').fill(startDate)
    await page.locator('#return-stay-end').fill(endDate)
    await editDialog.locator('select[multiple]').selectOption(String(team!.id))

    const createResponsePromise = page.waitForResponse((response) =>
      response.request().method() === 'POST' && new URL(response.url()).pathname === '/api/v1/me/return-stay-plans',
    )
    await editDialog.getByRole('button', { name: /保存|Save/ }).click()
    const createResponse = await createResponsePromise
    expect(createResponse.status(), '作成は201').toBe(201)
    const created = await createResponse.json() as { data: { id: string } }
    expect(created.data.id, '作成応答にplan idが必要').toBeTruthy()
    planId = created.data.id
    await expectSavedDates(page, planId, startDate, endDate)

    const planCard = page.getByTestId(`return-stay-plan-${planId}`)
    const editButton = planCard.getByRole('button', { name: /編集|Edit/ })
    await expect(editButton).toBeVisible()
    await editButton.click()
    await expect(page.locator('#return-stay-start')).toHaveValue(startDate)
    await expect(page.locator('#return-stay-end')).toHaveValue(endDate)
    const selectedTeamIds = await editDialog.locator('select[multiple]').evaluate((select) =>
      Array.from((select as HTMLSelectElement).selectedOptions).map((option) => option.value),
    )
    expect(selectedTeamIds).toContain(String(team!.id))
    await page.locator('#return-stay-end').fill(updatedEndDate)
    const updateResponsePromise = page.waitForResponse((response) =>
      response.request().method() === 'PUT' && new URL(response.url()).pathname === `/api/v1/me/return-stay-plans/${planId}`,
    )
    await editDialog.getByRole('button', { name: /保存|Save/ }).click()
    const updateResponse = await updateResponsePromise
    expect(updateResponse.status(), '更新は200').toBe(200)
    await expectSavedDates(page, planId, startDate, updatedEndDate)
    expect(updateResponse.request().postDataJSON(), '更新時に開始日と共有先を保持すること').toMatchObject({
      startDate,
      endDate: updatedEndDate,
      teamIds: [team!.id],
    })

    await page.goto(`/teams/${team!.slug}/members`, { waitUntil: 'domcontentloaded' })
    await waitForHydration(page)
    await waitForSpinnerGone(page)
    const updatedPeriod = `${startDate}–${updatedEndDate}`
    const planPill = page.getByTestId(`return-stay-member-plan-${planId}`)
    await expect(planPill).toBeVisible({ timeout: 30_000 })
    await expect(planPill).toHaveText(updatedPeriod)
    await planPill.click()
    const detailDialog = page.locator('.return-stay-detail-dialog')
    await expect(detailDialog).toBeVisible()
    await expect(detailDialog.getByText(updatedPeriod, { exact: true })).toBeVisible()
    await detailDialog.locator('dl > button').click()

    await page.goto('/dashboard', { waitUntil: 'domcontentloaded' })
    await showSchedule(page)
    await expect(planCard).toContainText(updatedPeriod)
    page.once('dialog', (dialog) => dialog.accept())
    const deleteResponsePromise = page.waitForResponse((response) =>
      response.request().method() === 'DELETE' && new URL(response.url()).pathname === `/api/v1/me/return-stay-plans/${planId}`,
    )
    await planCard.getByRole('button', { name: /削除|Delete/ }).click()
    const deleteResponse = await deleteResponsePromise
    expect(deleteResponse.status(), '削除は204').toBe(204)
    planId = undefined
  }
  finally {
    if (planId) {
      const cleanupResponse = await page.request.delete(`/api/v1/me/return-stay-plans/${planId}`)
      expect([204, 404], `cleanupは204または既削除404（実際: ${cleanupResponse.status()}）`).toContain(cleanupResponse.status())
    }
  }
})

test('F02.11: 未認証では保護されたdashboardからloginへ遷移する', async ({ browser }) => {
  const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  const page = await context.newPage()
  try {
    await page.goto('/dashboard', { waitUntil: 'domcontentloaded' })
    await page.waitForURL((url) => url.pathname.includes('/login'), { timeout: 30_000 })
    expect(page.url()).toContain('/login')
  }
  finally {
    await context.close()
  }
})
