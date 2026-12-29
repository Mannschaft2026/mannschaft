import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import InboxList from '~/components/inbox/InboxList.vue'
import DashboardErrorState from '~/components/DashboardErrorState.vue'

const { api } = vi.hoisted(() => ({ api: { getInbox: vi.fn(), getSummary: vi.fn(), getLabels: vi.fn() } }))
mockNuxtImport('useInboxApi', () => () => api)
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '' }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
const item = { id: 'NOTIFICATION:1', title: '既存項目', state: 'UNREAD', sourceType: 'NOTIFICATION', sourceId: 1, labels: [], priority: 'NORMAL' }
const response = (items: object[], page = 0, hasMore = false) => ({ data: { items, page, hasMore, totalEstimated: items.length } })
const wrappers: Array<{ unmount: () => void }> = []
async function render() {
  const pinia = createPinia(); setActivePinia(pinia)
  const wrapper = await mountSuspended(InboxList, { global: { plugins: [pinia], stubs: {
    Button: { props: ['label'], template: '<button><slot />{{ label }}</button>' },
    DashboardErrorState, DashboardEmptyState: { props: ['message'], template: '<div>{{ message }}</div>' },
    Badge: true, NuxtLink: true, InboxLabelManager: true, InboxLabelChip: true, InboxSuggestionChip: true, InboxLabelPicker: true,
  } } })
  wrappers.push(wrapper); await flushPromises(); return wrapper
}
beforeEach(() => {
  api.getInbox.mockReset(); api.getLabels.mockReset(); api.getSummary.mockReset()
  api.getLabels.mockResolvedValue({ data: [] })
  api.getSummary.mockResolvedValue({ data: { byState: {}, byPriority: {}, bySourceType: {} } })
})
afterEach(() => wrappers.splice(0).forEach(w => w.unmount()))
describe('受信箱の取得失敗表示', () => {
  it.each([[401, 'generic'], [403, 'forbidden'], [404, 'notFoundOrForbidden'], [500, 'server']])('%i の表示と再試行', async (status, kind) => {
    api.getInbox.mockRejectedValueOnce({ status }).mockResolvedValueOnce(response([]))
    const w = await render()
    expect(w.text()).toContain(`loadErrorState.states.${kind}.title`)
    expect(w.find('[data-testid="inbox-empty-state"]').exists()).toBe(false)
    await w.get('[data-testid="inbox-list-error-retry"]').trigger('click'); await flushPromises()
    expect(w.find('[data-testid="inbox-list-error"]').exists()).toBe(false)
    expect(w.find('[data-testid="inbox-empty-state"]').exists()).toBe(true)
  })
  it('機能閉鎖と通信断を区別する', async () => {
    api.getInbox.mockRejectedValueOnce({ status: 403, data: { error: { code: 'FEATURE_GATE_001' } } }).mockRejectedValueOnce(new TypeError('Failed to fetch'))
    const w = await render()
    expect(w.text()).toContain('loadErrorState.states.featureDisabled.title')
    await w.get('[data-testid="inbox-list-error-retry"]').trigger('click'); await flushPromises()
    expect(w.text()).toContain('loadErrorState.states.network.title')
  })
  it('タブ切替失敗で旧一覧を表示しない', async () => {
    api.getInbox.mockResolvedValueOnce(response([item])).mockRejectedValueOnce({ status: 500 })
    const w = await render(); expect(w.text()).toContain('既存項目')
    await w.get('[data-testid="inbox-tab-snoozed"]').trigger('click'); await flushPromises()
    expect(w.text()).not.toContain('既存項目')
    expect(w.find('[data-testid="inbox-list-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="inbox-empty-state"]').exists()).toBe(false)
  })
  it('追加取得失敗では一覧を保ち再試行する', async () => {
    api.getInbox.mockResolvedValueOnce(response([item], 0, true)).mockRejectedValueOnce({ status: 500 }).mockResolvedValueOnce(response([], 1))
    const w = await render()
    const more = w.findAll('button').find(b => b.text() === 'inbox.loadMore')!
    await more.trigger('click'); await flushPromises()
    expect(w.text()).toContain('既存項目')
    expect(w.find('[data-testid="inbox-more-error"]').exists()).toBe(true)
    await w.get('[data-testid="inbox-more-error-retry"]').trigger('click'); await flushPromises()
    expect(w.find('[data-testid="inbox-more-error"]').exists()).toBe(false)
    expect(w.text()).toContain('既存項目')
  })
})
