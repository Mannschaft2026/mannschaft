/**
 * 運営のメンテナンス予定（/admin/maintenance）— 実機 E2E（CMP-261224-1533）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 画面から読み取り専用と完全メンテナンスの予定を1件ずつ作成でき、一覧に訳で出る（ja / en）
 *   - 編集で日時が埋まっており、タイトルだけ変えて保存しても日時が変わらない
 *   - 削除は確認でキャンセルすると残り、承諾すると消える
 *   - 作成と削除の承諾をダブルクリックしても、要求は1回しか飛ばない
 *   - スマートフォンの幅で、日時欄が縦に並んで値が切れず、一覧のボタンなどが折れない
 *   - 一覧が6言語とも、PC とスマートフォンの幅でモード名を1行に収め、PC の幅でタイトル列が潰れない
 *   - モードの選択肢に説明が付き、説明が長い言語でも選択肢の枠が欄からはみ出さない
 *   - 入力が足りないと送られず、欄のそばに理由が出る
 *   - ロール横断: 一般ユーザー・チーム ADMIN・未ログインは URL 直打ちで入れない
 *
 * 開始・完了は、完了した予定を消す手段が無いため、単体テスト（tests/unit/pages/admin/maintenance.spec.ts と
 * platform-i18n.spec.ts）で確かめる。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-261224-1533-maintenance.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Locator, type Page } from '@playwright/test'
import {
  BE, button, denyDirectAccess, LANGS, loginAsOperator, messages, open, shot, switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(300_000)

const PATH = '/api/v1/system-admin/maintenance-schedules'
const API = `${BE}${PATH}`
const RUN = `cmp1533-${Date.now().toString(36)}`
const STARTS_AT = '2099-02-01T10:15'
const ENDS_AT = '2099-02-01T12:45'
/** 期間が重なる予定は登録できない（ADMIN_012）ので、2つのモードを並べるときは続きの時間にする。 */
const PERIODS = {
  READ_ONLY: { startsAt: STARTS_AT, endsAt: ENDS_AT },
  MAINTENANCE: { startsAt: ENDS_AT, endsAt: '2099-02-01T14:45' },
}
const MODES = ['READ_ONLY', 'MAINTENANCE'] as const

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

/** ダイアログの開く動き（拡大）が終わるまで待つ。途中で測ると、欄ごとに違う時点の位置になる。 */
const settled = (dialog: Locator) =>
  expect.poll(() => dialog.evaluate((el) =>
    // 動きが始まる前の縮んだ状態も、見た目の幅が本来の幅と違うことで見分ける
    el.getAnimations().length === 0
    && Math.abs(el.getBoundingClientRect().width - (el as HTMLElement).offsetWidth) < 1,
  )).toBe(true)

/** 文言が何行に折り返して描かれているか。 */
const lineCount = (text: Locator) =>
  text.evaluate((el) => {
    const range = document.createRange()
    range.selectNodeContents(el)
    return new Set([...range.getClientRects()].map((r) => Math.round(r.top))).size
  })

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

    // 作成: 読み取り専用は選び、完全メンテナンスは初期値のまま送る
    const created = { READ_ONLY: `${RUN}-ro`, MAINTENANCE: `${RUN}-full` }
    for (const mode of MODES) {
      const title = created[mode]
      const dialog = await openCreate(page)
      await expect(dialog.locator('.p-select')).toContainText(ja.mode_maintenance!)
      if (mode === 'READ_ONLY') {
        await dialog.locator('.p-select').click()
        // 選択肢ごとに、利用者に何が起きるかの説明が付く
        await expect(page.getByRole('option')).toHaveText([
          `${ja.mode_read_only}${ja.mode_read_only_description}`,
          `${ja.mode_maintenance}${ja.mode_maintenance_description}`,
        ])
        await shot(page, info, 'mode-options')
        await page.getByRole('option', { name: ja.mode_read_only!, exact: true }).click()
        await expect(dialog.getByText(ja.mode_read_only_description!, { exact: true })).toBeVisible()
      }
      await dialog.getByLabel(ja.field_title!, { exact: true }).fill(title)
      await dialog.getByLabel(ja.field_starts_at!, { exact: true }).fill(PERIODS[mode].startsAt)
      await dialog.getByLabel(ja.field_ends_at!, { exact: true }).fill(PERIODS[mode].endsAt)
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
    await settled(editDialog)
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
    await settled(confirmDialog)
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
    await settled(dialog)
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

test('SYSTEM_ADMIN: 作成と削除の承諾をダブルクリックしても1回しか送られない', async ({ page }) => {
  await loginAsOperator(page)
  const sent: string[] = []
  page.on('request', (r) => {
    if (new URL(r.url()).pathname.startsWith(PATH) && r.method() !== 'GET' && r.method() !== 'OPTIONS') sent.push(r.method())
  })
  try {
    await open(page, '/admin/maintenance', 'ja')
    const title = `${RUN}-double`
    const dialog = await openCreate(page)
    await dialog.getByLabel(ja.field_title!, { exact: true }).fill(title)
    await dialog.getByLabel(ja.field_starts_at!, { exact: true }).fill(STARTS_AT)
    await dialog.getByLabel(ja.field_ends_at!, { exact: true }).fill(ENDS_AT)
    await dialog.getByRole('button', { name: jaButton.create!, exact: true }).dblclick({ delay: 50 })
    await expect(dialog).toBeHidden()
    await expect(rowOf(page, title)).toHaveCount(1)
    expect(await mySchedules(page)).toHaveLength(1)
    expect(sent).toEqual(['POST'])

    await rowOf(page, title).getByRole('button', { name: jaButton.delete!, exact: true }).click()
    const confirmDialog = page.getByRole('alertdialog')
    await confirmDialog.getByRole('button', { name: jaButton.delete!, exact: true }).dblclick({ delay: 50 })
    await expect(rowOf(page, title)).toHaveCount(0)
    await expect(confirmDialog).toBeHidden()
    expect(sent).toEqual(['POST', 'DELETE'])
  } finally {
    await cleanUp(page)
  }
})

test('SYSTEM_ADMIN: 一覧は6言語とも、モード名が1行に収まり、PC の幅でタイトルが読める', async ({ page }) => {
  await loginAsOperator(page)
  let current: Lang = 'ja'
  try {
    const title = `${RUN}-lines`
    for (const mode of MODES) {
      const created = await page.request.post(API, {
        data: { title, message: '', mode, ...PERIODS[mode] },
      })
      expect(created.status()).toBe(201)
    }
    for (const lang of LANGS) {
      await page.setViewportSize({ width: 1280, height: 720 })
      await switchLanguage(page, current, lang)
      current = lang
      await open(page, '/admin/maintenance', lang)
      const w = messages(lang, 'admin_platform').maintenance!
      for (const [width, height] of [[1280, 720], [1024, 768], [390, 844]] as const) {
        await page.setViewportSize({ width, height })
        for (const mode of [w.mode_read_only!, w.mode_maintenance!]) {
          const cell = rowOf(page, title).getByRole('cell', { name: mode, exact: true })
          await expect(cell).toBeVisible({ timeout: 60_000 })
          expect.soft(await lineCount(cell), `${lang} ${width}px ${mode}`).toBe(1)
        }
        const row = rowOf(page, title).first()
        const start = row.getByRole('button', { name: w.start!, exact: true }).locator('.p-button-label')
        expect.soft(await lineCount(start), `${lang} ${width}px ${w.start}`).toBe(1)
        // 状態の列は、見出しも札も縦に割れない
        for (const text of [
          page.locator('.p-datatable-table-container thead th').nth(2).locator('.p-datatable-column-title'),
          row.getByText(w.status_scheduled!, { exact: true }),
        ]) {
          expect.soft(await lineCount(text), `${lang} ${width}px 状態の列`).toBe(1)
        }
        if (width >= 1024) {
          // ほかの列に押されてタイトル列が潰れない
          const titleBox = (await row.locator('td').first().boundingBox())!
          expect.soft(titleBox.width, `${lang} ${width}px タイトル列の幅`).toBeGreaterThanOrEqual(160)
        }
        if (width === 1280) {
          // 操作列は横に送らなくても見えている
          const wrapBox = (await page.locator('.p-datatable-table-container').boundingBox())!
          const deleteBox = (await row.getByRole('button', { name: button(lang).delete!, exact: true }).boundingBox())!
          expect.soft(deleteBox.x + deleteBox.width, `${lang} 削除ボタンの右端`).toBeLessThanOrEqual(wrapBox.x + wrapBox.width)
        }
        expect(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)).toBeLessThanOrEqual(0)
      }
    }
  } finally {
    // 言語の戻しが失敗しても、作った予定は必ず消す
    try {
      await cleanUp(page)
    } finally {
      await page.setViewportSize({ width: 1280, height: 720 })
      if (current !== 'ja') await switchLanguage(page, current, 'ja')
    }
  }
})

test('SYSTEM_ADMIN: モードの説明が長い言語でも、選択肢の枠が欄からはみ出さない', async ({ page }) => {
  await loginAsOperator(page)
  let current: Lang = 'ja'
  try {
    for (const lang of ['es', 'de'] as const) {
      await page.setViewportSize({ width: 1280, height: 800 })
      await switchLanguage(page, current, lang)
      current = lang
      await open(page, '/admin/maintenance', lang)
      const w = messages(lang, 'admin_platform').maintenance!
      await page.getByRole('button', { name: w.create_new!, exact: true }).click()
      const dialog = page.getByRole('dialog', { name: w.dialog_create_title! })
      await settled(dialog)
      for (const [width, height] of [[1280, 800], [360, 800]] as const) {
        await page.setViewportSize({ width, height })
        await dialog.locator('.p-select').click()
        const overlay = page.locator('.p-select-overlay')
        await settled(overlay)
        const field = (await dialog.locator('.p-select').boundingBox())!
        const box = (await overlay.boundingBox())!
        expect.soft(box.width, `${lang} ${width}px 選択肢の枠の幅`).toBeLessThanOrEqual(field.width + 1)
        for (const option of await page.getByRole('option').all()) {
          expect.soft(await option.evaluate((el) => el.scrollWidth - el.clientWidth), `${lang} ${width}px 切れ`).toBe(0)
        }
        await dialog.locator('.p-select').click()
        await expect(overlay).toBeHidden()
      }
    }
  } finally {
    await page.setViewportSize({ width: 1280, height: 800 })
    if (current !== 'ja') await switchLanguage(page, current, 'ja')
  }
})

test('SYSTEM_ADMIN: スマートフォンの幅で日時欄と一覧が読める', async ({ page }, info) => {
  await page.setViewportSize({ width: 360, height: 800 })
  await loginAsOperator(page)
  try {
    const title = `${RUN}-mobile`
    const created = await page.request.post(API, {
      data: { title, message: '', mode: 'READ_ONLY', startsAt: STARTS_AT, endsAt: ENDS_AT },
    })
    expect(created.status()).toBe(201)
    await open(page, '/admin/maintenance', 'ja')
    const row = rowOf(page, title)
    await expect(row).toBeVisible({ timeout: 60_000 })

    for (const width of [360, 390]) {
      await page.setViewportSize({ width, height: width === 360 ? 800 : 844 })
      // ページ全体は横に伸びず、文言は1行に収まる
      expect(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)).toBeLessThanOrEqual(0)
      const texts = [
        page.getByRole('button', { name: ja.create_new!, exact: true }).locator('.p-button-label'),
        row.getByRole('button', { name: ja.start!, exact: true }).locator('.p-button-label'),
        row.getByText(ja.mode_read_only!, { exact: true }),
        row.getByText(ja.status_scheduled!, { exact: true }),
      ]
      for (const text of texts) expect(await lineCount(text), await text.innerText()).toBe(1)
      // 横に送り切ってもタイトルは見えている
      await row.getByRole('button', { name: jaButton.delete!, exact: true }).scrollIntoViewIfNeeded()
      const titleBox = (await row.locator('td').first().boundingBox())!
      expect(titleBox.x).toBeGreaterThanOrEqual(0)
      expect(titleBox.x + titleBox.width).toBeLessThanOrEqual(width)
      await shot(page, info, `mobile-list-${width}`)

      await row.getByRole('button', { name: jaButton.edit!, exact: true }).click()
      const dialog = page.getByRole('dialog', { name: ja.dialog_edit_title! })
      const [start, end] = [ja.field_starts_at!, ja.field_ends_at!].map((l) => dialog.getByLabel(l, { exact: true }))
      await expect(start!).toHaveValue(STARTS_AT)
      await settled(dialog)
      const [startBox, endBox] = [(await start!.boundingBox())!, (await end!.boundingBox())!]
      expect(endBox.y).toBeGreaterThanOrEqual(startBox.y + startBox.height)
      expect(Math.abs(endBox.x - startBox.x)).toBeLessThan(1)
      for (const [field, box] of [[start!, startBox], [end!, endBox]] as const) {
        // 「2099/01/01 10:15」とカレンダーのアイコンが切れない幅
        expect(box.width).toBeGreaterThanOrEqual(220)
        expect(box.x + box.width).toBeLessThanOrEqual(width)
        expect(await field.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(0)
      }
      await shot(page, info, `mobile-dialog-${width}`)
      await dialog.getByRole('button', { name: jaButton.cancel!, exact: true }).click()
      await expect(dialog).toBeHidden()
    }
  } finally {
    await cleanUp(page)
  }
})

denyDirectAccess({ '/admin/maintenance': ja.title! })
