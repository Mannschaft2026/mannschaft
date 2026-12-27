/**
 * 運営の季節壁紙管理画面 — 実機 E2E（CMP-261224-1648）
 *
 * API モックなし。対象操作はすべて画面から行い、API はログイン・閉鎖キーの切替・後始末だけに使う。
 * 画像は画面から S3 互換ストレージへ直接 PUT するので、BE にストレージの接続先を設定して実行する。
 * 閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED を切り替えるため、専用の BE・DB でだけ流す。
 */
import { randomBytes } from 'node:crypto'
import { expect, test, type Page } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import { BE, denyDirectAccess, loginAsOperator, messages, open, setExtendedScope, shot } from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(240_000)

const m = messages('ja', 'admin_catalog').seasonal_wallpapers!
const API = `${BE}/api/v1/system-admin/template-wallpapers`

const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const card = (page: Page, name: string) => page.locator('main .grid > div', { hasText: name })
const imageLoaded = (page: Page, name: string) =>
  expect.poll(() => card(page, name).locator('img').evaluate((el) => (el as HTMLImageElement).naturalWidth)).toBeGreaterThan(0)

/** 画面から操作できる大きさの PNG を、ブラウザの canvas で作る（圧縮が効かない乱数の模様）。 */
async function makePng(page: Page): Promise<Buffer> {
  const seed = [...randomBytes(4)]
  const b64 = await page.evaluate(([s]) => {
    const c = document.createElement('canvas')
    c.width = 640
    c.height = 360
    const g = c.getContext('2d')!
    const d = g.createImageData(640, 360)
    let x = s! + 1
    for (let i = 0; i < d.data.length; i++) {
      x = (x * 1103515245 + 12345) % 2147483648
      d.data[i] = i % 4 === 3 ? 255 : x % 256
    }
    g.putImageData(d, 0, 0)
    return c.toDataURL('image/png').split(',')[1]!
  }, seed)
  return Buffer.from(b64, 'base64')
}

test('SYSTEM_ADMIN: 大きい画像で作成し、非公開・再公開・削除ができる', async ({ page }, info) => {
  const name = `実機確認 ${Date.now().toString(36)}`
  await loginAsOperator(page)
  await setExtendedScope(page, true)
  try {
    await page.goto('/system-admin', { waitUntil: 'domcontentloaded' })
    await waitForHydration(page)
    await page.locator('main a[href="/admin/seasonal-wallpapers"]').first().click()
    await expect(page.getByRole('heading', { name: m.title!, exact: true })).toBeVisible({ timeout: 60_000 })

    // 必須項目を入れずに送ると、理由を示して止める
    await page.getByRole('button', { name: m.create_new!, exact: true }).click()
    const dialog = page.getByRole('dialog', { name: m.dialog_title! })
    await dialog.getByRole('button', { name: '作成', exact: true }).click()
    for (const id of ['wallpaper-name-error', 'wallpaper-image-error', 'wallpaper-slug-error']) {
      await expect(dialog.getByTestId(id)).toBeVisible()
    }
    // 対応しない形式は断る
    await dialog.locator('input[type="file"]').setInputFiles({ name: 'a.gif', mimeType: 'image/gif', buffer: Buffer.from('GIF89a') })
    await expect(dialog.getByTestId('wallpaper-image-error')).toHaveText(m.image_type_invalid!)
    // 拡張子と種類だけ PNG で、中身が画像でないファイルも断る
    await dialog.locator('input[type="file"]').setInputFiles({ name: 'fake.png', mimeType: 'image/png', buffer: Buffer.from('not an image') })
    await expect(dialog.getByTestId('wallpaper-image-error')).toHaveText(m.image_type_invalid!)
    await expect(dialog.locator('img')).toHaveCount(0)
    await shot(page, info, 'required')

    const png = await makePng(page)
    expect(png.length).toBeGreaterThan(100_000)
    await dialog.locator('#wallpaper-name').fill(name)
    await dialog.locator('input[type="file"]').setInputFiles({ name: 'a.png', mimeType: 'image/png', buffer: png })
    await dialog.getByTestId('wallpaper-slug').click()
    await page.getByRole('option', { name: 'family', exact: true }).click()
    await shot(page, info, 'create')
    const sent = page.waitForRequest((r) => r.url() === API && r.method() === 'POST')
    await dialog.getByRole('button', { name: '作成', exact: true }).click()
    // DB へは data URL ではなくキーを送る
    expect((await sent).postDataJSON().imageUrl).not.toMatch(/^(data|blob|https?):/)
    await toast(page, m.created!)
    await imageLoaded(page, name)
    await shot(page, info, 'list')

    // 非公開にしても消えず、再読込後に再公開できる
    await card(page, name).getByRole('switch').click()
    await toast(page, m.unpublish_done!)
    await open(page, '/admin/seasonal-wallpapers', 'ja')
    await expect(card(page, name).getByText(m.unpublished!, { exact: true })).toBeVisible({ timeout: 60_000 })
    await expect(card(page, name).getByRole('switch')).not.toBeChecked()
    await imageLoaded(page, name)
    await card(page, name).getByRole('switch').click()
    await toast(page, m.publish_done!)
    await expect(card(page, name).getByText(m.published!, { exact: true })).toBeVisible()

    // 削除は確認を挟む
    await card(page, name).getByTestId('wallpaper-delete').click()
    const confirm = page.getByRole('alertdialog', { name: m.delete_confirm_header! })
    await expect(confirm).toContainText(name)
    await shot(page, info, 'delete')
    await confirm.locator('.p-confirmdialog-reject-button').click()
    await expect(card(page, name)).toHaveCount(1)
    await card(page, name).getByTestId('wallpaper-delete').click()
    // 連打しても削除は 1 回だけ送る
    const deletes: string[] = []
    page.on('request', (r) => { if (r.method() === 'DELETE') deletes.push(r.url()) })
    await confirm.locator('.p-confirmdialog-accept-button').dblclick()
    await toast(page, m.deleted!)
    await expect(card(page, name)).toHaveCount(0)
    expect(deletes).toHaveLength(1)
    await expect(page.locator('.p-toast').getByText(m.delete_failed!, { exact: true })).toHaveCount(0)
  } finally {
    const list = (await (await page.request.get(API)).json()) as { data: { id: number; name: string }[] }
    for (const w of list.data.filter((x) => x.name === name)) {
      expect.soft((await page.request.delete(`${API}/${w.id}`)).ok()).toBe(true)
    }
  }
})

test('SYSTEM_ADMIN: 先行リリースの閉鎖中はリンクが出ず、URL 直打ちでも画面を開かない', async ({ page }, info) => {
  await loginAsOperator(page)
  await setExtendedScope(page, false)
  try {
    await page.goto('/system-admin', { waitUntil: 'domcontentloaded' })
    await waitForHydration(page)
    await expect(page.locator('main a[href="/admin/templates"]').first()).toBeVisible({ timeout: 60_000 })
    const calls: string[] = []
    page.on('request', (r) => { if (/\/api\/v1\/system-admin\/(template-wallpapers|storage-(plans|usage))/.test(r.url())) calls.push(r.url()) })
    for (const path of ['/admin/seasonal-wallpapers', '/admin/storage-plans']) {
      await expect(page.locator(`a[href="${path}"]`)).toHaveCount(0)
    }
    for (const [path, title] of [
      ['/admin/seasonal-wallpapers', m.title!],
      ['/admin/storage-plans', messages('ja', 'admin_catalog').storage_plans!.title!],
    ] as const) {
      await page.goto(path, { waitUntil: 'domcontentloaded' })
      await page.waitForTimeout(4_000)
      await expect(page.getByRole('heading', { name: title, exact: true })).toHaveCount(0)
      await shot(page, info, `closed${path.replaceAll('/', '-')}`)
    }
    expect(calls).toEqual([])
  } finally {
    await setExtendedScope(page, true)
  }
})

denyDirectAccess({ '/admin/seasonal-wallpapers': m.title! })
