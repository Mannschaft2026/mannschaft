/**
 * システム管理画面（pages/system-admin）8画面の i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、8画面の見出し・一覧・ダイアログ・ツールチップが訳で出る。ja 以外に日本語の文言が残らず、
 *     どの言語でも未解決のキーが出ない
 *   - ナビゲーション機能と村カテゴリを画面で追加・編集・切替・削除し、通知と確認文が訳で出る
 *   - ロール横断: 一般ユーザー・チーム ADMIN・未ログインは URL 直打ちで入れない
 *
 *   - 管理メニューから分析・ナビゲーション機能・村カテゴリへ進める。分析のグラフが期間を変えても描かれる
 *
 * 前提: 先行リリースの閉鎖が開いていて（FEATURE_EXTENDED_SCOPE_ENABLED）、FEATURE_TRANSLATION_SEARCH_ENABLED が ON。
 * 閉鎖中・フラグ OFF の出し分けは単体テスト（SystemAdminQuickLinks.spec.ts）で確かめる。
 *
 * 失敗の通知（分析は API ごとに失敗を受けるため、画面全体の失敗の通知は出ない）・分析の集計値・フィードバックの「タイトルなし」（投稿時にタイトルが必須で、実データでは作れない）は
 * 単体テスト（system-admin-i18n.spec.ts）で確かめる。
 * メール送信キューの行はパスワード再設定の依頼で作る。画面からも API からも消せないため残る。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-system-admin-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Locator, type Page } from '@playwright/test'
import {
  BE, LANGS, button, denyDirectAccess, expectTranslated as expectNoJapanese, loginAsOperator, messages, open, shot, switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(900_000)

const API = `${BE}/api/v1/system-admin`

const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
/** 日本語が残っていないことに加えて、生のキー（例: beta_restriction.title）が出ていないことを、名前空間を問わず確かめる。 */
async function expectTranslated(page: Page, target: string | Locator, lang: Lang) {
  await expectNoJapanese(page, target, lang)
  const region = typeof target === 'string' ? page.locator(target).first() : target
  await expect(region).not.toContainText(/[a-z]+(_[a-z]+)+\.[a-z]/)
}
const heading = (page: Page, name: string) =>
  expect(page.getByRole('heading', { name, exact: true })).toBeVisible({ timeout: 60_000 })
/** 再読み込みボタンのツールチップ。描画の更新と重なるとホバーが届かないことがあるため、出るまで乗せ直す。 */
async function tooltip(page: Page, text: string) {
  await expect(async () => {
    await page.mouse.move(0, 0)
    await page.locator('main button:has(.pi-refresh)').first().hover()
    await expect(page.locator('.p-tooltip')).toHaveText(text, { timeout: 2_000 })
  }).toPass({ timeout: 30_000 })
  await page.mouse.move(0, 0)
}
/** 確認ダイアログ（window.confirm）の文言を確かめて承諾する。 */
const acceptConfirm = (page: Page, text: string) =>
  page.once('dialog', (dialog) => {
    expect.soft(dialog.message()).toBe(text)
    void dialog.accept()
  })

test('SYSTEM_ADMIN: 6言語で8画面と操作の文言が訳で出る', async ({ page }, info) => {
  await loginAsOperator(page)
  let current: Lang = 'ja'
  // 失敗したときに残さないよう、作ったものの URL を控える
  const created = new Set<string>()
  try {
    const reset = await page.request.post(`${BE}/api/v1/auth/password-reset/request`, {
      data: { email: 'e2e-user@test.mannschaft.local' },
    })
    expect(reset.ok()).toBe(true)
    // 下書きで期間なしのものと、列の幅を取る「公開中・期間あり・長い対象ページ・切れ目の無い長い URL 入り」のもの
    const bannerUrls: string[] = []
    for (const extra of [
      {},
      { message: 'i18n https://status.example.com/incidents/2026-12-25-payment-provider-outage-investigation', pagePattern: '/organizations/*/recruitment-listings/**', startsAt: '2020-01-01T00:00:00Z', endsAt: '2099-12-31T00:00:00Z' },
    ]) {
      const banner = await page.request.post(`${API}/incident-banners`, { data: { message: 'i18n', level: 'WARNING', ...extra } })
      expect(banner.ok()).toBe(true)
      const url = `${API}/incident-banners/${((await banner.json()) as { data: { id: string } }).data.id}`
      created.add(url)
      bannerUrls.push(url)
    }
    expect((await page.request.post(`${bannerUrls[1]}/publish`)).ok()).toBe(true)

    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const m = messages(lang, 'admin_system')
      const b = button(lang)
      const stamp = Date.now().toString(36)

      const a = m.analytics!
      await open(page, '/system-admin/analytics', lang)
      await heading(page, a.title!)
      await expect(page.getByRole('heading', { name: a.module_ranking!, exact: true })).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, 'main', lang)
      await tooltip(page, a.reload!)
      await shot(page, info, `analytics-${lang}`)
      await page.locator('main .p-select').click()
      await expect(page.getByRole('option')).toHaveText([a.this_month!, a.last_month!, a.last_3_months!, a.this_year!])
      await page.keyboard.press('Escape')

      await open(page, '/system-admin/beta-restriction', lang)
      await heading(page, messages(lang, 'beta_restriction').title as unknown as string)
      await expect(page.getByText(m.beta_restriction!.restriction!, { exact: true })).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, 'main', lang)
      await shot(page, info, `beta-${lang}`)

      const o = m.email_outbox!
      await open(page, '/system-admin/email-outbox', lang)
      const rows = page.locator('main tbody tr')
      await expect(rows.first()).toBeVisible({ timeout: 60_000 })
      const list = (await (await page.request.get(`${API}/email-outbox?page=0&size=20`)).json()) as {
        data: { content: Array<{ id: string }>; totalElements: number }
      }
      const { content, totalElements } = list.data
      await expect(
        page.getByText(o.range!.replace('{total}', String(totalElements)).replace('{from}', '1').replace('{to}', String(content.length)), { exact: true }),
      ).toBeVisible()
      await expect(page.locator('main button:has(.pi-chevron-left)')).toHaveText(o.previous!)
      await expect(page.locator('main button:has(.pi-chevron-left)')).toHaveAccessibleName(o.previous!)
      await expect(page.locator('main button:has(.pi-chevron-right)')).toHaveAccessibleName(o.next!)
      await expectTranslated(page, 'main', lang)
      await shot(page, info, `outbox-${lang}`)
      await open(page, `/system-admin/email-outbox/${content[0]!.id}`, lang)
      const od = messages(lang, 'system_admin_email_outbox', 'email_outbox').detail as unknown as Record<string, string>
      await expect(page.getByText(od.body_hidden_notice!, { exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(page.getByText(od.payload_state!, { exact: true })).toBeVisible()
      await expectTranslated(page, 'main', lang)
      await shot(page, info, `outbox-detail-${lang}`)

      await open(page, '/system-admin/feedbacks', lang)
      await expect(page.locator('main table')).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, 'main', lang)

      const i = m.incident_banners!
      const ib = messages(lang, 'system_admin_incident_banner', 'incident_banner') as unknown as Record<string, string>
      await open(page, '/system-admin/incident-banners', lang)
      await expect(
        page.getByText(i.period!.replace('{from}', ib.period_immediate!).replace('{to}', ib.period_manual!), { exact: true }).first(),
      ).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, 'main', lang)
      await tooltip(page, i.reload!)
      await shot(page, info, `banners-${lang}`)
      // 右端の操作列まで、横に送らなくても見える
      await expect(page.locator('main tbody .pi-eye-slash').first()).toBeVisible()
      const table = page.locator('main .p-datatable-table-container').first()
      expect(await table.evaluate((el) => el.scrollWidth - el.clientWidth), `${lang}: 表のはみ出し`).toBeLessThanOrEqual(0)
      // 横スクロールになる幅では、対象ページの列が潰れて1文字ずつ折れることがない
      const desktop = page.viewportSize()!
      await page.setViewportSize({ width: 1024, height: desktop.height })
      expect(await page.locator('main tbody code').first().evaluate((el) => el.clientWidth), `${lang}: 1024px の対象ページ`).toBeGreaterThanOrEqual(100)
      await shot(page, info, `banners-1024-${lang}`)
      await page.setViewportSize(desktop)
      await page.locator('main tbody tr').first().getByRole('button', { name: b.edit!, exact: true }).click()
      await expect(page.getByRole('dialog')).toBeVisible()
      await page.getByRole('dialog').getByRole('button', { name: ib.cancel_btn!, exact: true }).click()
      await expect(page.getByRole('dialog')).toHaveCount(0)

      // ナビゲーション機能: 追加 → 無効 → 有効 → 編集 → 削除
      const n = m.nav_features!
      const key = `i18n-${lang}-${stamp}`
      await open(page, '/system-admin/nav-features', lang)
      await heading(page, n.title!)
      const row = page.locator('main tbody tr', { hasText: key })
      await page.getByRole('button', { name: n.add_item!, exact: true }).click()
      const add = page.getByRole('dialog', { name: n.dialog_create! })
      await expect(add.getByText(n.key_with_pattern!.replace('{pattern}', '^[a-z0-9-]+$'), { exact: true })).toBeVisible()
      const example = (value: string) => add.getByPlaceholder(n.example!.replace('{value}', value), { exact: true })
      await expectTranslated(page, add, lang)
      await shot(page, info, `nav-dialog-${lang}`)
      await example('reservation-management').fill(key)
      await example('nav.reservationManagement').fill('nav.todo')
      await example('/reservations').fill('/todos')
      await add.locator('.p-toggleswitch-input').nth(1).click()
      created.add(`${API}/nav-features/${key}`)
      await add.getByRole('button', { name: n.add!, exact: true }).click()
      await toast(page, n.added!)
      await expect(row.getByText(n.paid!, { exact: true })).toBeVisible()
      await expectTranslated(page, 'main', lang)
      await shot(page, info, `nav-${lang}`)
      await row.locator('.p-toggleswitch-input').click()
      await toast(page, n.disabled_done!)
      await row.locator('.p-toggleswitch-input').click()
      await toast(page, n.enabled_done!)
      await row.locator('button:has(.pi-pencil)').click()
      const edit = page.getByRole('dialog', { name: n.dialog_edit!.replace('{key}', key) })
      await expectTranslated(page, edit, lang)
      await shot(page, info, `nav-edit-${lang}`)
      await edit.getByRole('button', { name: b.update!, exact: true }).click()
      await toast(page, n.updated!)
      acceptConfirm(page, n.delete_confirm!.replace('{key}', key))
      await row.locator('button:has(.pi-trash)').click()
      await toast(page, n.deleted!)
      await expect(row).toHaveCount(0)
      created.delete(`${API}/nav-features/${key}`)

      // 村カテゴリ: 追加 → 編集 → 削除
      const v = m.village_categories!
      const cm = messages(lang, 'village').categoryManagement!
      await open(page, '/system-admin/village-categories', lang)
      await heading(page, cm.title!)
      await expect(page.locator('main thead th')).toContainText([cm.nameLabel!, v.level!, cm.orderLabel!], { timeout: 60_000 })
      await expectTranslated(page, 'main', lang)
      await tooltip(page, v.reload!)
      await page.getByRole('button', { name: cm.addCategory!, exact: true }).click()
      const dialog = page.getByRole('dialog', { name: cm.addCategory! })
      await expect(dialog.locator('.p-select-label')).toHaveText(cm.parentNone!)
      await dialog.locator('input').first().fill('  ')
      await expect(dialog.getByText(v.name_required!, { exact: true })).toBeVisible()
      await expectTranslated(page, dialog, lang)
      await shot(page, info, `category-dialog-${lang}`)
      await dialog.locator('input').first().fill(key)
      const posted = page.waitForResponse((r) => r.url() === `${API}/village-categories` && r.request().method() === 'POST')
      await dialog.locator('.p-dialog-footer button').last().click()
      const url = `${API}/village-categories/${((await (await posted).json()) as { data: { id: string } }).data.id}`
      created.add(url)
      await toast(page, v.added!)
      const cat = page.locator('main tbody tr', { hasText: key })
      await cat.getByRole('button', { name: b.edit!, exact: true }).click()
      const editCategory = page.getByRole('dialog', { name: cm.editCategory! })
      await expect(editCategory.locator('.p-select-label')).toHaveText(cm.parentNone!)
      await editCategory.locator('.p-dialog-footer button').last().click()
      await toast(page, v.updated!)
      await shot(page, info, `categories-${lang}`)
      acceptConfirm(page, cm.deleteConfirm!)
      await cat.getByRole('button', { name: b.delete!, exact: true }).click()
      await toast(page, v.deleted!)
      await expect(cat).toHaveCount(0)
      created.delete(url)
    }
  } finally {
    // 片付けの失敗で元の失敗を隠さないよう、消せなかったものは最後に知らせる
    const left: string[] = []
    for (const url of created) if (!(await page.request.delete(url)).ok()) left.push(url)
    await switchLanguage(page, current, 'ja')
    expect.soft(left, '作成したデータの削除').toEqual([])
  }
})

test('SYSTEM_ADMIN: 管理メニューから分析・ナビゲーション機能・村カテゴリへ6言語で進める', async ({ page }, info) => {
  await loginAsOperator(page)
  let current: Lang = 'ja'
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const m = messages(lang, 'admin_system')
      const targets: Array<[string, string]> = [
        ['/system-admin/analytics', m.analytics!.title!],
        ['/system-admin/nav-features', m.nav_features!.title!],
        ['/system-admin/village-categories', messages(lang, 'village').categoryManagement!.title!],
      ]
      for (const [path, title] of targets) {
        await open(page, '/system-admin', lang)
        const link = page.locator(`main a[href="${path}"]`)
        await expect(link).toHaveText(title, { timeout: 60_000 })
        for (const width of [390, 1280]) {
          await page.setViewportSize({ width, height: 900 })
          // 1語が長い言語でも、メニューのどのカードも文字がはみ出さない
          const overflowing = await page.locator('main a:has(> span)').evaluateAll((nodes) =>
            nodes.filter((el) => el.scrollWidth > el.clientWidth).map((el) => el.textContent!.trim()))
          expect.soft(overflowing, `${lang} ${width}px`).toEqual([])
          if (path.endsWith('nav-features')) {
            await link.scrollIntoViewIfNeeded()
            await shot(page, info, `menu-${width}-${lang}`)
          }
        }
        await link.click()
        await expect(page).toHaveURL(new RegExp(`${path}$`), { timeout: 60_000 })
        await heading(page, title)
      }
    }
  } finally {
    await switchLanguage(page, current, 'ja')
  }
})

test('SYSTEM_ADMIN: 分析の2つのグラフが描かれ、期間を変えても描き直される', async ({ page }, info) => {
  await loginAsOperator(page)
  // 集計はバッチが作り、画面や API からは作れない。今月と先月の集計が無い環境では確かめられない
  const today = new Date()
  const day = (monthOffset: number, date: number) =>
    new Date(Date.UTC(today.getUTCFullYear(), today.getUTCMonth() + monthOffset, date)).toISOString().slice(0, 10)
  for (const kind of ['revenue', 'users']) {
    for (const [from, to] of [[day(0, 1), day(1, 0)], [day(-1, 1), day(0, 0)]]) {
      const res = await page.request.get(`${API}/analytics/${kind}/trend?from=${from}&to=${to}`)
      expect(res.ok()).toBe(true)
      const { data } = (await res.json()) as { data: { points: unknown[] } }
      test.skip(data.points.length === 0, `analytics_daily_${kind} の ${from}〜${to} が空`)
    }
  }
  await open(page, '/system-admin/analytics', 'ja')
  /** 何か描かれている（全画素が透明ではない）canvas の数。 */
  const drawn = () =>
    page.locator('main canvas').evaluateAll(
      (nodes) => (nodes as HTMLCanvasElement[]).filter((c) =>
        c.getContext('2d')!.getImageData(0, 0, c.width, c.height).data.some((v) => v !== 0)).length,
    )
  await expect.poll(drawn, { timeout: 60_000 }).toBe(2)
  await shot(page, info, 'charts-this-month')
  const a = messages('ja', 'admin_system').analytics!
  for (const period of ['last_month', 'last_3_months', 'this_year']) {
    await page.locator('main .p-select').click()
    const reloaded = page.waitForResponse((r) => r.url().includes('/analytics/users/trend'))
    await page.getByRole('option', { name: a[period]!, exact: true }).click()
    expect((await reloaded).status(), period).toBe(200)
    await expect.poll(drawn, { timeout: 60_000 }).toBe(2)
    await shot(page, info, `charts-${period}`)
  }
})

const ja = messages('ja', 'admin_system')
denyDirectAccess({
  '/system-admin/analytics': ja.analytics!.title!,
  '/system-admin/beta-restriction': messages('ja', 'beta_restriction').title as unknown as string,
  '/system-admin/email-outbox': messages('ja', 'system_admin_email_outbox', 'email_outbox').title as unknown as string,
  '/system-admin/email-outbox/00000000-0000-0000-0000-000000000000': messages('ja', 'system_admin_email_outbox', 'email_outbox').detail!.title!,
  '/system-admin/feedbacks': messages('ja', 'feedback').inbox!.title!,
  '/system-admin/incident-banners': messages('ja', 'system_admin_incident_banner', 'incident_banner').title as unknown as string,
  '/system-admin/nav-features': ja.nav_features!.title!,
  '/system-admin/village-categories': messages('ja', 'village').categoryManagement!.title!,
})
