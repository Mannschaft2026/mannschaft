import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import SeasonalWallpapersPage from '~/pages/admin/seasonal-wallpapers.vue'
import StoragePlansPage from '~/pages/admin/storage-plans.vue'

/**
 * 壁紙・ストレージプランの画面のうち、BE の API が無い・契約が合わないため実機で通せない部分の
 * 文言を確かめる（CMP-260905-2214）。
 */
const { api, notice, confirmAction } = vi.hoisted(() => ({
  api: {
    getStoragePlans: vi.fn(), createStoragePlan: vi.fn(), updateStoragePlan: vi.fn(), deleteStoragePlan: vi.fn(),
    getStorageUsage: vi.fn(),
    getTemplateWallpapers: vi.fn(), createTemplateWallpaper: vi.fn(), deleteTemplateWallpaper: vi.fn(),
    uploadTemplateWallpaperImage: vi.fn(), updateTemplateWallpaperStatus: vi.fn(), getWallpaperTemplateOptions: vi.fn(),
  },
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  confirmAction: vi.fn(),
}))
mockNuxtImport('useStoragePlanApi', () => () => api)
mockNuxtImport('useSystemAdminApi', () => () => api)
mockNuxtImport('useTemplateWallpaperApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction }))

const plan = {
  id: 1, name: 'P', freeQuotaBytes: 1024, monthlyPrice: 100, yearlyPrice: 1000, overageUnitPrice: 5, hardCapBytes: 2048,
}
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

describe('管理画面（壁紙・ストレージプラン）の表示言語', () => {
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
    ['ja', ['公開中', '非公開'], '順序: 3', ['壁紙を非公開にしました', '壁紙を公開しました'], '状態の変更に失敗しました'],
    ['en', ['Published', 'Unpublished'], 'Order: 3', ['Wallpaper unpublished', 'Wallpaper published'], 'Failed to change the status'],
  ] as const)('%s: 壁紙の公開状態の切替', async (locale, states, order, done, failed) => {
    await useNuxtApp().$i18n.setLocale(locale)
    api.getTemplateWallpapers.mockResolvedValue({
      data: [{ ...wallpaper, id: 1, name: 'A', active: true }, { ...wallpaper, id: 2, name: 'B', active: false }],
    })
    await mount(SeasonalWallpapersPage)
    expect(wrapper!.findAll('.p-tag:not([data-testid="wallpaper-category"])').map((tag) => tag.text())).toEqual(states)
    expect(wrapper!.text()).toContain(order)
    const toggle = async (index: number) => {
      await wrapper!.findAll('input[role="switch"]')[index]!.trigger('change')
      await flushPromises()
    }
    await toggle(0)
    await toggle(1)
    expect(messages(notice.success)).toEqual(done)
    api.updateTemplateWallpaperStatus.mockRejectedValue(new Error('x'))
    await toggle(0)
    expect(messages(notice.error)).toEqual([failed])
  })

  it.each([
    {
      locale: 'ja', create: '新規作成', submit: '作成', empty: '壁紙が登録されていません', deleted: '壁紙を削除しました',
      categories: ['デフォルト', 'シーズナル', 'ファン'], loadFailed: '壁紙一覧の取得に失敗しました',
      confirm: { header: '壁紙の削除', message: '「A」を削除します。元に戻せません。よろしいですか？' },
      inline: ['壁紙名を入力してください', '画像を選択してください', 'テンプレートを選択してください'],
      failed: ['削除に失敗しました'],
    },
    {
      locale: 'en', create: 'Create new', submit: 'Create', empty: 'No wallpapers registered', deleted: 'Wallpaper deleted',
      categories: ['Default', 'Seasonal', 'Fun'], loadFailed: 'Failed to load wallpapers',
      confirm: { header: 'Delete wallpaper', message: 'Delete "A"? This cannot be undone.' },
      inline: ['Enter a wallpaper name', 'Select an image', 'Select a template'],
      failed: ['Failed to delete'],
    },
  ] as const)('$locale: 壁紙のカテゴリ・削除確認・未入力・取得失敗', async ({
    locale, create, submit, empty, deleted, categories, loadFailed, confirm, inline, failed,
  }) => {
    await useNuxtApp().$i18n.setLocale(locale)
    confirmAction.mockReset()
    const rows = (['DEFAULT', 'SEASONAL', 'FUN'] as const).map((category, index) => ({
      ...wallpaper, category, id: index + 1, name: index === 0 ? 'A' : `B${index}`, active: true,
    }))
    api.getTemplateWallpapers.mockResolvedValue({ data: rows })
    await mount(SeasonalWallpapersPage)
    expect(wrapper!.findAll('[data-testid="wallpaper-category"]').map((tag) => tag.text())).toEqual(categories)
    const remove = async () => {
      await press(wrapper!.find('[data-testid="wallpaper-delete"]').element)
      const options = confirmAction.mock.calls.at(-1)![0]
      expect(options).toMatchObject(confirm)
      await options.onAccept()
      await flushPromises()
    }
    await remove()
    expect(messages(notice.success)).toEqual([deleted])
    api.deleteTemplateWallpaper.mockRejectedValue(new Error('x'))
    await remove()
    expect(messages(notice.error)).toEqual(failed)

    await press(labelled(wrapper!.element, create))
    await press(labelled(dialog(), submit))
    for (const text of inline) expect(dialog().textContent).toContain(text)

    api.getTemplateWallpapers.mockRejectedValue(new Error('x'))
    await mount(SeasonalWallpapersPage)
    expect(wrapper!.text()).toContain(loadFailed)
    expect(wrapper!.text()).not.toContain(empty)
  })
})
