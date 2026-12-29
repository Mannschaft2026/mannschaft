// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, reactive, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import dayjs from 'dayjs'
import utc from 'dayjs/plugin/utc'
import timezone from 'dayjs/plugin/timezone'
import Dashboard from '~/pages/organizations/[slug]/residence-status/dashboard.vue'

dayjs.extend(utc)
dayjs.extend(timezone)

const api = vi.hoisted(() => ({ listVisits: vi.fn() }))
const route = reactive({ params: { slug: 'org-a' } })
mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, te: () => true }))
mockNuxtImport('useActivitySnapshotApi', () => () => ({ getDashboard: vi.fn().mockResolvedValue({ data: null }) }))
mockNuxtImport('useAnnualReviewApi', () => () => ({ listReviews: vi.fn().mockResolvedValue({ data: [] }), createReview: vi.fn(), closeReview: vi.fn() }))
mockNuxtImport('useMonitoringVisitApi', () => () => ({ listVisitsByCommittee: api.listVisits }))
mockNuxtImport('useOrgWideSafetyCheckApi', () => () => ({ triggerSafetyCheck: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('UTC'), formatDate: (value: string) => value }))

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((resolvePromise, rejectPromise) => { resolve = resolvePromise; reject = rejectPromise })
  return { promise, resolve, reject }
}
type VisitResult = { data: { id: string }[] }
const Button = defineComponent({
  props: ['label', 'loading'],
  setup: props => () => h('button', { 'data-label': props.label, 'data-loading': String(!!props.loading) }, props.label),
})
const InputText = defineComponent({
  props: ['modelValue'], emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('input', { value: props.modelValue, onInput: (event: Event) => emit('update:modelValue', (event.target as HTMLInputElement).value) }),
})
const DataTable = defineComponent({ name: 'DataTable', props: ['value'], setup: props => () => h('div', { 'data-table': '' }, JSON.stringify(props.value)) })
const DashboardErrorState = defineComponent({
  name: 'DashboardErrorState', props: ['error', 'showRetry'], emits: ['retry'],
  setup: (_, { emit }) => () => h('button', { 'data-retry': '', onClick: () => emit('retry') }, 'retry'),
})
const passthrough = defineComponent({ setup: (_, { slots }) => () => h('div', slots.default?.()) })
function render() {
  return mount(Dashboard, { global: {
    mocks: { $t: (key: string) => key },
    stubs: { Button, InputText, DataTable, DashboardErrorState, TabView: passthrough, TabPanel: passthrough, Dialog: true, Column: true, Tag: true, Textarea: true, LoadingBounce: true },
  } })
}
type Wrapper = ReturnType<typeof render>
const wrappers: Wrapper[] = []
async function setup() { const wrapper = render(); wrappers.push(wrapper); await flushPromises(); return wrapper }
async function search(wrapper: Wrapper, committee: string) {
  await wrapper.findAll('input').at(-1)!.setValue(committee)
  await wrapper.get('[data-label="button.search"]').trigger('click')
  await flushPromises()
}
const rows = (wrapper: Wrapper) => wrapper.findAllComponents(DataTable).at(-1)?.props('value')
const loading = (wrapper: Wrapper) => wrapper.get('[data-label="button.search"]').attributes('data-loading') === 'true'
beforeEach(() => { api.listVisits.mockReset(); route.params.slug = 'org-a' })
afterEach(() => { wrappers.splice(0).forEach(wrapper => wrapper.unmount()); vi.restoreAllMocks() })

describe('CMP-261121-2131 ダッシュボード訪問記録の最新応答', () => {
  it.each(['success', 'failure'] as const)('古い%sは新しい一覧・エラーを上書きしない', async (outcome) => {
    const old = deferred<VisitResult>(); const latest = deferred<VisitResult>()
    api.listVisits.mockReturnValueOnce(old.promise).mockReturnValueOnce(latest.promise)
    const log = vi.spyOn(console, 'error').mockImplementation(() => {})
    const wrapper = await setup()
    await search(wrapper, '1'); await search(wrapper, '2')
    latest.resolve({ data: [{ id: 'new' }] }); await flushPromises()
    if (outcome === 'success') old.resolve({ data: [{ id: 'old' }] }); else old.reject(new Error('stale'))
    await flushPromises()
    expect(rows(wrapper)).toEqual([{ id: 'new' }])
    expect(wrapper.findComponent(DashboardErrorState).exists()).toBe(false)
    expect(log).not.toHaveBeenCalled()
  })

  it.each(['success', 'failure'] as const)('古い%sのfinallyは新しい要求の読み込み表示を消さない', async (outcome) => {
    const old = deferred<VisitResult>(); const latest = deferred<VisitResult>()
    api.listVisits.mockReturnValueOnce(old.promise).mockReturnValueOnce(latest.promise)
    vi.spyOn(console, 'error').mockImplementation(() => {})
    const wrapper = await setup()
    await search(wrapper, '1'); await search(wrapper, '2')
    if (outcome === 'success') old.resolve({ data: [{ id: 'old' }] }); else old.reject(new Error('stale'))
    await flushPromises()
    expect(loading(wrapper)).toBe(true)
    expect(wrapper.findComponent(DashboardErrorState).exists()).toBe(false)
    latest.resolve({ data: [] }); await flushPromises()
    expect(loading(wrapper)).toBe(false)
    expect(rows(wrapper)).toEqual([])
  })

  it('最新の失敗は空一覧と区別し、本文をログへ出さず同じ条件で再試行する', async () => {
    const failure = { statusCode: 500, data: { message: 'dummy-private-detail' } }
    api.listVisits.mockResolvedValueOnce({ data: [{ id: 'previous' }] }).mockRejectedValueOnce(failure).mockResolvedValueOnce({ data: [] })
    const log = vi.spyOn(console, 'error').mockImplementation(() => {})
    const wrapper = await setup()
    await search(wrapper, '1'); await search(wrapper, '2')
    const error = wrapper.getComponent(DashboardErrorState)
    expect(error.props('error')).toEqual(failure)
    expect(error.props('showRetry')).toBe(true)
    expect(wrapper.findAllComponents(DataTable)).toHaveLength(1)
    expect(wrapper.text()).not.toContain('dummy-private-detail')
    expect(log).not.toHaveBeenCalled()
    await error.get('[data-retry]').trigger('click'); await flushPromises()
    expect(api.listVisits).toHaveBeenLastCalledWith('org-a', 2)
    expect(wrapper.findComponent(DashboardErrorState).exists()).toBe(false)
    expect(rows(wrapper)).toEqual([])
  })

  it.each([null, undefined])('理由が%sの失敗も空一覧へ戻さず再試行できる', async (reason) => {
    api.listVisits.mockRejectedValueOnce(reason).mockResolvedValueOnce({ data: [] })
    const log = vi.spyOn(console, 'error').mockImplementation(() => {})
    const wrapper = await setup(); await search(wrapper, '1')
    expect(wrapper.findComponent(DashboardErrorState).exists()).toBe(true)
    expect(wrapper.findAllComponents(DataTable)).toHaveLength(1)
    expect(log).not.toHaveBeenCalled()
    await wrapper.get('[data-retry]').trigger('click'); await flushPromises()
    expect(wrapper.findComponent(DashboardErrorState).exists()).toBe(false)
    expect(rows(wrapper)).toEqual([])
  })

  it.each(['success', 'failure'] as const)('古い%sは最新の失敗表示を消さない', async (outcome) => {
    const old = deferred<VisitResult>(); const latest = deferred<VisitResult>()
    api.listVisits.mockReturnValueOnce(old.promise).mockReturnValueOnce(latest.promise)
    const wrapper = await setup(); await search(wrapper, '1'); await search(wrapper, '2')
    const failure = { statusCode: 500 }
    latest.reject(failure); await flushPromises()
    if (outcome === 'success') old.resolve({ data: [{ id: 'old' }] }); else old.reject(new Error('stale'))
    await flushPromises()
    expect(wrapper.getComponent(DashboardErrorState).props('error')).toEqual(failure)
    expect(wrapper.findAllComponents(DataTable)).toHaveLength(1)
    expect(loading(wrapper)).toBe(false)
  })

  it('入力変更と同じtickで検索しても新しい要求を失効させない', async () => {
    const latest = deferred<VisitResult>(); api.listVisits.mockReturnValueOnce(latest.promise)
    const wrapper = await setup()
    const input = wrapper.findAll('input').at(-1)!.element
    input.value = '2'; input.dispatchEvent(new Event('input', { bubbles: true }))
    wrapper.get('[data-label="button.search"]').element.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    await flushPromises()
    expect(api.listVisits).toHaveBeenCalledExactlyOnceWith('org-a', 2)
    expect(loading(wrapper)).toBe(true)
    latest.resolve({ data: [{ id: 'new' }] }); await flushPromises()
    expect(rows(wrapper)).toEqual([{ id: 'new' }])
  })

  it.each(['', '2'] as const)('入力を%sへ変えた時点で旧要求を失効させる', async (value) => {
    const old = deferred<VisitResult>(); api.listVisits.mockReturnValueOnce(old.promise)
    const wrapper = await setup(); await search(wrapper, '1')
    await wrapper.findAll('input').at(-1)!.setValue(value)
    old.resolve({ data: [{ id: 'old' }] }); await flushPromises()
    expect(rows(wrapper)).toEqual([])
    expect(loading(wrapper)).toBe(false)
  })

  it('組織を切り替えた時点で旧失敗を失効させる', async () => {
    const old = deferred<VisitResult>(); api.listVisits.mockReturnValueOnce(old.promise)
    const log = vi.spyOn(console, 'error').mockImplementation(() => {})
    const wrapper = await setup(); await search(wrapper, '1')
    route.params.slug = 'org-b'; await flushPromises()
    old.reject(new Error('old-org')); await flushPromises()
    expect(loading(wrapper)).toBe(false)
    expect(wrapper.findComponent(DashboardErrorState).exists()).toBe(false)
    expect(log).not.toHaveBeenCalled()
  })

  it.each(['success', 'failure'] as const)('破棄後の%sは反映もログ出力もしない', async (outcome) => {
    const old = deferred<VisitResult>(); api.listVisits.mockReturnValueOnce(old.promise)
    const log = vi.spyOn(console, 'error').mockImplementation(() => {})
    const wrapper = await setup(); await search(wrapper, '1'); wrapper.unmount()
    if (outcome === 'success') old.resolve({ data: [{ id: 'old' }] }); else old.reject(new Error('unmounted'))
    await flushPromises()
    expect(log).not.toHaveBeenCalled()
  })
})
