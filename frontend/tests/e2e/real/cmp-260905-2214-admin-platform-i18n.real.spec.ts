/**
 * 管理画面のメンテナンス・モジュール・組織・機能フラグの i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、4画面の見出し・一覧・ダイアログが訳で出る。ja 以外に日本語の文言が残らず、
 *     どの言語でも未解決のキーが出ない
 *   - 機能フラグ・モジュールの切替を画面で往復し、通知と状態が訳で出る（終わると元の設定に戻る）
 *   - メンテナンス予定の作成・編集・削除を画面で行い、通知と一覧のモードが訳で出る
 *   - ロール横断: 一般ユーザー・チーム ADMIN・未ログインは URL 直打ちで入れない
 *
 * 次の2つは検証環境に戻せない跡が残るため、単体テスト（platform-i18n.spec.ts）で確かめる。
 *   - メンテナンスの開始・完了（完了した予定を消す手段が無い）
 *   - 組織の凍結・解除（加盟申請の片付けなど、解除しても戻らない処理が走る）
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-admin-platform-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type APIResponse, type Page } from '@playwright/test'
import {
  BE, LANGS, button, denyDirectAccess, expectTranslated, loginAsOperator, messages, open, shot, switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(600_000)

const API = `${BE}/api/v1/system-admin`
const FLAG = 'FEATURE_EQUIPMENT_RANKING_ENABLED'

type Organization = { orgType: string }
type ModuleDetail = { id: number; levelAvailability: { level: string; isAvailable: boolean }[] }

const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })

test('SYSTEM_ADMIN: 6言語で4画面とダイアログの文言が訳で出る', async ({ page }, info) => {
  await loginAsOperator(page)
  let current: Lang = 'ja'
  // 途中で失敗したときに、切り替えたものを元へ戻す処理
  const undo = new Map<string, () => Promise<APIResponse[]>>()
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const m = messages(lang, 'admin_platform')
      const b = button(lang)

      // 機能フラグ: 往復で切り替える
      const f = m.feature_flags!
      await open(page, '/admin/feature-flags', lang)
      await expect(page.getByRole('heading', { name: f.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      // 一覧が出る前に見ると、除くはずの登録された説明（日本語）が検査に混ざるため、行を待つ
      const flagRow = page.locator('main tbody tr', { hasText: FLAG })
      await expect(flagRow).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, 'main', lang)
      const wasOn = await flagRow.getByRole('switch').isChecked()
      undo.set('flag', async () => [
        await page.request.put(`${API}/feature-flags/${FLAG}`, { data: { isEnabled: wasOn } }),
      ])
      for (const on of [!wasOn, wasOn]) {
        await flagRow.getByRole('switch').click()
        await toast(page, (on ? f.enabled! : f.disabled!).replace('{key}', FLAG))
        await expect(flagRow.locator('.p-tag')).toHaveText(on ? f.active! : f.inactive!)
      }
      undo.delete('flag')
      await shot(page, info, `feature-flags-${lang}`)

      // モジュール: 有料プラン・有効・レベル別の3つを往復で切り替える
      const mo = m.modules!
      await open(page, '/admin/modules', lang)
      await expect(page.getByRole('heading', { name: mo.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      const moduleRow = page.locator('main tbody tr', { has: page.getByRole('switch') }).first()
      await expect(moduleRow).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, 'main', lang)
      const [paid, active] = [moduleRow.getByRole('switch').nth(0), moduleRow.getByRole('switch').nth(1)]
      const wasPaid = await paid.isChecked()
      const wasActive = await active.isChecked()
      const detailResponse = page.waitForResponse((r) => /\/system-admin\/modules\/\d+$/.test(r.url()))
      await moduleRow.getByRole('button', { name: mo.detail!, exact: true }).click()
      const module = ((await (await detailResponse).json()) as { data: ModuleDetail }).data
      const level = module.levelAvailability[0]!
      undo.set('module', async () => [
        await page.request.patch(`${API}/modules/${module.id}/paid-plan`, { data: { requiresPaidPlan: wasPaid } }),
        await page.request.patch(`${API}/modules/${module.id}/active`, { data: { isActive: wasActive } }),
        await page.request.patch(`${API}/modules/${module.id}/level-availability`, {
          data: { level: level.level, isAvailable: level.isAvailable },
        }),
      ])
      const detail = page.getByRole('dialog', { name: mo.detail_title! })
      for (const label of [mo.name!, mo.slug!, mo.description!, mo.trial_days!, mo.level_availability!]) {
        await expect(detail.getByText(label, { exact: true })).toBeVisible()
      }
      // ダイアログには登録された名前・説明（日本語）が並ぶため、見出しと項目名だけを見る
      for (const label of await detail.locator('p.text-xs, h3').all()) await expectTranslated(page, label, lang)
      await shot(page, info, `module-detail-${lang}`)
      for (const on of [!level.isAvailable, level.isAvailable]) {
        const patched = page.waitForResponse((r) => r.url().endsWith('/level-availability'))
        await detail.getByRole('switch').first().click()
        expect((await patched).status()).toBeLessThan(300)
        const saved = (await (await page.request.get(`${API}/modules/${module.id}`)).json()) as { data: ModuleDetail }
        expect(saved.data.levelAvailability.find((l) => l.level === level.level)?.isAvailable).toBe(on)
      }
      await toast(page, mo.level_updated!)
      await page.keyboard.press('Escape')
      await expect(detail).toBeHidden()
      for (const on of [!wasPaid, wasPaid]) {
        await paid.click()
        await toast(page, on ? mo.paid_required! : mo.paid_not_required!)
        await expect(moduleRow.getByText(on ? mo.required! : mo.not_required!, { exact: true })).toBeVisible()
      }
      for (const on of [!wasActive, wasActive]) {
        await active.click()
        await toast(page, on ? mo.enabled! : mo.disabled!)
        await expect(moduleRow.getByText(on ? mo.active! : mo.inactive!, { exact: true })).toBeVisible()
      }
      undo.delete('module')
      await shot(page, info, `modules-${lang}`)

      // 組織: 種別は DATA_CELLS に当たり expectTranslated では見ないので、応答の値と行ごとに突き合わせる
      const o = m.organizations!
      const listResponse = page.waitForResponse((r) => r.url().includes('/system-admin/dashboard/organizations'))
      await open(page, '/admin/organizations', lang)
      await expect(page.getByRole('heading', { name: o.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      const listed = ((await (await listResponse).json()) as { data: { content?: Organization[] } | Organization[] }).data
      const organizations = Array.isArray(listed) ? listed : listed.content!
      expect(organizations.length).toBeGreaterThan(0)
      await expect(page.locator('main tbody tr td:nth-child(2)')).toHaveText(
        organizations.map(({ orgType }) => o[`type_${orgType.toLowerCase()}`] ?? orgType),
      )
      await expectTranslated(page, 'main', lang)
      await shot(page, info, `organizations-${lang}`)

      // メンテナンス: 作成ダイアログの文言、画面で作った予定の一覧・編集・削除
      const w = m.maintenance!
      const title = `i18n-${lang}-${Date.now().toString(36)}`
      await open(page, '/admin/maintenance', lang)
      await expect(page.getByRole('heading', { name: w.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      await page.getByRole('button', { name: w.create_new!, exact: true }).click()
      const createDialog = page.getByRole('dialog', { name: w.dialog_create_title! })
      await expect(createDialog.getByRole('button', { name: b.create!, exact: true })).toBeVisible()
      await expectTranslated(page, createDialog, lang)
      await createDialog.locator('.p-select').click()
      await expect(page.getByRole('option', { name: w.mode_maintenance!, exact: true })).toBeVisible()
      await expectTranslated(page, '.p-select-overlay', lang)
      await page.getByRole('option', { name: w.mode_read_only!, exact: true }).click()
      await shot(page, info, `maintenance-dialog-${lang}`)
      await createDialog.locator('input:not([type="datetime-local"])').fill(title)
      await createDialog.locator('textarea').fill(title)
      await createDialog.locator('input[type="datetime-local"]').nth(0).fill('2099-01-01T10:00')
      await createDialog.locator('input[type="datetime-local"]').nth(1).fill('2099-01-01T12:00')
      const createResponse = page.waitForResponse(
        (r) => r.url().endsWith('/maintenance-schedules') && r.request().method() === 'POST',
      )
      await createDialog.getByRole('button', { name: b.create!, exact: true }).click()
      const created = await createResponse
      expect(created.status()).toBe(201)
      const scheduleId = ((await created.json()) as { data: { id: number } }).data.id
      undo.set('maintenance', async () => [await page.request.delete(`${API}/maintenance-schedules/${scheduleId}`)])
      await toast(page, w.created!)
      await expect(createDialog).toBeHidden()
      const row = page.locator('main tbody tr', { hasText: title })
      await expect(row.getByRole('cell', { name: w.mode_read_only!, exact: true })).toBeVisible()
      await expect(row.getByRole('button', { name: w.start!, exact: true })).toBeVisible()
      await expectTranslated(page, 'main', lang)
      await row.locator('button:has(.pi-pencil)').click()
      const editDialog = page.getByRole('dialog', { name: w.dialog_edit_title! })
      await editDialog.getByRole('button', { name: b.update!, exact: true }).click()
      await toast(page, w.updated!)
      await expect(editDialog).toBeHidden()
      await shot(page, info, `maintenance-${lang}`)
      await row.locator('button:has(.pi-trash)').click()
      await toast(page, w.deleted!)
      await expect(row).toHaveCount(0)
      undo.delete('maintenance')
    }
  } finally {
    // 1つ失敗しても残りを続け、戻せなかったものを最後にまとめて知らせる
    const failures: string[] = []
    for (const [name, restore] of undo) {
      try {
        for (const r of await restore()) if (!r.ok()) failures.push(`${name}: ${r.status()} ${r.url()}`)
      } catch (e) {
        failures.push(`${name}: ${String(e)}`)
      }
    }
    await switchLanguage(page, current, 'ja')
    expect(failures).toEqual([])
  }
})

const ja = messages('ja', 'admin_platform')
denyDirectAccess({
  '/admin/maintenance': ja.maintenance!.title!,
  '/admin/modules': ja.modules!.title!,
  '/admin/organizations': ja.organizations!.title!,
  '/admin/feature-flags': ja.feature_flags!.title!,
})
