/**
 * F07.6 インシデントの状態遷移と編集 — 実機 E2E
 *
 * API モックなし。実 BE・実 FE・実ブラウザで、組織とチームの両方について次を画面から確かめる。
 *   - 管理者が報告 → 編集（説明を空にする）→ 受付 → 対応中 → 解決 →（報告者本人として）再オープン（理由必須）
 *     → 対応中 → 解決 → 確認済み → クローズ
 *   - 管理者でも報告者でもないメンバーは、URL を直打ちしても詳細を見られない
 *   - 管理者がカテゴリを無効にして、再び有効にできる（報告フォームには有効なものだけが出る）
 *   - 「変更」を連打しても、状態は1段階しか進まない
 *   - 幅360pxで、長い URL を含む詳細・編集・報告・カテゴリのダイアログが横にはみ出さない
 *   - 管理者でない報告者は、チームの詳細で編集でき、解決済みの件は「確認済み」「再オープン」だけを選べる
 *
 * 画面から通す流れの報告者は管理者自身にし、管理者でない報告者の件は API で起票する
 * （一般メンバーが画面から報告する流れは cmp-261225-2346-incident-fixes.real.spec.ts で確かめる）。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/incident-lifecycle.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { BE, PASSWORD, TEAM_ADMIN, button, messages, open } from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.setTimeout(600_000)

const MEMBER = 'e2e-user@test.mannschaft.local'
const m = messages('ja', 'incident')
const [common, list, form, detail, category] = [m.page!, m.list!, m.form!, m.detail!, m.category!]
const b = button('ja')

const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const named = (page: Page, name: string) => page.getByRole('button', { name, exact: true })

async function changeStatus(page: Page, to: string, comment?: string) {
  const dialog = page.getByRole('dialog')
  await named(page, detail.change_status!).click()
  await dialog.locator('.p-select').click()
  await page.getByRole('option', { name: to, exact: true }).click()
  const submit = dialog.getByRole('button', { name: detail.change!, exact: true })
  if (to === common.status_reopened) {
    await expect(dialog).toContainText(detail.comment_required!)
    await expect(submit).toBeDisabled()
  }
  if (comment) await dialog.getByPlaceholder(detail.status_reason!, { exact: true }).fill(comment)
  await submit.click()
  await toast(page, detail.status_changed!)
  await expect(dialog).toHaveCount(0)
  await expect(page.getByTestId('incident-status')).toHaveText(to)
  if (comment) await expect(page.getByTestId('incident-status-history')).toContainText(comment)
}

type Scope = { id: number; slug: string; role: string }
/** ログイン中の利用者が ADMIN を務めるチーム・組織。 */
async function adminScope(page: Page, kind: 'teams' | 'organizations'): Promise<Scope> {
  const res = await page.request.get(`${BE}/api/v1/me/${kind}`)
  expect(res.ok()).toBe(true)
  const scopes = ((await res.json()) as { data: Scope[] }).data
  const scope = scopes.find((s) => s.role === 'ADMIN')
  expect(scope, `ADMIN を務める ${kind}`).toBeDefined()
  return scope!
}

for (const kind of ['organizations', 'teams'] as const) {
  test(`${kind}: 報告から編集・再オープンを経てクローズできる`, async ({ page, browser }) => {
    await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
    const path = `/${kind}/${(await adminScope(page, kind)).slug}/incidents`
    const dialog = page.getByRole('dialog')
    const title = `lifecycle ${kind} ${Date.now()}`
    let incidentId: string | null = null
    let deleted = false
    try {
      await open(page, path, 'ja')
      await named(page, list.report!).click()
      await dialog.getByPlaceholder(form.title_placeholder!, { exact: true }).fill(title)
      await dialog.getByPlaceholder(form.description_placeholder!, { exact: true }).fill('報告時の説明')
      await dialog.getByRole('button', { name: list.report!, exact: true }).click()
      await toast(page, form.reported!)
      const row = page.getByRole('button').filter({ hasText: title })
      await expect(row).toContainText(common.status_reported!)
      await row.click()
      // 一覧の行にも同じ見出しがあるので、URL が変わるのを待ってから ID を読む
      await page.waitForURL(/[?&]incidentId=\d+/)
      incidentId = new URL(page.url()).searchParams.get('incidentId')
      await expect(page.getByRole('heading', { name: title, exact: true })).toBeVisible()
      await expect(page.getByTestId('incident-status')).toHaveText(common.status_reported!)

      // 編集: タイトルを変え、説明を空にする
      const edited = `${title} edited`
      await named(page, b.edit!).click()
      await expect(dialog).toContainText(form.edit_title!)
      const titleInput = dialog.getByPlaceholder(form.title_placeholder!, { exact: true })
      await expect(titleInput).toHaveValue(title)
      await titleInput.fill(edited)
      await dialog.getByPlaceholder(form.description_placeholder!, { exact: true }).fill('')
      await dialog.getByRole('button', { name: b.update!, exact: true }).click()
      await toast(page, form.updated!)
      await expect(page.getByRole('heading', { name: edited, exact: true })).toBeVisible()
      await expect(page.getByRole('main').last()).toContainText(detail.no_description!)

      await changeStatus(page, common.status_acknowledged!, '受け付けました')
      await changeStatus(page, common.status_in_progress!)
      await changeStatus(page, common.status_resolved!, '対応しました')
      await changeStatus(page, common.status_reopened!, 'まだ直っていません')
      await changeStatus(page, common.status_in_progress!)
      await changeStatus(page, common.status_resolved!)
      await changeStatus(page, common.status_confirmed!, '復旧を確認しました')
      await changeStatus(page, common.status_closed!)
      await expect(named(page, detail.change_status!)).toHaveCount(0)

      // 開き直しても、状態・説明の消去・履歴のコメントが残る
      await open(page, `${path}?incidentId=${incidentId}`, 'ja')
      await expect(page.getByTestId('incident-status')).toHaveText(common.status_closed!)
      await expect(page.getByRole('main').last()).toContainText(detail.no_description!)
      await expect(page.getByTestId('incident-status-history')).toContainText('まだ直っていません')

      // 管理者でも報告者でもないメンバー（チームには所属し、組織には属さない）
      const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
      try {
        const other = await context.newPage()
        await loginViaApi(other, { email: MEMBER, password: PASSWORD }, { apiBaseUrl: BE })
        await other.goto(`${path}?incidentId=${incidentId}`, { waitUntil: 'domcontentloaded', timeout: 180_000 })
        const notFound = other.getByText(detail.not_found!, { exact: true })
        const denied = kind === 'teams'
          ? notFound
          : notFound.or(other.getByTestId('scope-not-found')).or(other.getByText(common.org_load_failed!, { exact: true }))
        await expect(denied).toBeVisible({ timeout: 60_000 })
        await expect(other.getByText(edited)).toHaveCount(0)
      } finally {
        await context.close()
      }

      // 片付けを兼ねて、画面から削除する
      await named(page, b.delete!).click()
      await page.locator('.p-confirmdialog').getByRole('button', { name: b.delete!, exact: true }).click()
      await toast(page, detail.deleted!)
      await expect(row).toHaveCount(0)
      deleted = true
    } finally {
      if (incidentId && !deleted) {
        const res = await page.request.delete(`${BE}/api/v1/incidents/${incidentId}`)
        expect(res.ok(), `後始末: incident ${incidentId}`).toBe(true)
      }
    }
  })
}

for (const kind of ['organizations', 'teams'] as const) {
  test(`${kind}: カテゴリを無効にして、再び有効にできる`, async ({ page }) => {
    await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
    const scope = await adminScope(page, kind)
    const dialog = page.getByRole('dialog')
    const name = `lifecycle category ${kind} ${Date.now()}`
    const card = dialog.locator('div.rounded-lg.border').filter({ hasText: name })
    const openManager = async () => {
      await named(page, common.category_manage!).click()
      await expect(dialog).toContainText(common.category_manage!)
    }
    const closeDialog = async () => {
      await page.keyboard.press('Escape')
      await expect(dialog).toHaveCount(0)
    }
    const toggleActive = async () => {
      await card.locator('button:has(.pi-pencil)').click()
      await dialog.locator('.p-toggleswitch').click()
      await dialog.getByRole('button', { name: b.update!, exact: true }).click()
      await toast(page, category.updated!)
    }
    const expectSelectable = async (count: number) => {
      // 選択肢の取得が終わってから数える
      await Promise.all([
        page.waitForResponse((r) => r.url().includes('/api/v1/incidents/categories?') && r.ok()),
        named(page, list.report!).click(),
      ])
      await dialog.locator('.p-select').first().click()
      await expect(page.locator('.p-select-overlay')).toBeVisible()
      await expect(page.getByRole('option', { name, exact: true })).toHaveCount(count)
      await dialog.getByText(form.report_title!, { exact: true }).click()
      await dialog.getByRole('button', { name: b.cancel!, exact: true }).click()
      await expect(dialog).toHaveCount(0)
    }
    try {
      await open(page, `/${kind}/${scope.slug}/incidents`, 'ja')
      await openManager()
      await dialog.getByRole('button', { name: category.create_new!, exact: true }).click()
      await dialog.getByPlaceholder(category.name_placeholder!, { exact: true }).fill(name)
      await dialog.getByRole('button', { name: b.create!, exact: true }).click()
      await toast(page, category.created!)

      await toggleActive()
      await expect(card.getByText(category.inactive!, { exact: true })).toBeVisible()
      await closeDialog()
      await expectSelectable(0)

      await openManager()
      await expect(card.getByText(category.inactive!, { exact: true })).toBeVisible()
      await toggleActive()
      await expect(card).toBeVisible()
      await expect(card.getByText(category.inactive!, { exact: true })).toHaveCount(0)
      await closeDialog()
      await expectSelectable(1)
    } finally {
      const scopeType = kind === 'teams' ? 'TEAM' : 'ORGANIZATION'
      const res = await page.request.get(
        `${BE}/api/v1/incidents/categories?scopeType=${scopeType}&scopeId=${scope.id}&includeInactive=true`,
      )
      expect(res.ok(), '後始末: カテゴリの取得').toBe(true)
      for (const created of ((await res.json()) as { data: { id: number; name: string }[] }).data) {
        if (created.name !== name) continue
        const removed = await page.request.delete(`${BE}/api/v1/incidents/categories/${created.id}`)
        expect(removed.ok(), `後始末: category ${created.id}`).toBe(true)
      }
    }
  })
}

test('管理者でない報告者は、チームの詳細で編集でき、解決済みは確認済みか再オープンだけを選べる', async ({ page, browser }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = await adminScope(page, 'teams')
  const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  const reporter = await context.newPage()
  const title = `lifecycle reporter ${Date.now()}`
  let incidentId: number | null = null
  try {
    await loginViaApi(reporter, { email: MEMBER, password: PASSWORD }, { apiBaseUrl: BE })
    const created = await reporter.request.post(`${BE}/api/v1/incidents`, {
      data: { scopeType: 'TEAM', scopeId: team.id, title, priority: 'MEDIUM' },
    })
    expect(created.status(), '一般メンバーの起票').toBe(201)
    incidentId = ((await created.json()) as { data: { id: number } }).data.id
    for (const status of ['ACKNOWLEDGED', 'IN_PROGRESS', 'RESOLVED']) {
      const res = await page.request.patch(`${BE}/api/v1/incidents/${incidentId}/status`, { data: { status } })
      expect(res.ok(), status).toBe(true)
    }

    await open(reporter, `/teams/${team.slug}/incidents?incidentId=${incidentId}`, 'ja')
    await expect(reporter.getByTestId('incident-status')).toHaveText(common.status_resolved!)
    await expect(named(reporter, detail.assign!)).toHaveCount(0)
    await expect(named(reporter, b.delete!)).toHaveCount(0)

    const dialog = reporter.getByRole('dialog')
    const edited = `${title} edited`
    await named(reporter, b.edit!).click()
    const titleInput = dialog.getByPlaceholder(form.title_placeholder!, { exact: true })
    await expect(titleInput).toHaveValue(title)
    await titleInput.fill(edited)
    await dialog.getByRole('button', { name: b.update!, exact: true }).click()
    await toast(reporter, form.updated!)
    await expect(reporter.getByRole('heading', { name: edited, exact: true })).toBeVisible()

    await named(reporter, detail.change_status!).click()
    // 複数の遷移があるので、選ぶまで送れない
    await expect(dialog.getByRole('button', { name: detail.change!, exact: true })).toBeDisabled()
    await dialog.locator('.p-select').click()
    await expect(reporter.getByRole('option')).toHaveText([common.status_confirmed!, common.status_reopened!])
    await reporter.getByRole('option', { name: common.status_confirmed!, exact: true }).click()
    await dialog.getByRole('button', { name: detail.change!, exact: true }).click()
    await toast(reporter, detail.status_changed!)
    await expect(reporter.getByTestId('incident-status')).toHaveText(common.status_confirmed!)
  } finally {
    await context.close()
    if (incidentId) {
      const res = await page.request.delete(`${BE}/api/v1/incidents/${incidentId}`)
      expect(res.ok(), `後始末: incident ${incidentId}`).toBe(true)
    }
  }
})

test('「変更」を連打しても、状態は1段階しか進まない', async ({ page }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = await adminScope(page, 'teams')
  const created = await page.request.post(`${BE}/api/v1/incidents`, {
    data: { scopeType: 'TEAM', scopeId: team.id, title: `lifecycle repeat ${Date.now()}`, priority: 'MEDIUM' },
  })
  expect(created.status()).toBe(201)
  const incidentId = ((await created.json()) as { data: { id: number } }).data.id
  try {
    await open(page, `/teams/${team.slug}/incidents?incidentId=${incidentId}`, 'ja')
    const patches: string[] = []
    page.on('request', (r) => {
      if (r.method() === 'PATCH' && r.url().endsWith(`/incidents/${incidentId}/status`)) patches.push(r.url())
    })
    const dialog = page.getByRole('dialog')
    await named(page, detail.change_status!).click()
    // 管理者は受付済みとクローズを選べるので、選ぶまで送れない
    const submit = dialog.getByRole('button', { name: detail.change!, exact: true })
    await expect(submit).toBeDisabled()
    await dialog.locator('.p-select').click()
    await page.getByRole('option', { name: common.status_acknowledged!, exact: true }).click()
    await expect(submit).toBeEnabled()
    // 応答の前後と、閉じる途中のダイアログにクリックを送り続ける
    await submit.evaluate((button: HTMLElement) => new Promise<void>((resolve) => {
      let count = 0
      const timer = setInterval(() => {
        button.click()
        if (++count === 60) {
          clearInterval(timer)
          resolve()
        }
      }, 25)
    }))
    await expect(dialog).toHaveCount(0)
    await expect(page.getByTestId('incident-status')).toHaveText(common.status_acknowledged!)
    expect(patches).toHaveLength(1)
  } finally {
    const res = await page.request.delete(`${BE}/api/v1/incidents/${incidentId}`)
    expect(res.ok(), `後始末: incident ${incidentId}`).toBe(true)
  }
})

/** ページと開いているダイアログの中身が、横にはみ出していないこと。 */
async function expectNoOverflow(page: Page) {
  await expect.poll(() => page.evaluate(() =>
    [document.documentElement, ...document.querySelectorAll('.p-dialog-content')]
      .filter((e) => e.scrollWidth > e.clientWidth)
      .map((e) => `${e.tagName} ${e.className}: ${e.scrollWidth} > ${e.clientWidth}`),
  )).toEqual([])
}

for (const kind of ['organizations', 'teams'] as const) {
  test(`${kind}: 幅360pxで、詳細とダイアログが横にはみ出さない`, async ({ page }) => {
    await page.setViewportSize({ width: 360, height: 800 })
    await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
    const scope = await adminScope(page, kind)
    const longUrl = `https://example.com/${'a'.repeat(150)}`
    const title = `${Date.now()} https://example.com/${'t'.repeat(100)}`
    const created = await page.request.post(`${BE}/api/v1/incidents`, {
      data: {
        scopeType: kind === 'teams' ? 'TEAM' : 'ORGANIZATION',
        scopeId: scope.id, title, description: longUrl, priority: 'MEDIUM',
      },
    })
    expect(created.status()).toBe(201)
    const incidentId = ((await created.json()) as { data: { id: number } }).data.id
    const dialog = page.getByRole('dialog')
    const closeDialog = async () => {
      await page.keyboard.press('Escape')
      await expect(dialog).toHaveCount(0)
    }
    try {
      const changed = await page.request.patch(`${BE}/api/v1/incidents/${incidentId}/status`, {
        data: { status: 'ACKNOWLEDGED', comment: longUrl },
      })
      expect(changed.ok()).toBe(true)
      const path = `/${kind}/${scope.slug}/incidents`
      await open(page, `${path}?incidentId=${incidentId}`, 'ja')
      await expect(page.getByTestId('incident-status-history')).toContainText(longUrl)
      await expectNoOverflow(page)
      await named(page, b.edit!).click()
      await expect(dialog.getByPlaceholder(form.title_placeholder!, { exact: true })).toHaveValue(title)
      await expectNoOverflow(page)
      await closeDialog()

      await open(page, path, 'ja')
      await expect(page.getByRole('button').filter({ hasText: title })).toBeVisible()
      await expectNoOverflow(page)
      await named(page, list.report!).click()
      await expect(dialog).toContainText(form.report_title!)
      await expectNoOverflow(page)
      await closeDialog()
      await named(page, common.category_manage!).click()
      await dialog.getByRole('button', { name: category.create_new!, exact: true }).click()
      const sortOrder = dialog.locator('input[placeholder="0"]')
      await sortOrder.scrollIntoViewIfNeeded()
      await expect(sortOrder).toBeInViewport({ ratio: 1 })
      await expectNoOverflow(page)
      await closeDialog()
    } finally {
      const res = await page.request.delete(`${BE}/api/v1/incidents/${incidentId}`)
      expect(res.ok(), `後始末: incident ${incidentId}`).toBe(true)
    }
  })
}
