import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { computed, defineComponent, reactive, ref } from 'vue'

interface Result {
  data: { id: number; title: string }[]
  meta: { total: number; page: number; size: number; totalPages: number }
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((resolvePromise, rejectPromise) => {
    resolve = resolvePromise
    reject = rejectPromise
  })
  return { promise, resolve, reject }
}

const pending: ReturnType<typeof deferred<Result>>[] = []
const route = reactive({ params: { slug: '11' } })
const gateState = ref<'ok' | 'loading' | 'notFound' | 'error'>('ok')
const team = computed(() => ({ id: route.params.slug, slug: route.params.slug, numericId: Number(route.params.slug) }))
let onOk: (() => unknown) | undefined
const notifyError = vi.fn()
const searchJobs = vi.fn((_query: { teamId: number; status: string | null; page: number; size: number }) => {
  const request = deferred<Result>()
  pending.push(request)
  return request.promise
})

mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useJobPostingApi', () => () => ({ searchJobs }))
mockNuxtImport('useNotification', () => () => ({ error: notifyError }))
mockNuxtImport('useTeamAccessGate', () => () => ({
  team, state: gateState, error: ref(null), load: vi.fn(),
  onOk: (fn: () => unknown) => { onOk = fn; void fn() },
}))

const JobsPage = (await import('~/pages/teams/[slug]/jobs/index.vue')).default
const SelectButton = defineComponent({ name: 'SelectButton', props: ['modelValue', 'options'], emits: ['update:modelValue', 'change'], template: '<div />' })
const Paginator = defineComponent({ name: 'Paginator', props: ['totalRecords', 'first', 'rows'], emits: ['page'], template: '<div />' })
const JobPostingCard = defineComponent({ name: 'JobPostingCard', props: ['job'], template: '<span data-testid="job-card">{{ job.title }}</span>' })
const DashboardErrorState = defineComponent({ name: 'DashboardErrorState', props: ['testid', 'error'], emits: ['retry'], template: '<div :data-testid="testid"><button @click="$emit(\'retry\')">retry</button></div>' })
const LoadingBounce = defineComponent({ name: 'LoadingBounce', template: '<div data-testid="jobs-loading" />' })
const PageHeader = defineComponent({ template: '<div><slot name="actions" /></div>' })

async function mountPage() {
  const wrapper = await mountSuspended(JobsPage, {
    global: { stubs: { SelectButton, Paginator, JobPostingCard, DashboardErrorState, LoadingBounce, PageHeader, Button: true, ScopeDeniedEntry: true } },
  })
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof mountPage>>
const wrappers: Wrapper[] = []
async function render() {
  const wrapper = await mountPage()
  wrappers.push(wrapper)
  return wrapper
}
function result(title: string, page = 0, total = 41): Result {
  return { data: [{ id: page + 1, title }], meta: { total, page, size: 20, totalPages: Math.ceil(total / 20) } }
}
async function filter(wrapper: Wrapper, value: string) {
  wrapper.findComponent(SelectButton).vm.$emit('update:modelValue', value)
  await wrapper.vm.$nextTick()
  wrapper.findComponent(SelectButton).vm.$emit('change')
  await flushPromises()
}
async function page(wrapper: Wrapper, value: number) {
  wrapper.findComponent(Paginator).vm.$emit('page', { page: value })
  await flushPromises()
}

describe('CMP-261121-2131 チーム求人一覧の最新応答だけを反映する', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    pending.length = 0
    route.params.slug = '11'
    gateState.value = 'ok'
    onOk = undefined
  })
  afterEach(() => { for (const wrapper of wrappers.splice(0)) wrapper.unmount() })

  it('フィルタの古い成功で、新しい一覧と件数を上書きしない', async () => {
    const wrapper = await render()
    await filter(wrapper, 'OPEN')
    pending[1]!.resolve(result('new', 0, 23))
    await flushPromises()
    pending[0]!.resolve(result('old', 0, 100))
    await flushPromises()
    expect(wrapper.find('[data-testid="job-card"]').text()).toBe('new')
    expect(wrapper.findComponent(Paginator).props('totalRecords')).toBe(23)
  })

  it('古い失敗で最新一覧を消さず、エラーとトーストを出さない', async () => {
    const wrapper = await render()
    await filter(wrapper, 'OPEN')
    pending[1]!.resolve(result('new'))
    await flushPromises()
    pending[0]!.reject(new Error('old failure'))
    await flushPromises()
    expect(wrapper.find('[data-testid="job-card"]').text()).toBe('new')
    expect(wrapper.find('[data-testid="team-jobs-list-error-state"]').exists()).toBe(false)
    expect(notifyError).not.toHaveBeenCalled()
  })

  it.each(['success', 'failure'])('古い%sのfinallyで後続のローディングを消さない', async (settlement) => {
    const wrapper = await render()
    await filter(wrapper, 'OPEN')
    if (settlement === 'success') pending[0]!.resolve(result('old'))
    else pending[0]!.reject(new Error('old failure'))
    await flushPromises()
    expect(wrapper.find('[data-testid="jobs-loading"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="team-jobs-list-error-state"]').exists()).toBe(false)
    expect(notifyError).not.toHaveBeenCalled()
    pending[1]!.resolve(result('new'))
    await flushPromises()
    expect(wrapper.find('[data-testid="jobs-loading"]').exists()).toBe(false)
  })

  it('最新失敗のエラー表示を古い成功で消さず、同じページを再試行する', async () => {
    const wrapper = await render()
    pending[0]!.resolve(result('initial'))
    await flushPromises()
    await page(wrapper, 1)
    await page(wrapper, 2)
    pending[2]!.reject(new Error('current failure'))
    await flushPromises()
    pending[1]!.resolve(result('old page', 1))
    await flushPromises()
    expect(wrapper.find('[data-testid="team-jobs-list-error-state"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="job-card"]').exists()).toBe(false)
    expect(wrapper.findComponent(Paginator).exists()).toBe(false)
    expect(notifyError).toHaveBeenCalledTimes(1)
    await wrapper.find('[data-testid="team-jobs-list-error-state"] button').trigger('click')
    expect(searchJobs).toHaveBeenLastCalledWith({ teamId: 11, status: null, page: 2, size: 20 })
    pending[3]!.resolve(result('retried', 2))
    await flushPromises()
    expect(wrapper.find('[data-testid="job-card"]').text()).toBe('retried')
  })

  it.each(['success', 'failure'])('チームを切り替えてゲート再判定中なら前の%sを反映しない', async (settlement) => {
    const wrapper = await render()
    gateState.value = 'loading'
    route.params.slug = '22'
    await wrapper.vm.$nextTick()
    if (settlement === 'success') pending[0]!.resolve(result('team 11'))
    else pending[0]!.reject(new Error('old team 11'))
    await flushPromises()
    gateState.value = 'ok'
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="job-card"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="team-jobs-list-error-state"]').exists()).toBe(false)
    expect(notifyError).not.toHaveBeenCalled()
    void onOk?.()
    await flushPromises()
    expect(searchJobs).toHaveBeenLastCalledWith({ teamId: 22, status: null, page: 0, size: 20 })
    pending[1]!.resolve(result('team 22'))
    await flushPromises()
    expect(wrapper.find('[data-testid="job-card"]').text()).toBe('team 22')
  })

  it('同じチームのゲートを再判定している間も前の失敗を破棄する', async () => {
    const wrapper = await render()
    gateState.value = 'loading'
    await wrapper.vm.$nextTick()
    pending[0]!.reject(new Error('before gate reload'))
    await flushPromises()
    expect(notifyError).not.toHaveBeenCalled()
    gateState.value = 'ok'
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-testid="team-jobs-list-error-state"]').exists()).toBe(false)
  })

  it('チームをA→B→Aに戻しても以前の失敗を復活させない', async () => {
    const wrapper = await render()
    route.params.slug = '22'
    await wrapper.vm.$nextTick()
    route.params.slug = '11'
    await wrapper.vm.$nextTick()
    pending[0]!.reject(new Error('old team A'))
    await flushPromises()
    expect(notifyError).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="team-jobs-list-error-state"]').exists()).toBe(false)
  })

  it('破棄したページの失敗でトーストを出さない', async () => {
    const wrapper = await render()
    wrapper.unmount()
    wrappers.splice(wrappers.indexOf(wrapper), 1)
    pending[0]!.reject(new Error('after unmount'))
    await flushPromises()
    expect(notifyError).not.toHaveBeenCalled()
  })
})
