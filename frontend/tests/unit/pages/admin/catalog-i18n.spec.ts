import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import SeasonalWallpapersPage from '~/pages/admin/seasonal-wallpapers.vue'

/**
 * 壁紙の画面の文言を確かめる（CMP-260905-2214）。ストレージプランは storage-plans.spec.ts、
 * テンプレートは templates.spec.ts。
 */
const { api, notice, confirmAction } = vi.hoisted(() => ({
  api: {
    getTemplateWallpapers: vi.fn(), createTemplateWallpaper: vi.fn(), deleteTemplateWallpaper: vi.fn(),
    uploadTemplateWallpaperImage: vi.fn(), updateTemplateWallpaperStatus: vi.fn(), getWallpaperTemplateOptions: vi.fn(),
  },
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  confirmAction: vi.fn(),
}))
mockNuxtImport('useSystemAdminApi', () => () => api)
mockNuxtImport('useTemplateWallpaperApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction }))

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
const messages = (fn: typeof notice.success) => fn.mock.calls.map(([message]) => message)

describe('管理画面（壁紙）の表示言語', () => {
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
