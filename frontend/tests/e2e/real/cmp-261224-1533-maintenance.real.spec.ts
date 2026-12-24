/**
 * 運営のメンテナンス予定（/admin/maintenance）— 実機 E2E（CMP-261224-1533）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 画面から読み取り専用と全面停止の予定を1件ずつ作成でき、一覧に訳で出る（ja / en）
 *   - 編集で日時が埋まっており、タイトルだけ変えて保存しても日時が変わらない
 *   - 削除は確認でキャンセルすると残り、承諾すると消える
 *   - 入力が足りないと送られず、欄のそばに理由が出る
 *   - ロール横断: 一般ユーザー・チーム ADMIN・未ログインは URL 直打ちで入れない
 *
 * 開始・完了は、完了した予定を消す手段が無いため、単体テスト（tests/unit/pages/admin/maintenance.spec.ts と
 * platform-i18n.spec.ts）で確かめる。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-261224-1533-maintenance.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Page } from '@playwright/test'
import {
  BE, button, denyDirectAccess, loginAsOperator, messages, open, shot, switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(300_000)

const PATH = '/api/v1/system-admin/maintenance-schedules'
const API = `${BE}${PATH}`
const RUN = `cmp1533-${Date.now().toString(36)}`
const STARTS_AT = '2099-01-01T10:15'
const ENDS_AT = '2099-01-01T12:45'

type Schedule = { id: number; title: string; mode: string; status: string; startsAt: string; endsAt: string }

const ja = messages('ja', 'admin_platform').maintenance!
const jaButton = button('ja')

async function mySchedules(page: Page): Promise<Schedule[]> {
  const res = await page.request.get(API)
  expect(res.ok()).toBe(true)
  return ((await res.json()) as { data: Schedule[] }).data.filter((s) => s.title.startsWith(RUN))
}

/** この実行で作った予定だけを消す。 */
async function cleanUp(page: Page): Promise<void> {
  for (const s of await mySchedules(page)) expect((await page.request.delete(`${API}/${s.id}`)).ok()).toBe(true)
  expect(await mySchedules(page)).toEqual([])
}

const rowOf = (page: Page, title: string) => page.locator('main tbody tr', { hasText: title })
const written = (page: Page, method: string) =>
  page.waitForResponse((r) => new URL(r.url()).pathname.startsWith(PATH) && r.request().method() === method)

async function openCreate(page: Page) {
  await page.getByRole('button', { name: ja.create_new!, exact: true }).click()
  const dialog = page.getByRole('dialog', { name: ja.dialog_create_title! })
  await expect(dialog).toBeVisible()
  return dialog
}

test('SYSTEM_ADMIN: 予定を画面から作成・編集・削除できる', async ({ page }, info) => {
  await loginAsOperator(page)
  let current: Lang = 'ja'
  try {
    await switchLanguage(page, 'ja', 'ja')
    await open(page, '/admin/maintenance', 'ja')
    await expect(page.getByRole('heading', { name: ja.title!, exact: true })).toBeVisible({ timeout: 60_000 })

    // 作成: 読み取り専用は選び、全面停止は初期値のまま送る
    const created = { READ_ONLY: `${RUN}-ro`, MAINTENANCE: `${RUN}-full` }
    for (const [mode, title] of Object.entries(created)) {
      const dialog = await openCreate(page)
      await expect(dialog.locator('.p-select')).toContainText(ja.mode_maintenance!)
      if (mode === 'READ_ONLY') {
        await dialog.locator('.p-select').click()
        await expect(page.getByRole('option')).toHaveText([ja.mode_read_only!, ja.mode_maintenance!])
        await page.getByRole('option', { name: ja.mode_read_only!, exact: true }).click()
      }
      await dialog.getByLabel(ja.field_title!, { exact: true }).fill(title)
      await dialog.getByLabel(ja.field_starts_at!, { exact: true }).fill(STARTS_AT)
      await dialog.getByLabel(ja.field_ends_at!, { exact: true }).fill(ENDS_AT)
      const [response] = await Promise.all([
        written(page, 'POST'),
        dialog.getByRole('button', { name: jaButton.create!, exact: true }).click(),
      ])
      expect(response.status()).toBe(201)
      expect(((await response.json()) as { data: Schedule }).data).toMatchObject({ title, mode, status: 'SCHEDULED' })
      await expect(dialog).toBeHidden()
    }
    expect(await mySchedules(page)).toHaveLength(2)

    // 一覧: モードと状態が利用者の言語で出る
    for (const lang of ['ja', 'en'] as const) {
      const w = messages(lang, 'admin_platform').maintenance!
      if (lang !== current) {
        await switchLanguage(page, current, lang)
        current = lang
        await open(page, '/admin/maintenance', lang)
      }
      for (const [title, mode] of [[created.READ_ONLY, w.mode_read_only!], [created.MAINTENANCE, w.mode_maintenance!]]) {
        await expect(rowOf(page, title!).locator('td').nth(1)).toHaveText(mode!, { timeout: 60_000 })
        await expect(rowOf(page, title!).locator('td').nth(2)).toHaveText(w.status_scheduled!)
      }
      await shot(page, info, `list-${lang}`)
    }
    await switchLanguage(page, current, 'ja')
    current = 'ja'
    await open(page, '/admin/maintenance', 'ja')

    // 編集: 日時が埋まっており、タイトルだけ変えても日時は変わらない
    const before = (await mySchedules(page)).find((s) => s.title === created.READ_ONLY)!
    await rowOf(page, created.READ_ONLY).getByRole('button', { name: jaButton.edit!, exact: true }).click()
    const editDialog = page.getByRole('dialog', { name: ja.dialog_edit_title! })
    await expect(editDialog.getByLabel(ja.field_starts_at!, { exact: true })).toHaveValue(STARTS_AT)
    await expect(editDialog.getByLabel(ja.field_ends_at!, { exact: true })).toHaveValue(ENDS_AT)
    await shot(page, info, 'edit-dialog')
    const renamed = `${RUN}-renamed`
    await editDialog.getByLabel(ja.field_title!, { exact: true }).fill(renamed)
    const [updated] = await Promise.all([
      written(page, 'PUT'),
      editDialog.getByRole('button', { name: jaButton.update!, exact: true }).click(),
    ])
    expect(updated.status()).toBe(200)
    await expect(editDialog).toBeHidden()
    const after = (await mySchedules(page)).find((s) => s.id === before.id)!
    expect(after).toMatchObject({
      title: renamed, mode: 'READ_ONLY', startsAt: before.startsAt, endsAt: before.endsAt,
    })

    // 削除: キャンセルすると残り、承諾すると消える
    const row = rowOf(page, renamed)
    const confirmDialog = page.getByRole('alertdialog')
    await row.getByRole('button', { name: jaButton.delete!, exact: true }).click()
    await expect(confirmDialog).toContainText(renamed)
    await shot(page, info, 'delete-confirm')
    await confirmDialog.getByRole('button', { name: jaButton.cancel!, exact: true }).click()
    await expect(confirmDialog).toBeHidden()
    expect(await mySchedules(page)).toHaveLength(2)
    await row.getByRole('button', { name: jaButton.delete!, exact: true }).click()
    const [deleted] = await Promise.all([
      written(page, 'DELETE'),
      confirmDialog.getByRole('button', { name: jaButton.delete!, exact: true }).click(),
    ])
    expect(deleted.ok()).toBe(true)
    await expect(row).toHaveCount(0)
    expect((await mySchedules(page)).map((s) => s.title)).toEqual([created.MAINTENANCE])
  } finally {
    // 言語の戻しが失敗しても、作った予定は必ず消す
    try {
      await cleanUp(page)
    } finally {
      if (current !== 'ja') await switchLanguage(page, current, 'ja')
    }
  }
})

test('SYSTEM_ADMIN: 入力が足りないと送られず、欄のそばに理由が出る', async ({ page }, info) => {
  await loginAsOperator(page)
  const posts: string[] = []
  page.on('request', (r) => { if (r.method() === 'POST' && r.url().includes(PATH)) posts.push(r.url()) })
  try {
    await open(page, '/admin/maintenance', 'ja')
    const dialog = await openCreate(page)
    const create = dialog.getByRole('button', { name: jaButton.create!, exact: true })
    await create.click()
    for (const [id, field] of [
      ['title', ja.field_title!], ['starts-at', ja.field_starts_at!], ['ends-at', ja.field_ends_at!],
    ]) {
      await expect(dialog.locator(`#maintenance-${id}-error`)).toHaveText(ja.error_required!.replace('{field}', field!))
    }
    await shot(page, info, 'required')
    await dialog.getByLabel(ja.field_title!, { exact: true }).fill(`${RUN}-invalid`)
    await dialog.getByLabel(ja.field_starts_at!, { exact: true }).fill(ENDS_AT)
    await dialog.getByLabel(ja.field_ends_at!, { exact: true }).fill(STARTS_AT)
    await create.click()
    await expect(dialog.locator('#maintenance-title-error')).toHaveCount(0)
    await expect(dialog.locator('#maintenance-ends-at-error')).toHaveText(ja.error_period!)
    await expect(dialog).toBeVisible()
    expect(posts).toEqual([])
    expect(await mySchedules(page)).toEqual([])
  } finally {
    await cleanUp(page)
  }
})

denyDirectAccess({ '/admin/maintenance': ja.title! })
