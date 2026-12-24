import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import SeasonalWallpapersPage from '~/pages/admin/seasonal-wallpapers.vue'
import StoragePlansPage from '~/pages/admin/storage-plans.vue'
import TaxSettingsPage from '~/pages/admin/tax-settings.vue'
import TemplatesPage from '~/pages/admin/templates.vue'

/**
 * 壁紙・ストレージプラン・消費税・テンプレートの画面のうち、BE の API が無い・契約が合わないため実機で通せない部分の
 * 文言を確かめる（CMP-260905-2214）。
 */
const { api, notice } = vi.hoisted(() => ({
  api: {
    getStoragePlans: vi.fn(), createStoragePlan: vi.fn(), updateStoragePlan: vi.fn(), deleteStoragePlan: vi.fn(),
    getStorageUsage: vi.fn(),
    getTaxSettings: vi.fn(), createTaxSetting: vi.fn(), updateTaxSetting: vi.fn(), deleteTaxSetting: vi.fn(),
    getTemplateWallpapers: vi.fn(), createTemplateWallpaper: vi.fn(), deleteTemplateWallpaper: vi.fn(),
    createTemplate: vi.fn(), deleteTemplate: vi.fn(),
  },
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
}))
mockNuxtImport('useStoragePlanApi', () => () => api)
mockNuxtImport('useTaxSettingApi', () => () => api)
mockNuxtImport('useSystemAdminApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)

const plan = {
  id: 1, name: 'P', freeQuotaBytes: 1024, monthlyPrice: 100, yearlyPrice: 1000, overageUnitPrice: 5, hardCapBytes: 2048,
}
const tax = { name: 'T', updatedAt: '2026-01-01T00:00:00' }
const wallpaper = { templateSlug: 's', imageUrl: '/a.png', thumbnailUrl: '/a.png', category: 'SEASONAL', sortOrder: 3 }

let wrapper: VueWrapper | undefined
async function mount(page: Component) {
  wrapper?.unmount()
  wrapper = await mountSuspended(page, { attachTo: document.body })
  await flushPromises()
  return wrapper
}
const dialogs = () => [...document.querySelectorAll<HTMLElement>('.p-dialog')]
const dialog = () => dialogs().at(-1)!
async function press(button: Element | null | undefined) {
  ;(button as HTMLButtonElement).click()
  await flushPromises()
}
const labelled = (root: ParentNode, text: string) =>
  [...root.querySelectorAll('button')].find((b) => b.textContent!.trim() === text)
const icon = (name: string) => wrapper!.find(`main .${name}, tbody .${name}`).element.closest('button')
async function type(value: string) {
  const input = dialog().querySelector<HTMLInputElement>('input')!
  input.value = value
  input.dispatchEvent(new Event('input'))
  await flushPromises()
}
const messages = (fn: typeof notice.success) => fn.mock.calls.map(([message]) => message)

describe('管理画面（壁紙・ストレージプラン・消費税・テンプレート）の表示言語', () => {
  // 初回の切替は言語ファイル一式の読み込みを伴い、混んだ環境ではテスト1件の制限時間を超えるため、先に済ませる
  beforeAll(async () => {
    const { $i18n } = useNuxtApp()
    await $i18n.setLocale('en')
    await $i18n.setLocale('ja')
  }, 60_000)

  beforeEach(() => {
    for (const fn of Object.values(api)) fn.mockReset().mockResolvedValue({ data: [] })
    for (const fn of Object.values(notice)) fn.mockReset()
  })
  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
  })

  it.each([
    {
      locale: 'ja', states: ['有効', '無効'], create: '新規作成', titles: ['プランを作成', 'プランを編集'],
      submits: ['作成する', '更新する'], done: ['プランを作成しました', 'プランを更新しました', 'プランを削除しました'],
      failed: ['作成に失敗しました', '更新に失敗しました', '削除に失敗しました'],
    },
    {
      locale: 'en', states: ['Active', 'Inactive'], create: 'Create new', titles: ['Create plan', 'Edit plan'],
      submits: ['Create', 'Update'], done: ['Plan created', 'Plan updated', 'Plan deleted'],
      failed: ['Failed to create', 'Failed to update', 'Failed to delete'],
    },
  ] as const)('$locale: ストレージプランの状態・ダイアログ・通知', async ({ locale, states, create, titles, submits, done, failed }) => {
    await useNuxtApp().$i18n.setLocale(locale)
    api.getStoragePlans.mockResolvedValue({ data: [{ ...plan, isActive: true }, { ...plan, id: 2, isActive: false }] })
    for (const fails of [false, true]) {
      if (fails) for (const fn of [api.createStoragePlan, api.updateStoragePlan, api.deleteStoragePlan]) fn.mockRejectedValue(new Error('x'))
      await mount(StoragePlansPage)
      expect(wrapper!.findAll('tbody .p-tag').map((tag) => tag.text())).toEqual(states)
      await press(labelled(wrapper!.element, create))
      expect(dialog().textContent).toContain(titles[0])
      await type('N')
      await press(labelled(dialog(), submits[0]))
      await mount(StoragePlansPage)
      await press(icon('pi-pencil'))
      expect(dialog().textContent).toContain(titles[1])
      await press(labelled(dialog(), submits[1]))
      await press(icon('pi-trash'))
    }
    expect(messages(notice.success)).toEqual(done)
    expect(messages(notice.error)).toEqual(failed)
  })

  it.each([
    {
      locale: 'ja', headers: ['税名称', '税率', '表示方式', 'ステータス', '更新日', '操作'],
      toggled: ['税抜表示', '無効'], deleteTitle: '税率の削除',
      rows: [['税込', '有効'], ['税抜', '無効']], add: '税率を追加', edit: '税率を編集',
      submits: ['追加する', '更新する', '削除する'], confirm: '「T」（10%）を削除しますか？',
      done: ['税率を追加しました', '税率を更新しました', '税率を削除しました'],
      failed: ['追加に失敗しました', '更新に失敗しました', '削除に失敗しました'],
    },
    {
      locale: 'en', headers: ['Tax name', 'Tax rate', 'Price display', 'Status', 'Updated on', 'Actions'],
      toggled: ['Show prices without tax', 'Inactive'], deleteTitle: 'Delete tax rate',
      rows: [['Tax included', 'Active'], ['Tax excluded', 'Inactive']], add: 'Add tax rate', edit: 'Edit tax rate',
      submits: ['Add', 'Update', 'Delete'], confirm: 'Delete "T" (10%)?',
      done: ['Tax rate added', 'Tax rate updated', 'Tax rate deleted'],
      failed: ['Failed to add', 'Failed to update', 'Failed to delete'],
    },
  ] as const)('$locale: 消費税の表示方式・ダイアログ・確認文・通知', async ({
    locale, headers, toggled, deleteTitle, rows, add, edit, submits, confirm, done, failed,
  }) => {
    await useNuxtApp().$i18n.setLocale(locale)
    api.getTaxSettings.mockResolvedValue({
      data: [
        { ...tax, id: 1, rate: 10, isIncludedInPrice: true, isActive: true },
        { ...tax, id: 2, rate: 8, isIncludedInPrice: false, isActive: false },
      ],
    })
    for (const fails of [false, true]) {
      if (fails) for (const fn of [api.createTaxSetting, api.updateTaxSetting, api.deleteTaxSetting]) fn.mockRejectedValue(new Error('x'))
      await mount(TaxSettingsPage)
      expect(wrapper!.findAll('thead th').map((th) => th.text())).toEqual(headers)
      expect(wrapper!.findAll('tbody tr').map((tr) => tr.findAll('.p-tag').map((tag) => tag.text()))).toEqual(rows)
      await press(labelled(wrapper!.element, add))
      await type('N')
      await press(labelled(dialog(), submits[0]))
      await mount(TaxSettingsPage)
      await press(wrapper!.findAll('tbody .pi-pencil')[1]!.element.closest('button'))
      for (const text of [edit, ...toggled]) expect(dialog().textContent).toContain(text)
      await press(labelled(dialog(), submits[1]))
      await mount(TaxSettingsPage)
      await press(icon('pi-trash'))
      for (const text of [deleteTitle, confirm]) expect(dialog().textContent).toContain(text)
      await press(labelled(dialog(), submits[2]))
    }
    expect(messages(notice.success)).toEqual(done)
    expect(messages(notice.error)).toEqual(failed)
  })

  it.each([
    ['ja', ['公開中', '非公開'], '順序: 3', ['壁紙を非公開にしました', '壁紙を公開しました'], '状態の変更に失敗しました'],
    ['en', ['Published', 'Unpublished'], 'Order: 3', ['Wallpaper unpublished', 'Wallpaper published'], 'Failed to change the status'],
  ] as const)('%s: 壁紙の公開状態の切替', async (locale, states, order, done, failed) => {
    await useNuxtApp().$i18n.setLocale(locale)
    api.getTemplateWallpapers.mockResolvedValue({
      data: [{ ...wallpaper, id: 1, name: 'A', active: true }, { ...wallpaper, id: 2, name: 'B', active: false }],
    })
    await mount(SeasonalWallpapersPage)
    expect(wrapper!.findAll('.p-tag').map((tag) => tag.text()).filter((text) => text !== 'SEASONAL')).toEqual(states)
    expect(wrapper!.text()).toContain(order)
    const toggle = async (index: number) => {
      await wrapper!.findAll('input[role="switch"]')[index]!.trigger('change')
      await flushPromises()
    }
    await toggle(0)
    await toggle(1)
    expect(messages(notice.success)).toEqual(done)
    api.deleteTemplateWallpaper.mockRejectedValue(new Error('x'))
    await toggle(0)
    expect(messages(notice.error)).toEqual([failed])
  })

  it.each([
    ['ja', '新規作成', '作成', 'テンプレートを作成しました', '保存に失敗しました'],
    ['en', 'Create new', 'Create', 'Template created', 'Failed to save'],
  ] as const)('%s: テンプレートの作成の通知', async (locale, create, submit, done, failed) => {
    await useNuxtApp().$i18n.setLocale(locale)
    for (const fails of [false, true]) {
      if (fails) api.createTemplate.mockRejectedValue(new Error('x'))
      await mount(TemplatesPage)
      await press(labelled(wrapper!.element, create))
      await press(labelled(dialog(), submit))
    }
    expect(messages(notice.success)).toEqual([done])
    expect(messages(notice.error)).toEqual([failed])
  })

  it.each([
    {
      locale: 'ja', create: '新規作成', submit: '作成', empty: '壁紙が登録されていません', deleted: '壁紙を削除しました',
      failed: ['削除に失敗しました', '名前と画像は必須です', '作成に失敗しました', '壁紙一覧の取得に失敗しました'],
    },
    {
      locale: 'en', create: 'Create new', submit: 'Create', empty: 'No wallpapers registered', deleted: 'Wallpaper deleted',
      failed: ['Failed to delete', 'A name and an image are required', 'Failed to create', 'Failed to load wallpapers'],
    },
  ] as const)('$locale: 壁紙の削除・未入力・失敗の通知', async ({ locale, create, submit, empty, deleted, failed }) => {
    await useNuxtApp().$i18n.setLocale(locale)
    api.getTemplateWallpapers.mockResolvedValue({ data: [{ ...wallpaper, id: 1, name: 'A', active: true }] })
    await mount(SeasonalWallpapersPage)
    const remove = () => press(wrapper!.find('.pi-trash').element.closest('button'))
    await remove()
    expect(messages(notice.success)).toEqual([deleted])
    api.deleteTemplateWallpaper.mockRejectedValue(new Error('x'))
    await remove()

    await press(labelled(wrapper!.element, create))
    await press(labelled(dialog(), submit))
    await type('N')
    const file = dialog().querySelector<HTMLInputElement>('input[type="file"]')!
    Object.defineProperty(file, 'files', { value: [new File(['a'], 'a.png', { type: 'image/png' })] })
    file.dispatchEvent(new Event('change'))
    await vi.waitFor(() => expect(dialog().querySelector('img')).not.toBeNull())
    api.createTemplateWallpaper.mockRejectedValue(new Error('x'))
    await press(labelled(dialog(), submit))

    api.getTemplateWallpapers.mockRejectedValue(new Error('x'))
    await mount(SeasonalWallpapersPage)
    expect(wrapper!.text()).toContain(empty)
    expect(messages(notice.error)).toEqual(failed)
  })
})
