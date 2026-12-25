/**
 * F07.6 インシデントの状態遷移と編集 — 実機 E2E
 *
 * API モックなし。実 BE・実 FE・実ブラウザで、組織とチームの両方について次を画面から確かめる。
 *   - 管理者が報告 → 編集（説明を空にする）→ 受付 → 対応中 → 解決 →（報告者本人として）再オープン（理由必須）
 *     → 対応中 → 解決 → 確認済み → クローズ
 *   - 管理者でも報告者でもないメンバーは、URL を直打ちしても詳細を見られない
 *
 * 一般メンバーには「報告」ボタンが無いため、報告者は管理者自身にする。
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
const [common, list, form, detail] = [m.page!, m.list!, m.form!, m.detail!]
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

/** ログイン中の利用者が ADMIN を務めるチーム・組織の slug。 */
async function adminSlug(page: Page, kind: 'teams' | 'organizations'): Promise<string> {
  const res = await page.request.get(`${BE}/api/v1/me/${kind}`)
  expect(res.ok()).toBe(true)
  const scopes = ((await res.json()) as { data: { slug: string; role: string }[] }).data
  const scope = scopes.find((s) => s.role === 'ADMIN')
  expect(scope, `ADMIN を務める ${kind}`).toBeDefined()
  return scope!.slug
}

for (const kind of ['organizations', 'teams'] as const) {
  test(`${kind}: 報告から編集・再オープンを経てクローズできる`, async ({ page, browser }) => {
    await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
    const path = `/${kind}/${await adminSlug(page, kind)}/incidents`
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
      await expect(page.getByRole('heading', { name: title, exact: true })).toBeVisible()
      incidentId = new URL(page.url()).searchParams.get('incidentId')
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
