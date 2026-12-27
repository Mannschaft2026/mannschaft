import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import MultiSelect from 'primevue/multiselect'
import TemplatesPage from '~/pages/admin/templates.vue'

/** テンプレート管理画面（CMP-261224-1648）の一覧・作成・編集・切替・削除。 */
const { api, notice } = vi.hoisted(() => ({
  api: {
    getSystemTemplates: vi.fn(), createTemplate: vi.fn(), updateTemplate: vi.fn(), deleteTemplate: vi.fn(),
    getModules: vi.fn(),
  },
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
}))
mockNuxtImport('useSystemAdminApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)

const moduleA = { id: 10, name: '予約管理', slug: 'reservation', moduleType: 'OPTIONAL' }
const sports = {
  id: 1, name: 'スポーツ', slug: 'sports', description: '説明', iconUrl: null, category: 'sports',
  isActive: true, modules: [moduleA], createdAt: '2026-01-01T00:00:00',
}
const closed = { ...sports, id: 2, name: '旧', slug: 'old', description: null, category: null, isActive: false, modules: [] }

let wrapper: VueWrapper | undefined
async function mount() {
  wrapper?.unmount()
  wrapper = await mountSuspended(TemplatesPage, { attachTo: document.body })
  await flushPromises()
  return wrapper
}
const dialog = () => [...document.querySelectorAll<HTMLElement>('.p-dialog')].at(-1)!
async function press(el: Element | null | undefined) {
  ;(el as HTMLElement).click()
  await flushPromises()
}
const testid = (id: string) => document.querySelector<HTMLElement>(`[data-testid="${id}"]`)
async function type(id: string, value: string) {
  const input = testid(id) as HTMLInputElement
  input.value = value
  input.dispatchEvent(new Event('input'))
  await flushPromises()
}
const messages = (fn: typeof notice.success) => fn.mock.calls.map(([message]) => message)
const httpError = (status: number) => Object.assign(new Error('x'), { status, response: { status } })

describe('テンプレート管理画面', () => {
  beforeEach(async () => {
    await useNuxtApp().$i18n.setLocale('ja')
    for (const fn of Object.values(api)) fn.mockReset().mockResolvedValue({ data: {} })
    api.getSystemTemplates.mockResolvedValue({ data: [sports, closed] })
    api.getModules.mockResolvedValue({ data: [moduleA] })
    for (const fn of Object.values(notice)) fn.mockReset()
  })
  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
  })

  it('一覧に名前・slug・カテゴリ・モジュール数・有効/無効を出す', async () => {
    await mount()
    const rows = wrapper!.findAll('tbody tr').map((tr) => tr.findAll('td').slice(0, 5).map((td) => td.text()))
    expect(rows).toEqual([
      ['スポーツ', 'sports', 'sports', '1', '有効'],
      ['旧', 'old', '-', '0', '無効'],
    ])
  })

  it('0件は空の案内を出す', async () => {
    api.getSystemTemplates.mockResolvedValue({ data: [] })
    await mount()
    expect(wrapper!.text()).toContain('テンプレートがありません')
    expect(testid('admin-templates-error-state')).toBeNull()
  })

  it('取得失敗は空表示にせずエラー表示を出し、再試行できる', async () => {
    api.getSystemTemplates.mockRejectedValueOnce(httpError(500))
    await mount()
    expect(testid('admin-templates-error-state')).not.toBeNull()
    expect(wrapper!.text()).not.toContain('テンプレートがありません')
    await press(testid('admin-templates-error-state-retry'))
    expect(wrapper!.findAll('tbody tr')).toHaveLength(2)
  })

  it('作成は name と slug がそろうまで送れず、入力値とモジュールを送る', async () => {
    await mount()
    await press(testid('template-create'))
    const submit = () => testid('template-submit') as HTMLButtonElement
    expect(submit().disabled).toBe(true)
    await type('template-name', '新規')
    await type('template-slug', 'Bad Slug')
    expect(submit().disabled).toBe(true)
    await type('template-slug', 'new-one')
    wrapper!.findComponent(MultiSelect).vm.$emit('update:modelValue', [10])
    await flushPromises()
    await press(submit())
    expect(api.createTemplate).toHaveBeenCalledWith({
      name: '新規', slug: 'new-one', description: '', category: '', moduleIds: [10],
    })
    expect(messages(notice.success)).toEqual(['テンプレートを作成しました'])
  })

  it('slug 重複(409)は専用の文言を出し、ダイアログを閉じない', async () => {
    api.createTemplate.mockRejectedValue(httpError(409))
    await mount()
    await press(testid('template-create'))
    await type('template-name', '新規')
    await type('template-slug', 'sports')
    await press(testid('template-submit'))
    expect(messages(notice.error)).toEqual(['このスラッグは使われています（削除済みのテンプレートを含みます）'])
    expect(testid('template-slug')).not.toBeNull()
  })

  it('編集の 409 は slug の重複とは出さない（編集では slug を送らない）', async () => {
    api.updateTemplate.mockRejectedValue(httpError(409))
    await mount()
    await press(testid('template-edit-1'))
    await press(testid('template-submit'))
    expect(messages(notice.error)).toEqual(['保存に失敗しました'])
  })

  it('編集では slug を変えられず、更新内容だけを送る', async () => {
    await mount()
    await press(testid('template-edit-1'))
    expect((testid('template-slug') as HTMLInputElement).disabled).toBe(true)
    await type('template-name', '改名')
    await press(testid('template-submit'))
    expect(api.updateTemplate).toHaveBeenCalledWith(1, {
      name: '改名', description: '説明', category: 'sports', moduleIds: [10],
    })
    expect(messages(notice.success)).toEqual(['テンプレートを更新しました'])
  })

  it('有効/無効を切り替える。失敗は通知する', async () => {
    await mount()
    const toggle = async () => {
      await wrapper!.findAll('input[role="switch"]')[0]!.trigger('change')
      await flushPromises()
    }
    await toggle()
    expect(api.updateTemplate).toHaveBeenCalledWith(1, { isActive: false })
    expect(messages(notice.success)).toEqual(['テンプレートを無効にしました'])
    api.updateTemplate.mockRejectedValue(httpError(500))
    await toggle()
    expect(messages(notice.error)).toEqual(['状態の変更に失敗しました'])
  })

  it('切替に失敗したらスイッチは元の状態に戻り、一覧を取り直す', async () => {
    api.updateTemplate.mockRejectedValue(httpError(500))
    await mount()
    const input = () => wrapper!.findAll<HTMLInputElement>('input[role="switch"]')[0]!
    expect(input().element.checked).toBe(true)
    await input().trigger('change')
    await flushPromises()
    expect(input().element.checked).toBe(true)
    expect(api.getSystemTemplates).toHaveBeenCalledTimes(2)
  })

  it('削除に失敗したら通知して一覧を取り直す', async () => {
    api.deleteTemplate.mockRejectedValue(httpError(404))
    await mount()
    api.getSystemTemplates.mockResolvedValue({ data: [closed] })
    await press(testid('template-delete-1'))
    await press(testid('template-delete-confirm'))
    expect(messages(notice.error)).toEqual(['削除に失敗しました'])
    expect(wrapper!.findAll('tbody tr')).toHaveLength(1)
  })

  it('削除は確認ダイアログで確定してから実行する', async () => {
    await mount()
    await press(testid('template-delete-1'))
    expect(dialog().textContent).toContain('「スポーツ」を削除しますか？')
    expect(api.deleteTemplate).not.toHaveBeenCalled()
    await press(testid('template-delete-confirm'))
    expect(api.deleteTemplate).toHaveBeenCalledWith(1)
    expect(messages(notice.success)).toEqual(['テンプレートを削除しました'])
  })
})
