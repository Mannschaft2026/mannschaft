import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import ActivityRecordList from './ActivityRecordList.vue'

/** CMP-261008-1817: 所属一覧の結果・障害と活動一覧を混同しない。 */
const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  getActivities: vi.fn(),
  handleApiError: vi.fn(),
}))

// useActivityScopeId は実物を利用し、所属一覧の HTTP 境界のみ差し替える。
mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useActivityApi', () => () => ({ getActivities: mocks.getActivities }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError }))
mockNuxtImport('useI18n', async () => {
  const { ref } = await import('vue')
  const locale = ref('ja')
  return () => ({ t: (key: string) => key, locale })
})

const stubs = {
  PageLoading: { template: '<div data-testid="loading" />' },
  DashboardErrorState: {
    props: ['error'],
    emits: ['retry'],
    template:
      '<div data-testid="load-error-state"><button data-testid="retry" @click="$emit(\'retry\')">retry</button></div>',
  },
  DashboardEmptyState: {
    props: ['message'],
    template: '<div data-testid="empty">{{ message }}</div>',
  },
  SectionCard: { template: '<section><slot /></section>' },
  ActivityStatusBadges: true,
  ActivityCreateDialog: true,
  Select: true,
  Button: { props: ['label'], template: '<button><slot />{{ label }}</button>' },
  NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' },
}

async function mountList(scopeType: 'TEAM' | 'ORGANIZATION', isMember = false) {
  const wrapper = await mountSuspended(ActivityRecordList, {
    props: { scopeType, scopeId: 'target-scope', isMember },
    global: { stubs },
  })
  await flushPromises()
  return wrapper
}

const scopes = [
  { scopeType: 'TEAM' as const, endpoint: '/api/v1/me/teams' },
  { scopeType: 'ORGANIZATION' as const, endpoint: '/api/v1/me/organizations' },
]

describe.each(scopes)('$scopeType 活動一覧のスコープ解決', ({ scopeType, endpoint }) => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.api.mockReset()
    mocks.getActivities.mockReset()
    mocks.getActivities.mockResolvedValue({ data: [] })
  })

  it.each([
    ['別の所属のみ', [{ id: 9, slug: 'another-scope' }]],
    ['所属なし', []],
  ])('%s: 権限案内を出し活動 API を呼ばない', async (_label, data) => {
    mocks.api.mockResolvedValueOnce({ data })
    const wrapper = await mountList(scopeType, true)

    expect(mocks.api).toHaveBeenCalledWith(endpoint)
    expect(mocks.getActivities).not.toHaveBeenCalled()
    expect(wrapper.get('[data-testid="activity-scope-unavailable"]').text()).toBe(
      'activity.membersOnly',
    )
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="activity-add-record"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="activity-detail-123"]').exists()).toBe(false)
    expect(mocks.handleApiError).not.toHaveBeenCalled()
  })

  it('所属一覧の通信失敗は再試行でき、復旧後は正しいスコープの一覧を表示する', async () => {
    mocks.api
      .mockRejectedValueOnce(new TypeError('Failed to fetch'))
      .mockResolvedValueOnce({ data: [{ id: 12, slug: 'target-scope' }] })
    mocks.getActivities.mockResolvedValueOnce({
      data: [
        {
          id: 123,
          title: '活動の記録',
          activityDate: '2026-10-01',
          status: 'PUBLISHED',
          visibility: 'PUBLIC',
        },
      ],
    })
    const wrapper = await mountList(scopeType, true)

    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="activity-scope-unavailable"]').exists()).toBe(false)
    expect(mocks.getActivities).not.toHaveBeenCalled()
    await wrapper.get('[data-testid="retry"]').trigger('click')
    await flushPromises()

    expect(mocks.api).toHaveBeenCalledTimes(2)
    expect(mocks.api).toHaveBeenLastCalledWith(endpoint)
    expect(mocks.getActivities).toHaveBeenCalledWith({
      scope_type: scopeType,
      scope_id: 12,
      status: undefined,
    })
    expect(wrapper.text()).toContain('活動の記録')
    expect(wrapper.find('[data-testid="activity-add-record"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(false)
  })

  it('所属するが活動が0件なら従来の空状態を表示する', async () => {
    mocks.api.mockResolvedValueOnce({ data: [{ id: 12, slug: 'target-scope' }] })
    const wrapper = await mountList(scopeType, true)

    expect(mocks.getActivities).toHaveBeenCalledWith({
      scope_type: scopeType,
      scope_id: 12,
      status: undefined,
    })
    expect(wrapper.get('[data-testid="empty"]').text()).toContain('activity.noRecords')
    expect(wrapper.find('[data-testid="activity-add-record"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="activity-scope-unavailable"]').exists()).toBe(false)
  })

  it('所属一覧の応答待ちは案内や障害を表示しない', async () => {
    let resolve!: (value: { data: { id: number; slug: string }[] }) => void
    mocks.api.mockReturnValueOnce(
      new Promise((done) => {
        resolve = done
      }),
    )
    const wrapper = await mountList(scopeType)

    expect(wrapper.find('[data-testid="loading"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="activity-scope-unavailable"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(false)
    expect(mocks.getActivities).not.toHaveBeenCalled()
    resolve({ data: [{ id: 12, slug: 'target-scope' }] })
    await flushPromises()
    expect(mocks.getActivities).toHaveBeenCalledWith({
      scope_type: scopeType,
      scope_id: 12,
      status: undefined,
    })
  })

  it('所属一覧に data がない場合は非所属と断定せず、障害として再試行できる', async () => {
    mocks.api.mockResolvedValueOnce({})
    const wrapper = await mountList(scopeType)

    expect(mocks.getActivities).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="activity-scope-unavailable"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="retry"]').exists()).toBe(true)
  })
})

it('対象切替後に古い一覧が完了しても、現在の利用範囲案内を上書きしない', async () => {
  let resolveOld!: (value: { data: object[] }) => void
  mocks.api
    .mockReset()
    .mockResolvedValueOnce({ data: [{ id: 12, slug: 'target-scope' }] })
    .mockResolvedValueOnce({ data: [] })
  mocks.getActivities.mockReset().mockReturnValueOnce(
    new Promise((resolve) => {
      resolveOld = resolve
    }),
  )
  const wrapper = await mountList('TEAM', true)
  expect(mocks.getActivities).toHaveBeenCalledTimes(1)

  await wrapper.setProps({ scopeType: 'ORGANIZATION', scopeId: 'other-scope' })
  await flushPromises()
  expect(wrapper.get('[data-testid="activity-scope-unavailable"]').text()).toBe(
    'activity.membersOnly',
  )
  expect(mocks.api).toHaveBeenLastCalledWith('/api/v1/me/organizations')

  resolveOld({ data: [{ id: 321, title: '切替前の活動', status: 'DRAFT', visibility: 'PRIVATE' }] })
  await flushPromises()
  expect(wrapper.get('[data-testid="activity-scope-unavailable"]').text()).toBe(
    'activity.membersOnly',
  )
  expect(wrapper.find('[data-testid="activity-detail-321"]').exists()).toBe(false)
  expect(wrapper.find('[data-testid="activity-add-record"]').exists()).toBe(false)
})

it.each([403, 404])('数値IDへの一覧APIの %i は利用範囲案内に置き換えない', async (statusCode) => {
  mocks.api.mockReset()
  const error = Object.assign(new Error('Activity list rejected'), { statusCode })
  mocks.getActivities.mockReset().mockRejectedValueOnce(error)
  const wrapper = await mountSuspended(ActivityRecordList, {
    props: { scopeType: 'TEAM', scopeId: '42', isMember: false },
    global: { stubs },
  })
  await flushPromises()

  expect(mocks.api).not.toHaveBeenCalled()
  expect(mocks.getActivities).toHaveBeenCalledWith({
    scope_type: 'TEAM',
    scope_id: 42,
    status: undefined,
  })
  expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(true)
  expect(mocks.handleApiError).toHaveBeenLastCalledWith(error, '活動記録一覧')
  expect(wrapper.find('[data-testid="activity-scope-unavailable"]').exists()).toBe(false)
})
