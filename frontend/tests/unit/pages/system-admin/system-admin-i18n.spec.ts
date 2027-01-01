import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import AnalyticsPage from '~/pages/system-admin/analytics.vue'
import BetaRestrictionPage from '~/pages/system-admin/beta-restriction.vue'
import EmailOutboxDetailPage from '~/pages/system-admin/email-outbox/[id].vue'
import EmailOutboxPage from '~/pages/system-admin/email-outbox/index.vue'
import FeedbacksPage from '~/pages/system-admin/feedbacks.vue'
import IncidentBannersPage from '~/pages/system-admin/incident-banners/index.vue'
import NavFeaturesPage from '~/pages/system-admin/nav-features.vue'
import VillageCategoriesPage from '~/pages/system-admin/village-categories.vue'

/**
 * システム管理画面のうち、実機では出しにくい部分（失敗の通知・集計値・件数・期間・無題）の文言を
 * 確かめる（CMP-260905-2214）。画面の操作と6言語の表示は実機 spec で確かめる。
 */
const { api, notice } = vi.hoisted(() => {
  const names = [
    'getRevenueSummary', 'getRevenueTrend', 'getUsersTrend', 'getChurnAnalysis', 'getModuleRanking',
    'getBetaRestrictionConfig', 'updateBetaRestrictionConfig',
    'fetchList', 'fetchMetrics', 'fetchDetail', 'retryDeadLetter', 'cancelPending',
    'getFeedbacks', 'respondToFeedback', 'updateFeedbackStatus',
    'fetchSuggestions',
    'listNavFeatures', 'createNavFeature', 'updateNavFeature', 'deleteNavFeature',
    'fetchAdminCategories', 'createCategory', 'updateCategory', 'deleteCategory',
  ] as const
  const error = vi.fn()
  const success = vi.fn()
  return {
    api: Object.fromEntries(names.map((n) => [n, vi.fn()])) as Record<(typeof names)[number], ReturnType<typeof vi.fn>>,
    notice: { success, error, showSuccess: success, showError: error, info: vi.fn(), warn: vi.fn() },
  }
})
mockNuxtImport('useSystemAdminAnalyticsApi', () => () => api)
mockNuxtImport('useSystemAdminApi', () => () => api)
mockNuxtImport('useEmailOutboxAdminApi', () => () => api)
mockNuxtImport('useSystemAdminFeedbackApi', () => () => api)
mockNuxtImport('useIncidentBannerAdmin', () => () => api)
mockNuxtImport('useNavSettingsApi', () => () => api)
mockNuxtImport('useVillageCategoryApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useAuthStore', () => () => ({ isSystemAdmin: true, loadFromStorage: () => {} }))

let wrapper: VueWrapper | undefined
async function mount(page: Component) {
  wrapper?.unmount()
  wrapper = await mountSuspended(page, { attachTo: document.body })
  await flushPromises()
  return wrapper
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const messages = (fn: typeof notice.success) => fn.mock.calls.map(([message]) => message)
const failing = () => Promise.reject(new Error('x'))
const confirmMock = vi.fn(() => true)

const nav = {
  key: 'todo', labelKey: 'nav.todo', icon: 'pi pi-check', path: '/todo', fixed: false, subscriptionRequired: true,
  sortOrder: 1, mobileVisible: true, createdAt: '', updatedAt: '',
}
const category = { id: 'c1', name: 'C', parentId: null, displayOrder: 1, children: [] }
const mail = {
  id: 'm1', status: 'SENT', templateKind: 'K', sourceDomain: 'D', sourceEventId: null, locale: 'ja', retryCount: 0,
  createdAt: '2026-01-01T00:00:00Z', nextAttemptAt: null, sentAt: null, lastError: null,
}
const click = async (selector: string) => {
  ;(document.querySelector(selector)!.closest('button') as HTMLButtonElement).click()
  await flushPromises()
}
const dialog = () => [...document.querySelectorAll<HTMLElement>('.p-dialog')].at(-1)!
const dialogTexts = (selector: string) => [...dialog().querySelectorAll(selector)].map((e) => e.textContent!.trim())
async function submitDialog(label: string) {
  const button = [...dialog().querySelectorAll('button')].find((b) => b.textContent!.trim() === label)
  button!.click()
  await flushPromises()
}

describe('システム管理画面の表示言語', () => {
  // 初回の切替は言語ファイル一式の読み込みを伴い、混んだ環境ではテスト1件の制限時間を超えるため、先に済ませる
  beforeAll(async () => {
    const { $i18n } = useNuxtApp()
    await $i18n.setLocale('en')
    await $i18n.setLocale('ja')
  }, 60_000)

  beforeEach(() => {
    vi.stubGlobal('confirm', confirmMock)
    confirmMock.mockClear()
    for (const fn of Object.values(api)) fn.mockReset().mockResolvedValue({ data: [] })
    for (const fn of Object.values(notice)) fn.mockReset()
    vi.spyOn(console, 'error').mockImplementation(() => {})
    vi.spyOn(console, 'warn').mockImplementation(() => {})
  })
  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it.each([
    {
      locale: 'ja', period: '今月',
      titles: ['ビジネス分析', '収益トレンド', 'ユーザー増減', 'モジュール別収益ランキング'],
      kpis: ['前月比 12.5%', '有料ユーザー: 1,200名', '転換率: 30.0%', '解約率（直近）2.0%'],
      headers: ['#', 'モジュール名', '利用チーム数', '収益（円）', '収益シェア', '成長率', '解約率'],
    },
    {
      locale: 'en', period: 'This month',
      titles: ['Business analytics', 'Revenue trend', 'User growth and churn', 'Revenue ranking by module'],
      kpis: ['12.5% vs. previous month', 'Paying users: 1,200', 'Conversion rate: 30.0%', 'Churn rate (latest)2.0%'],
      headers: ['#', 'Module name', 'Active teams', 'Revenue (JPY)', 'Revenue share', 'Growth rate', 'Churn rate'],
    },
  ] as const)('$locale: 分析の期間・集計値・表の見出し', async ({ locale, period, titles, kpis, headers }) => {
    await useNuxtApp().$i18n.setLocale(locale)
    api.getRevenueSummary.mockResolvedValue({
      data: { mrr: 5000, mrrGrowthRate: 0.125, totalActiveUsers: 4000, payingUsers: 1200, payingRatio: 0.3 },
    })
    api.getChurnAnalysis.mockResolvedValue({ data: { points: [{ userChurnRate: 0.02 }] } })
    await mount(AnalyticsPage)
    expect(wrapper!.findAll('h1, h2').map((h) => h.text())).toEqual(titles)
    for (const kpi of [period, ...kpis]) expect(text()).toContain(kpi)
    expect(wrapper!.findAll('thead th').map((th) => th.text())).toEqual(headers)
  })

  it.each([
    {
      locale: 'ja', title: 'ナビゲーション機能管理',
      headers: ['キー', 'i18nキー', 'アイコン', 'パス', '順序', '固定', '課金', '有効', '操作'],
      labels: ['i18nキー', 'アイコン', 'パス', '表示順'], switches: ['有効', '課金必須', 'モバイル表示'], keyLabel: 'キー（^[a-z0-9-]+$）',
      paid: '課金', edit: '編集: todo', update: '更新', add: '追加', confirm: '「todo」を削除しますか？',
      done: ['無効にしました', '有効にしました', '更新しました', '追加しました', '削除しました'],
      failed: ['更新に失敗しました', '更新に失敗しました', '更新に失敗しました', '追加に失敗しました', '削除に失敗しました'],
      loadFailed: '取得に失敗しました',
    },
    {
      locale: 'en', title: 'Navigation feature management',
      headers: ['Key', 'i18n key', 'Icon', 'Path', 'Order', 'Fixed', 'Paid', 'Enabled', 'Actions'],
      labels: ['i18n key', 'Icon', 'Path', 'Sort order'], switches: ['Enabled', 'Paid plan required', 'Show on mobile'], keyLabel: 'Key (^[a-z0-9-]+$)',
      paid: 'Paid', edit: 'Edit: todo', update: 'Update', add: 'Add', confirm: 'Delete "todo"?',
      done: ['Disabled', 'Enabled', 'Updated', 'Added', 'Deleted'],
      failed: ['Failed to update', 'Failed to update', 'Failed to update', 'Failed to add', 'Failed to delete'],
      loadFailed: 'Failed to load',
    },
  ] as const)('$locale: ナビゲーション機能の操作と通知', async ({ locale, title, headers, labels, switches, keyLabel, paid, edit, update, add, confirm, done, failed, loadFailed }) => {
    await useNuxtApp().$i18n.setLocale(locale)
    for (const fails of [false, true]) {
      if (fails) for (const fn of [api.createNavFeature, api.updateNavFeature, api.deleteNavFeature]) fn.mockImplementation(failing)
      for (const enabled of [true, false]) {
        api.listNavFeatures.mockResolvedValue([{ ...nav, enabled }])
        await mount(NavFeaturesPage)
        expect(wrapper!.find('h1').text()).toBe(title)
        expect(wrapper!.findAll('thead th').map((th) => th.text())).toEqual(headers)
        expect(wrapper!.find('tbody .p-tag').text()).toBe(paid)
        await wrapper!.find('tbody input').trigger('change')
        await flushPromises()
      }
      await click('tbody .pi-pencil')
      expect(dialog().querySelector('.p-dialog-title')!.textContent).toBe(edit)
      expect(dialogTexts('label')).toEqual(labels)
      expect(dialogTexts('span.text-sm')).toEqual(switches)
      await submitDialog(update)
      await mount(NavFeaturesPage)
      await click('.pi-plus')
      expect(dialogTexts('label')).toEqual([keyLabel, ...labels])
      expect(dialogTexts('span.text-sm')).toEqual(switches)
      await submitDialog(add)
      await mount(NavFeaturesPage)
      await click('tbody .pi-trash')
      expect(confirmMock).toHaveBeenLastCalledWith(confirm)
      expect(messages(fails ? notice.error : notice.success)).toEqual(fails ? failed : done)
    }
    notice.error.mockReset()
    api.listNavFeatures.mockImplementation(failing)
    await mount(NavFeaturesPage)
    expect(messages(notice.error)).toEqual([loadFailed])
  })

  it.each([
    {
      locale: 'ja', save: '保存', required: 'カテゴリ名は必須です', tooLong: '64文字以内で入力してください',
      done: ['カテゴリを追加しました', 'カテゴリを編集しました', '削除しました'],
      failed: ['保存に失敗しました', '保存に失敗しました', '削除に失敗しました'],
      loadFailed: '村カテゴリ管理 — 取得に失敗しました', level: '4階層', empty: 'カテゴリはまだ登録されていません',
    },
    {
      locale: 'en', save: 'Save', required: 'Category name is required', tooLong: 'Enter no more than 64 characters',
      done: ['Category added', 'Category updated', 'Deleted'],
      failed: ['Failed to save', 'Failed to save', 'Failed to delete'],
      loadFailed: 'Village Category Management – Failed to load', level: 'Level 4', empty: 'No categories registered yet',
    },
  ] as const)('$locale: 村カテゴリの入力エラー・階層・通知', async ({ locale, save, required, tooLong, done, failed, loadFailed, level, empty }) => {
    await useNuxtApp().$i18n.setLocale(locale)
    api.fetchAdminCategories.mockResolvedValue([])
    await mount(VillageCategoriesPage)
    expect(text()).toContain(empty)
    const type = async (value: string) => {
      const input = dialog().querySelector<HTMLInputElement>('input')!
      input.value = value
      input.dispatchEvent(new Event('input'))
      await flushPromises()
    }
    // 4階層目は画面からは作れないが、データとしてはあり得るため表示を確かめる
    const deep = [1, 2, 3].reduce((child, n) => ({ ...category, id: `p${n}`, children: [child] }), { ...category, id: 'leaf' } as object)
    api.fetchAdminCategories.mockResolvedValue([deep])
    for (const fails of [false, true]) {
      if (fails) for (const fn of [api.createCategory, api.updateCategory, api.deleteCategory]) fn.mockImplementation(failing)
      await mount(VillageCategoriesPage)
      expect(wrapper!.findAll('tbody .p-tag').at(-1)!.text()).toBe(level)
      await click('header .pi-plus')
      await type(' ')
      expect(dialog().textContent).toContain(required)
      await type('a'.repeat(65))
      expect(dialog().textContent).toContain(tooLong)
      await type('N')
      await submitDialog(save)
      await mount(VillageCategoriesPage)
      await click('tbody .pi-pencil')
      await submitDialog(save)
      await mount(VillageCategoriesPage)
      await click('tbody .pi-trash')
      expect(messages(fails ? notice.error : notice.success)).toEqual(fails ? failed : done)
    }
    notice.error.mockReset()
    api.fetchAdminCategories.mockImplementation(failing)
    await mount(VillageCategoriesPage)
    expect(messages(notice.error)).toEqual([loadFailed])
  })

  it('本文が消去済みの再送（409）は一覧・詳細とも専用の文言を出す', async () => {
    await useNuxtApp().$i18n.setLocale('ja')
    const purged = { statusCode: 409, data: { error: { code: 'EMAIL_OUTBOX_PAYLOAD_PURGED' } } }
    const dead = { ...mail, status: 'DEAD_LETTER' }
    api.retryDeadLetter.mockRejectedValue(purged)
    api.fetchMetrics.mockResolvedValue({ data: null })
    api.fetchList.mockResolvedValue({ data: [dead], meta: { total: 1, page: 0, size: 20, totalPages: 1 } })
    await mount(EmailOutboxPage)
    await click('tbody .pi-refresh')
    // 消去済みと分かっている詳細は再試行を出さないため、409 は画面を開いた後に消去された競合で起きる
    api.fetchDetail.mockResolvedValue({
      data: { ...dead, maskedToAddress: null, payloadState: 'PRESENT', sesMessageId: null },
    })
    await mount(EmailOutboxDetailPage)
    await click('.pi-refresh')
    const message = '本文が消去済みのため、再試行できません'
    expect(messages(notice.error)).toEqual([message, message])
  })

  it.each([
    {
      locale: 'ja', title: 'ベータ登録制限', load: '設定の取得に失敗しました', save: '設定の保存に失敗しました', restriction: '制限',
      range: '45 件中 21〜40 件', payload: ['本文の状態', '消去済み', '本文は確認コードやパスワード再設定用 URL などの秘密を含むことがあるため、表示しません。'], untitled: '（タイトルなし）', period: '即時 〜 手動停止まで',
    },
    {
      locale: 'en', title: 'Beta Registration Restriction', load: 'Failed to load settings', save: 'Failed to save settings', restriction: 'Restriction',
      range: '21–40 of 45', payload: ['Body status', 'Deleted', 'The message body is not shown because it may contain secrets such as verification codes or password reset URLs.'], untitled: '(No title)', period: 'Immediate – Until manually stopped',
    },
  ] as const)('$locale: ベータ制限の通知・件数・本文の非表示・無題・掲示期間', async ({ locale, title, load, save, restriction, range, payload, untitled, period }) => {
    await useNuxtApp().$i18n.setLocale(locale)
    api.getBetaRestrictionConfig.mockResolvedValueOnce({
      data: { isEnabled: true, maxTeamId: null, maxOrgId: null, updatedAt: '2026-01-01T00:00:00Z' },
    })
    api.updateBetaRestrictionConfig.mockImplementation(failing)
    await mount(BetaRestrictionPage)
    expect(wrapper!.find('h1').text()).toBe(title)
    expect(wrapper!.findAll('span').map((s) => s.text())).toContain(restriction)
    await click('.pi-save')
    api.getBetaRestrictionConfig.mockImplementation(failing)
    await mount(BetaRestrictionPage)
    expect(messages(notice.error)).toEqual([save, load])

    api.fetchMetrics.mockResolvedValue({ data: null })
    api.fetchList.mockResolvedValue({ data: [mail], meta: { total: 45, page: 1, size: 20, totalPages: 3 } })
    await mount(EmailOutboxPage)
    expect(text()).toContain(range)

    api.fetchDetail.mockResolvedValue({
      data: { ...mail, maskedToAddress: 'ta***@example.com', payloadState: 'PURGED', sesMessageId: null },
    })
    await mount(EmailOutboxDetailPage)
    for (const expected of [...payload, 'ta***@example.com']) expect(text()).toContain(expected)
    expect(wrapper!.find('thead').exists()).toBe(false)

    api.getFeedbacks.mockResolvedValue({
      data: [{ id: 1, category: 'OTHER', title: '', body: 'B', status: 'NEW', voteCount: 0, isAnonymous: true, createdAt: '2026-01-01T00:00:00Z' }],
      meta: { total: 1 },
    })
    await mount(FeedbacksPage)
    expect(wrapper!.find('tbody').text()).toContain(untitled)
    await click('tbody .pi-reply')
    expect(dialog().textContent).toContain(untitled)

    api.fetchList.mockResolvedValue({ data: [{ id: 'b', level: 'INFO', status: 'DRAFT', translations: [] }], meta: { total: 1 } })
    await mount(IncidentBannersPage)
    expect(text()).toContain(period)
  })

  it.each([
    { locale: 'ja', loading: '読み込み中...', previous: '前へ', next: '次へ', edit: '編集', root: 'なし（ルート）' },
    { locale: 'en', loading: 'Loading...', previous: 'Previous', next: 'Next', edit: 'Edit', root: 'None (Root)' },
  ] as const)('$locale: 送信キューの読み込み中とページ送り・バナーの編集ボタン・親カテゴリの「なし」', async ({ locale, loading, previous, next, edit, root }) => {
    await useNuxtApp().$i18n.setLocale(locale)
    const { t } = useNuxtApp().$i18n
    let finish: (value: unknown) => void = () => {}
    api.fetchMetrics.mockResolvedValue({ data: null })
    api.fetchList.mockReturnValue(new Promise((resolve) => (finish = resolve)))
    await mount(EmailOutboxPage)
    expect(text()).toContain(loading)
    expect(text()).not.toContain(t('email_outbox.load_failed'))
    finish({ data: [mail], meta: { total: 45, page: 1, size: 20, totalPages: 3 } })
    await flushPromises()
    expect(text()).not.toContain(loading)
    const pager = wrapper!.findAll('button').filter((b) => b.find('.pi-chevron-left, .pi-chevron-right').exists())
    expect(pager.map((b) => b.attributes('aria-label'))).toEqual([previous, next])
    expect(pager[0]!.text()).toBe(previous)

    api.fetchList.mockResolvedValue({ data: [{ id: 'b', level: 'INFO', published: false, translations: [] }], meta: { total: 1 } })
    await mount(IncidentBannersPage)
    expect(wrapper!.find('tbody .pi-pencil').element.closest('button')!.textContent!.trim()).toBe(edit)

    api.fetchAdminCategories.mockResolvedValue([category])
    await mount(VillageCategoriesPage)
    const parent = () => {
      const label = dialog().querySelector('.p-select-label')!
      return [label.textContent!.trim(), label.getAttribute('aria-label')]
    }
    await click('header .pi-plus')
    expect(parent()).toEqual([root, root])
    await mount(VillageCategoriesPage)
    await click('tbody .pi-pencil')
    expect(parent()).toEqual([root, root])
  })
})
