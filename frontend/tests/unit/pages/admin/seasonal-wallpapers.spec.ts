import { describe, it, expect, beforeAll, beforeEach, afterEach, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import SeasonalWallpapersPage from '~/pages/admin/seasonal-wallpapers.vue'

/** CMP-261224-1648: 壁紙管理画面が BE の契約どおりに呼ぶことを確かめる。 */
const { api, notice, confirmAction } = vi.hoisted(() => ({
  api: {
    getTemplateWallpapers: vi.fn(), createTemplateWallpaper: vi.fn(), deleteTemplateWallpaper: vi.fn(),
    uploadTemplateWallpaperImage: vi.fn(), updateTemplateWallpaperStatus: vi.fn(), getWallpaperTemplateOptions: vi.fn(),
  },
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  confirmAction: vi.fn(),
}))
mockNuxtImport('useTemplateWallpaperApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction }))

const KEY = 'template-wallpapers/0f8fad5b-d9cb-469f-a165-70867728950e.png'
const row = {
  id: 5, templateSlug: '*', name: 'A', imageUrl: '/a.png', thumbnailUrl: '/a.png',
  category: 'FUN', sortOrder: 0, active: true,
}

let wrapper: VueWrapper | undefined
async function mount() {
  wrapper = await mountSuspended(SeasonalWallpapersPage, { attachTo: document.body })
  await flushPromises()
}
const dialog = () => [...document.querySelectorAll<HTMLElement>('.p-dialog')].at(-1)!
async function click(element: Element | null | undefined) {
  ;(element as HTMLElement).click()
  await flushPromises()
}
const button = (root: ParentNode, text: string) =>
  [...root.querySelectorAll('button')].find((b) => b.textContent!.trim() === text)

async function openDialog() {
  await click(button(wrapper!.element, '新規作成'))
}
async function typeName(value: string) {
  const input = dialog().querySelector<HTMLInputElement>('#wallpaper-name')!
  input.value = value
  input.dispatchEvent(new Event('input'))
  await flushPromises()
}
async function selectFile(file: File, size?: number) {
  if (size !== undefined) Object.defineProperty(file, 'size', { value: size })
  const input = dialog().querySelector<HTMLInputElement>('#wallpaper-image')!
  Object.defineProperty(input, 'files', { value: [file], configurable: true })
  input.dispatchEvent(new Event('change'))
  await flushPromises()
}
async function selectSlug(label: string) {
  await click(dialog().querySelector('[data-testid="wallpaper-slug"]'))
  const option = [...document.querySelectorAll('.p-select-option')].find((o) => o.textContent!.trim() === label)!
  option.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
  await click(option)
}
const png = () => new File(['a'], 'a.png', { type: 'image/png' })

describe('テンプレート壁紙の管理画面', () => {
  beforeAll(async () => {
    await useNuxtApp().$i18n.setLocale('ja')
  }, 60_000)

  beforeEach(() => {
    // テスト環境の URL.createObjectURL は File を受け付けないので、プレビューの URL だけ差し替える
    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:preview')
    vi.spyOn(URL, 'revokeObjectURL').mockReturnValue()
    for (const fn of Object.values(api)) fn.mockReset().mockResolvedValue({ data: [] })
    for (const fn of Object.values(notice)) fn.mockReset()
    api.getWallpaperTemplateOptions.mockResolvedValue({ data: [{ id: 1, name: 'スポーツ', slug: 'sports' }] })
    api.uploadTemplateWallpaperImage.mockResolvedValue(KEY)
  })
  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
  })

  it('slug は共通・family・テンプレート一覧から選ぶ', async () => {
    await mount()
    await openDialog()
    await click(dialog().querySelector('[data-testid="wallpaper-slug"]'))
    expect([...document.querySelectorAll('.p-select-option')].map((o) => o.textContent!.trim()))
      .toEqual(['全テンプレート共通', 'family', 'スポーツ (sports)'])
  })

  it('カテゴリは BE の3種で、開始日・終了日の欄は無い', async () => {
    await mount()
    await openDialog()
    expect(dialog().textContent).not.toContain('公開開始日')
    expect(dialog().querySelector('.p-datepicker')).toBeNull()
    await click(dialog().querySelector('[data-testid="wallpaper-category-select"]'))
    expect([...document.querySelectorAll('.p-select-option')].map((o) => o.textContent!.trim()))
      .toEqual(['デフォルト', 'シーズナル', 'ファン'])
  })

  it('画像をアップロードし、採番されたキーで作成する', async () => {
    await mount()
    await openDialog()
    await typeName('桜')
    const file = png()
    await selectFile(file)
    await selectSlug('全テンプレート共通')
    await click(button(dialog(), '作成'))
    expect(api.uploadTemplateWallpaperImage).toHaveBeenCalledWith(file)
    expect(api.createTemplateWallpaper).toHaveBeenCalledWith({
      templateSlug: '*', name: '桜', imageUrl: KEY, thumbnailUrl: KEY, category: 'SEASONAL', sortOrder: 0,
    })
    expect(notice.success).toHaveBeenCalledWith('壁紙を作成しました')
  })

  it('slug が未選択ならアップロードしない', async () => {
    await mount()
    await openDialog()
    await typeName('桜')
    await selectFile(png())
    await click(button(dialog(), '作成'))
    expect(api.uploadTemplateWallpaperImage).not.toHaveBeenCalled()
    expect(dialog().textContent).toContain('テンプレートを選択してください')
  })

  it.each([
    ['形式', new File(['a'], 'a.gif', { type: 'image/gif' }), undefined, 'JPEG・PNG・WebPの画像を選択してください'],
    ['サイズ超過', png(), 10 * 1024 * 1024 + 1, '10MB以下の画像を選択してください'],
    ['空ファイル', png(), 0, '10MB以下の画像を選択してください'],
  ])('選択時に%sを検査する', async (_, file, size, message) => {
    await mount()
    await openDialog()
    await selectFile(file, size)
    expect(dialog().textContent).toContain(message)
    expect(dialog().querySelector('img')).toBeNull()
  })

  it('画像として開けないファイルは断り、アップロードしない', async () => {
    await mount()
    await openDialog()
    await typeName('桜')
    await selectFile(png())
    dialog().querySelector('img')!.dispatchEvent(new Event('error'))
    await flushPromises()
    expect(dialog().textContent).toContain('JPEG・PNG・WebPの画像を選択してください')
    await selectSlug('family')
    await click(button(dialog(), '作成'))
    expect(api.uploadTemplateWallpaperImage).not.toHaveBeenCalled()
  })

  it('プレビューは共通の壁紙を「*」ではなく選択肢と同じ名前で出す', async () => {
    api.getTemplateWallpapers.mockResolvedValue({ data: [row] })
    await mount()
    await click(wrapper!.element.querySelector('.pi-eye')!.closest('button'))
    expect(dialog().textContent).toContain('全テンプレート共通')
    expect(dialog().textContent).not.toContain('*')
  })

  it('アップロードに失敗したら通知して作成しない', async () => {
    api.uploadTemplateWallpaperImage.mockRejectedValue(new Error('x'))
    await mount()
    await openDialog()
    await typeName('桜')
    await selectFile(png())
    await selectSlug('family')
    await click(button(dialog(), '作成'))
    expect(notice.error).toHaveBeenCalledWith('画像のアップロードに失敗しました')
    expect(api.createTemplateWallpaper).not.toHaveBeenCalled()
  })

  it.each([
    [true, false, '壁紙を非公開にしました'],
    [false, true, '壁紙を公開しました'],
  ])('公開スイッチ（現在 %s）は状態の更新を呼び、削除しない', async (active, next, message) => {
    api.getTemplateWallpapers.mockResolvedValue({ data: [{ ...row, active }] })
    await mount()
    await wrapper!.find('input[role="switch"]').trigger('change')
    await flushPromises()
    expect(api.updateTemplateWallpaperStatus).toHaveBeenCalledWith(5, next)
    expect(api.deleteTemplateWallpaper).not.toHaveBeenCalled()
    expect(notice.success).toHaveBeenCalledWith(message)
  })

  it.each([true, false])('公開状態の更新に失敗したらスイッチは元の値（%s）へ戻る', async (active) => {
    api.getTemplateWallpapers.mockResolvedValue({ data: [{ ...row, active }] })
    api.updateTemplateWallpaperStatus.mockRejectedValue(new Error('x'))
    await mount()
    const input = () => wrapper!.find<HTMLInputElement>('input[role="switch"]')
    expect(input().element.checked).toBe(active)
    await input().trigger('change')
    await flushPromises()
    expect(notice.error).toHaveBeenCalledWith('状態の変更に失敗しました')
    expect(input().element.checked).toBe(active)
    expect(input().attributes('aria-checked')).toBe(String(active))
  })

  it('削除ボタンは確認ダイアログを経るまで削除しない', async () => {
    api.getTemplateWallpapers.mockResolvedValue({ data: [row] })
    await mount()
    await click(wrapper!.find('[data-testid="wallpaper-delete"]').element)
    expect(api.deleteTemplateWallpaper).not.toHaveBeenCalled()
  })

  it('削除に失敗したら通知して一覧を取り直す（他の人が先に消した行を残さない）', async () => {
    api.getTemplateWallpapers.mockResolvedValueOnce({ data: [row] }).mockResolvedValue({ data: [] })
    api.deleteTemplateWallpaper.mockRejectedValue(new Error('404'))
    await mount()
    await click(wrapper!.find('[data-testid="wallpaper-delete"]').element)
    confirmAction.mock.lastCall![0].onAccept()
    await flushPromises()
    expect(notice.error).toHaveBeenCalledWith('削除に失敗しました')
    expect(wrapper!.text()).toContain('壁紙が登録されていません')
  })

  it('一覧の取得失敗は空表示ではなくエラー状態にし、再試行できる', async () => {
    api.getTemplateWallpapers.mockRejectedValueOnce(new Error('x'))
    await mount()
    expect(wrapper!.find('[data-testid="admin-wallpapers-error-state"]').exists()).toBe(true)
    expect(wrapper!.text()).not.toContain('壁紙が登録されていません')
    await click(wrapper!.find('[data-testid="admin-wallpapers-error-state-retry"]').element)
    expect(wrapper!.text()).toContain('壁紙が登録されていません')
  })
})
