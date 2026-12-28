import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, reactive, ref } from 'vue'

const route = reactive({ params: { slug: 'alpha-team' } })
const team = ref<{ id: string; slug?: string; numericId?: number } | null>(null)
const gateState = ref<'ok' | 'loading' | 'notFound' | 'error'>('ok')
let onOk: (() => unknown) | undefined
const notifyError = vi.fn()
const reloadGate = vi.fn()
const searchJobs = vi.fn().mockResolvedValue({
  data: [{ id: 8, title: 'team job' }], meta: { total: 41, page: 0, size: 20, totalPages: 3 },
})

mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useJobPostingApi', () => () => ({ searchJobs }))
mockNuxtImport('useNotification', () => () => ({ error: notifyError }))
mockNuxtImport('useTeamAccessGate', () => () => ({
  team, state: gateState, error: ref(null), load: reloadGate,
  onOk: (fn: () => unknown) => { onOk = fn; void fn() },
}))

const JobsPage = (await import('~/pages/teams/[slug]/jobs/index.vue')).default
const SelectButton = defineComponent({ name: 'SelectButton', props: ['modelValue', 'options'], emits: ['update:modelValue', 'change'], template: '<div />' })
const Paginator = defineComponent({ name: 'Paginator', props: ['totalRecords', 'first', 'rows'], emits: ['page'], template: '<div />' })
const JobPostingCard = defineComponent({ name: 'JobPostingCard', props: ['job'], template: '<span data-testid="job-card">{{ job.title }}</span>' })
const DashboardErrorState = defineComponent({ name: 'DashboardErrorState', props: ['testid', 'error'], emits: ['retry'], template: '<div :data-testid="testid"><button @click="$emit(\'retry\')">retry</button></div>' })
const Button = defineComponent({ name: 'Button', props: ['label'], emits: ['click'], template: '<button :data-label="label" @click="$emit(\'click\')">{{ label }}</button>' })
const PageHeader = defineComponent({ template: '<div><slot name="actions" /></div>' })

async function mountPage() {
  const wrapper = await mountSuspended(JobsPage, {
    global: { stubs: { SelectButton, Paginator, JobPostingCard, DashboardErrorState, PageHeader, Button, ScopeDeniedEntry: true, LoadingBounce: true } },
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

describe('CMP-261123-1830 求人検索にはチーム詳細の数値IDを使う', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    route.params.slug = 'alpha-team'
    team.value = { id: 'alpha-team', slug: 'alpha-team', numericId: 42 }
    gateState.value = 'ok'
    onOk = undefined
  })
  afterEach(() => { for (const wrapper of wrappers.splice(0)) wrapper.unmount() })

  it('英数字slugの一覧・フィルタ・ページ取得を同じ数値IDで行い、画面URLにはslugを残す', async () => {
    const wrapper = await render()
    expect(searchJobs).toHaveBeenLastCalledWith({ teamId: 42, status: null, page: 0, size: 20 })
    expect(wrapper.find('[data-testid="job-card"]').text()).toBe('team job')
    wrapper.findComponent(SelectButton).vm.$emit('update:modelValue', 'OPEN')
    await wrapper.vm.$nextTick()
    wrapper.findComponent(SelectButton).vm.$emit('change')
    await flushPromises()
    expect(searchJobs).toHaveBeenLastCalledWith({ teamId: 42, status: 'OPEN', page: 0, size: 20 })
    wrapper.findComponent(Paginator).vm.$emit('page', { page: 1 })
    await flushPromises()
    expect(searchJobs).toHaveBeenLastCalledWith({ teamId: 42, status: 'OPEN', page: 1, size: 20 })
    const push = vi.spyOn(wrapper.vm.$router, 'push').mockResolvedValue(undefined)
    await wrapper.find('[data-label="jobmatching.list.createButton"]').trigger('click')
    await wrapper.find('.cursor-pointer').trigger('click')
    expect(push.mock.calls).toEqual([['/teams/alpha-team/jobs/new'], ['/teams/alpha-team/jobs/8']])
    push.mockRestore()
  })

  it('slugを持たない旧応答も同じチームのURL識別子idで確認する', async () => {
    team.value = { id: 'alpha-team', numericId: 42 }
    await render()
    expect(searchJobs).toHaveBeenLastCalledWith(expect.objectContaining({ teamId: 42 }))
  })

  it.each([true, false])('大文字URLでも解決済みチームを検索する（slugあり=%s）', async (hasSlug) => {
    route.params.slug = 'ALPHA-TEAM'
    team.value = hasSlug ? { id: 'alpha-team', slug: 'alpha-team', numericId: 42 } : { id: 'alpha-team', numericId: 42 }
    const wrapper = await render()
    expect(searchJobs).toHaveBeenCalledWith({ teamId: 42, status: null, page: 0, size: 20 })
    expect(wrapper.find('[data-testid="job-card"]').text()).toBe('team job')
  })

  it('大文字小文字だけのURL切替でもゲート再判定前は旧チームを使わない', async () => {
    const wrapper = await render()
    searchJobs.mockClear()
    route.params.slug = 'ALPHA-TEAM'
    wrapper.findComponent(SelectButton).vm.$emit('change')
    await flushPromises()
    expect(searchJobs).not.toHaveBeenCalled()
    gateState.value = 'loading'
    await wrapper.vm.$nextTick()
    team.value = { id: 'alpha-team', slug: 'alpha-team', numericId: 42 }
    gateState.value = 'ok'
    void onOk?.()
    await flushPromises()
    expect(searchJobs).toHaveBeenCalledTimes(1)
    expect(searchJobs).toHaveBeenCalledWith({ teamId: 42, status: null, page: 0, size: 20 })
  })

  it('旧ゲートがokになった同じflushでURLが変わると、遅れた旧onOkは新URLを承認しない', async () => {
    gateState.value = 'loading'
    const wrapper = await render()
    const stop = wrapper.vm.$watch(() => gateState.value, (state) => {
      if (state === 'ok') void onOk?.()
    })
    gateState.value = 'ok'
    route.params.slug = 'ALPHA-TEAM'
    await wrapper.vm.$nextTick()
    await flushPromises()
    expect(searchJobs).not.toHaveBeenCalled()
    gateState.value = 'loading'
    await wrapper.vm.$nextTick()
    gateState.value = 'ok'
    await wrapper.vm.$nextTick()
    await flushPromises()
    expect(searchJobs).toHaveBeenCalledTimes(1)
    expect(searchJobs).toHaveBeenCalledWith({ teamId: 42, status: null, page: 0, size: 20 })
    stop()
  })

  it('大文字小文字のURL切替後に旧検索が返っても新しい一覧を上書きしない', async () => {
    let resolveOld!: (value: { data: { id: number; title: string }[]; meta: { total: number; page: number; size: number; totalPages: number } }) => void
    searchJobs.mockImplementationOnce(() => new Promise((resolve) => { resolveOld = resolve }))
    const wrapper = await render()
    route.params.slug = 'ALPHA-TEAM'
    gateState.value = 'loading'
    await wrapper.vm.$nextTick()
    gateState.value = 'ok'
    void onOk?.()
    await flushPromises()
    expect(wrapper.find('[data-testid="job-card"]').text()).toBe('team job')
    resolveOld({ data: [{ id: 9, title: 'old job' }], meta: { total: 1, page: 0, size: 20, totalPages: 1 } })
    await flushPromises()
    expect(wrapper.find('[data-testid="job-card"]').text()).toBe('team job')
  })

  it('URLが数字でもnumericIdを唯一の数値IDの根拠にする', async () => {
    route.params.slug = '123'
    team.value = { id: '123', slug: '123', numericId: 42 }
    await render()
    expect(searchJobs).toHaveBeenLastCalledWith(expect.objectContaining({ teamId: 42 }))
  })

  it.each([undefined, 0, -1, 1.5, Number.NaN, Number.POSITIVE_INFINITY, Number.MAX_SAFE_INTEGER + 1])('不正なnumericId（%s）では検索せず、再試行できるエラーを出す', async (numericId) => {
    team.value = { id: 'alpha-team', slug: 'alpha-team', numericId }
    const wrapper = await render()
    expect(searchJobs).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="team-jobs-list-error-state"]').exists()).toBe(true)
    expect(notifyError.mock.calls).toEqual([['jobmatching.error.loadFailed']])
    team.value = { id: 'alpha-team', slug: 'alpha-team', numericId: 42 }
    await wrapper.find('[data-testid="team-jobs-list-error-state"] button').trigger('click')
    await flushPromises()
    expect(searchJobs).toHaveBeenLastCalledWith(expect.objectContaining({ teamId: 42 }))
  })

  it('数値IDを解決できない再試行では、チーム詳細のゲートを取り直す', async () => {
    team.value = { id: 'alpha-team', slug: 'alpha-team' }
    const wrapper = await render()
    await wrapper.find('[data-testid="team-jobs-list-error-state"] button').trigger('click')
    await flushPromises()
    expect(reloadGate).toHaveBeenCalledTimes(1)
    expect(searchJobs).not.toHaveBeenCalled()
  })

  it('チーム切替直後の旧IDを使わず、ゲートの新しいチーム詳細を待つ', async () => {
    const wrapper = await render()
    searchJobs.mockClear()
    route.params.slug = 'beta-team'
    await wrapper.vm.$nextTick()
    // gateのwatchがまだstateをloadingにする前の同期区間にも、旧teamを使わない。
    void onOk?.()
    await flushPromises()
    expect(searchJobs).not.toHaveBeenCalled()
    gateState.value = 'loading'
    void onOk?.()
    await flushPromises()
    expect(searchJobs).not.toHaveBeenCalled()
    team.value = { id: 'beta-team', slug: 'beta-team', numericId: 73 }
    gateState.value = 'ok'
    void onOk?.()
    await flushPromises()
    expect(searchJobs.mock.calls).toEqual([[{ teamId: 73, status: null, page: 0, size: 20 }]])
  })

  it('slugがある応答では別チームのslugをidで上書きしない', async () => {
    team.value = { id: 'alpha-team', slug: 'another-team', numericId: 73 }
    await render()
    expect(searchJobs).not.toHaveBeenCalled()
  })

  it.each(['loading', 'notFound', 'error'] as const)('ゲートが%sの間は旧teamが残っていても検索しない', async (state) => {
    gateState.value = state
    await render()
    expect(searchJobs).not.toHaveBeenCalled()
  })
})
