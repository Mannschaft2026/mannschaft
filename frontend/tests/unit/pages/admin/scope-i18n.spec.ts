import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import DashboardPage from '~/pages/admin/dashboard.vue'
import ScheduleSettingsPage from '~/pages/admin/schedule-settings.vue'
import SnsSettingsPage from '~/pages/admin/sns-settings.vue'

/**
 * チーム・組織の設定画面のうち、実行中の値を埋め込む文言と、表示言語の切替への追従を確かめる（CMP-260905-2214）。
 */
const { api, notice } = vi.hoisted(() => ({
  api: {
    listFeeds: vi.fn(),
    deleteFeed: vi.fn(),
    getDashboard: vi.fn(),
    getModuleCatalog: vi.fn(),
    toggleModule: vi.fn(),
    getCategories: vi.fn(),
    createCategory: vi.fn(),
    updateCategory: vi.fn(),
    deleteCategory: vi.fn(),
  },
  notice: { success: vi.fn(), error: vi.fn() },
}))
mockNuxtImport('useSnsFeedApi', () => () => api)
mockNuxtImport('useAdminDashboardApi', () => () => api)
mockNuxtImport('useScheduleApi', () => () => api)
mockNuxtImport('useMyAffiliationLookup', () => () => ({
  findMyAffiliation: vi.fn().mockResolvedValue({ slug: 'team-1', role: 'ADMIN' }),
}))
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useAdminScopeGuard', () => () => ({ ready: ref(true) }))

const setLocale = (locale: 'ja' | 'en') => useNuxtApp().$i18n.setLocale(locale)

describe('チーム・組織の設定画面の表示言語', () => {
  // 初回の切替は言語ファイル一式の読み込みを伴い、混んだ環境ではテスト1件の制限時間を超えるため、先に済ませる
  beforeAll(async () => {
    await setLocale('en')
    await setLocale('ja')
  }, 60_000)

  beforeEach(async () => {
    vi.clearAllMocks()
    await setLocale('ja')
    useScopeStore().setTeamScope(1, 'チーム')
  })

  // 表示言語の切替は毎回、その言語のファイル一式の読み込みを伴う。混んだ環境では既定の5秒を超えるため、上限を延ばす
  it('SNS: 一覧と確認文が ja では従来どおりで、en へ切り替えると追従する', async () => {
    api.listFeeds.mockResolvedValue({
      data: [
        { id: 1, provider: 'INSTAGRAM', accountUsername: 'team', displayCount: 6, isActive: true },
        { id: 2, provider: 'INSTAGRAM', accountUsername: 'club', displayCount: 3, isActive: false },
      ],
    })
    const confirm = vi.fn(() => true)
    vi.stubGlobal('confirm', confirm)
    const wrapper = await mountSuspended(SnsSettingsPage)
    await flushPromises()
    const rows = () => wrapper.findAll('tbody tr').map((tr) => tr.findAll('td').slice(0, 4).map((td) => td.text()))
    const remove = async () => {
      await wrapper.find('tbody .pi-trash').element.closest('button')!.click()
      await flushPromises()
    }

    expect(rows()).toEqual([['Instagram', '@team', '有効', '6件'], ['Instagram', '@club', '無効', '3件']])
    await remove()
    expect(confirm).toHaveBeenLastCalledWith('「@team」の連携を削除しますか？')
    expect(notice.success).toHaveBeenLastCalledWith('削除しました')

    await setLocale('en')
    await flushPromises()
    expect(rows()).toEqual([['Instagram', '@team', 'Active', '6'], ['Instagram', '@club', 'Inactive', '3']])
    await remove()
    expect(confirm).toHaveBeenLastCalledWith('Delete the integration with "@team"?')
    expect(notice.success).toHaveBeenLastCalledWith('Deleted')
    vi.unstubAllGlobals()
  }, 60_000)

  it.each([
    ['ja', '管理者ダッシュボード', ['モジュールを無効にしました', 'モジュールを有効にしました'], 'モジュールの切替に失敗しました'],
    ['en', 'Admin dashboard', ['Module disabled', 'Module enabled'], 'Failed to switch the module'],
  ] as const)('%s: ダッシュボードのモジュールの切替の通知', async (locale, title, notices, failed) => {
    await setLocale(locale)
    api.getDashboard.mockResolvedValue({})
    api.getModuleCatalog.mockResolvedValue({
      modules: [{ moduleId: 1, name: 'M', isEnabled: true, levelAvailable: true }], planLimit: 10, enabledCount: 1,
    })
    const wrapper = await mountSuspended(DashboardPage)
    await flushPromises()
    expect(wrapper.find('h1').text()).toBe(title)
    await wrapper.findAll('[role="tab"]')[1]!.trigger('click')
    const toggle = () => wrapper.find('input[role="switch"]').trigger('change')
    for (const message of notices) {
      await toggle()
      await flushPromises()
      expect(notice.success).toHaveBeenLastCalledWith(message)
    }
    api.toggleModule.mockRejectedValueOnce(new Error('x'))
    await toggle()
    await flushPromises()
    expect(notice.error).toHaveBeenLastCalledWith(failed)
  })

  it.each([
    {
      locale: 'ja', add: 'カテゴリを追加', save: '保存', confirmed: '「試合」を削除しますか？',
      notices: ['カテゴリを作成しました', 'カテゴリを更新しました', 'カテゴリを削除しました'],
      failures: ['保存に失敗しました', '削除に失敗しました'],
    },
    {
      locale: 'en', add: 'Add category', save: 'Save', confirmed: 'Delete "試合"?',
      notices: ['Category created', 'Category updated', 'Category deleted'], failures: ['Failed to save', 'Failed to delete'],
    },
  ] as const)('$locale: スケジュールのカテゴリの作成・更新・削除の通知', async ({ locale, add, save, confirmed, notices, failures }) => {
    await setLocale(locale)
    api.getCategories.mockResolvedValue({ data: [{ id: 7, name: '試合', color: '#3B82F6', isDefault: false }] })
    api.createCategory.mockResolvedValue({})
    api.updateCategory.mockResolvedValue({})
    api.deleteCategory.mockResolvedValue({})
    const confirm = vi.fn(() => true)
    vi.stubGlobal('confirm', confirm)
    const wrapper = await mountSuspended(ScheduleSettingsPage, { attachTo: document.body })
    await flushPromises()
    const press = async (button: HTMLButtonElement) => {
      button.click()
      await flushPromises()
    }
    const buttons = () => [...document.querySelectorAll('button')]
    const icon = (name: string) => wrapper.find(`tbody .${name}`).element.closest('button')!
    const submit = async () => {
      const input = document.querySelector<HTMLInputElement>('.p-dialog input')!
      input.value = '試合'
      input.dispatchEvent(new Event('input'))
      await flushPromises()
      await press(buttons().filter((b) => b.textContent!.trim() === save).at(-1)!)
    }

    await press(buttons().find((b) => b.textContent!.trim() === add)!)
    await submit()
    await press(icon('pi-pencil'))
    await submit()
    await press(icon('pi-trash'))
    expect(confirm).toHaveBeenLastCalledWith(confirmed)
    expect(notice.success.mock.calls.map(([message]) => message)).toEqual(notices)

    api.updateCategory.mockRejectedValue(new Error('x'))
    api.deleteCategory.mockRejectedValue(new Error('x'))
    await press(icon('pi-pencil'))
    await submit()
    await press(icon('pi-trash'))
    expect(notice.error.mock.calls.map(([message]) => message)).toEqual(failures)
    wrapper.unmount()
    vi.unstubAllGlobals()
  })
})
