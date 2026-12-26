/**
 * S8（陣 A4-7 T8b。CMP-261217-2355）: `/admin/member-permissions` は GET の表示版を取得スコープと一緒に保持し、PUT に添える。
 * 409・FEATURE_GATE_003・FEATURE_GATE_001 の後は取り直し、スコープ切替後は古い表示版を使わない。閉鎖 2 件・開放 3 件。
 */
import { defineComponent, h, nextTick, reactive } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import MemberPermissionsPage from '~/pages/admin/member-permissions.vue'
import { apiError, requireMatch, respond, type FakeRequest, type ServerView } from '../../helpers/extendedScopeApi'

const boundary = vi.hoisted(() => ({ api: vi.fn(), success: vi.fn(), error: vi.fn(), warn: vi.fn(), getAnonymousFlags: vi.fn() }))
const scopeStoreStub = reactive({ current: { type: 'team', id: '12', name: 'Team 12' } })

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.getAnonymousFlags, getPublicFlags: vi.fn() }))
mockNuxtImport('useScopeStore', () => () => scopeStoreStub)
mockNuxtImport('useTeamStore', () => () => ({ myTeams: [{ id: 12, role: 'ADMIN' }, { id: 13, role: 'ADMIN' }], fetchMyTeams: vi.fn() }))
mockNuxtImport('useOrganizationStore', () => () => ({ myOrganizations: [], fetchMyOrganizations: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: boundary.success, error: boundary.error, warn: boundary.warn, info: vi.fn() }))
mockNuxtImport('useAdminScopeGuard', async () => {
  const { ref } = await import('vue')
  return () => ({ ready: ref(true) })
})

const server = { view: 'CLOSED' as ServerView, saved: [] as unknown[], rejectOnce: null as null | [number, string] }
const list = () => (server.view === 'CLOSED' ? ['MANAGE_SCHEDULES', 'MANAGE_POSTS'] : ['MANAGE_SCHEDULES', 'MANAGE_FILES', 'MANAGE_POSTS'])
  .map(name => ({ name, enabled: false, inherited: true }))

function install() {
  boundary.api.mockImplementation(async (_url: string, options?: FakeRequest) => {
    if (options?.method === 'PUT') {
      if (server.rejectOnce) {
        const [status, code] = server.rejectOnce
        server.rejectOnce = null
        throw apiError(status, code)
      }
      requireMatch(server.view, options)
      server.saved.push(options.body)
      return { data: { permissions: list() } }
    }
    return respond(server.view, options, { data: { permissions: list() } })
  })
  boundary.getAnonymousFlags.mockImplementation(async () => [
    { flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: server.view === 'OPEN' },
  ])
}

const ButtonStub = defineComponent({
  inheritAttrs: false,
  props: { label: String, disabled: Boolean, loading: Boolean },
  emits: ['click'],
  setup: (props, { emit }) => () => h('button', { disabled: props.disabled || props.loading, 'data-testid': 'save', onClick: () => emit('click') }, props.label),
})
const ToggleStub = defineComponent({ props: { modelValue: Boolean }, setup: () => () => h('input', { type: 'checkbox' }) })

const unmountPages: Array<() => void> = []
afterEach(() => { unmountPages.splice(0).forEach(unmount => unmount()) })

async function mountPage() {
  const wrapper = await mountSuspended(MemberPermissionsPage, {
    global: {
      stubs: {
        Button: ButtonStub,
        ToggleSwitch: ToggleStub,
        PageHeader: { template: '<header><slot name="actions" /></header>' },
        PageLoading: true,
        SectionCard: { template: '<section><slot /></section>' },
        DashboardErrorState: true,
      },
    },
  })
  unmountPages.push(() => wrapper.unmount())
  await flushPromises()
  return wrapper
}
const toggles = (w: Awaited<ReturnType<typeof mountPage>>) => w.findAll('input[type="checkbox"]')
async function save(w: Awaited<ReturnType<typeof mountPage>>) {
  await w.get('[data-testid="save"]').trigger('click')
  await flushPromises()
}
const puts = () => boundary.api.mock.calls.filter(([, o]) => (o as FakeRequest | undefined)?.method === 'PUT')

describe('/admin/member-permissions の表示版（S8）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    server.saved = []
    server.rejectOnce = null
    scopeStoreStub.current = { type: 'team', id: '12', name: 'Team 12' }
    install()
    useFeatureFlagStore().closureState = 'unknown'
  })

  it.each([['CLOSED', 2], ['OPEN', 3]] as const)('%s は %i 件を、取得時の表示版を添えて保存できる', async (view, count) => {
    server.view = view
    const wrapper = await mountPage()
    expect(toggles(wrapper)).toHaveLength(count)
    await save(wrapper)
    expect((puts()[0]![1] as FakeRequest).headers).toEqual({ 'X-Extended-Scope-View': view })
    expect(server.saved).toHaveLength(1)
    expect(boundary.success).toHaveBeenCalledOnce()
  })

  it.each([['CLOSED', 'OPEN', 3], ['OPEN', 'CLOSED', 2]] as const)(
    '取得 %s → 保存時 %s は 409 で保存されず、%i 件に取り直す', async (from, to, count) => {
      server.view = from
      const wrapper = await mountPage()
      server.view = to
      await save(wrapper)
      expect(server.saved).toHaveLength(0)
      expect(toggles(wrapper)).toHaveLength(count)
      expect(boundary.warn).toHaveBeenCalledWith(expect.any(String))
      expect(boundary.error).not.toHaveBeenCalled()
      expect(useFeatureFlagStore().closureState).toBe(to === 'OPEN' ? 'open' : 'closed')
    })

  it.each([[409, 'FEATURE_GATE_002'], [400, 'FEATURE_GATE_003'], [403, 'FEATURE_GATE_001']] as const)(
    '%i %s を受けたら取り直す', async (status, code) => {
      server.view = 'CLOSED'
      const wrapper = await mountPage()
      const before = boundary.api.mock.calls.length
      server.rejectOnce = [status, code]
      await save(wrapper)
      expect(boundary.api.mock.calls.length).toBe(before + 2)
      expect(server.saved).toHaveLength(0)
      expect(boundary.error).not.toHaveBeenCalled()
    })

  it('スコープ切替の後は、古い応答の表示版を使わない', async () => {
    let finishOld!: () => void
    server.view = 'CLOSED'
    boundary.api.mockImplementationOnce((_url: string, options?: FakeRequest) => new Promise((resolve) => {
      finishOld = () => resolve(respond('OPEN', options, { data: { permissions: [{ name: 'MANAGE_FILES', enabled: true, inherited: false }] } }))
    }))
    const wrapper = await mountPage()
    scopeStoreStub.current = { type: 'team', id: '13', name: 'Team 13' }
    await nextTick()
    await flushPromises()
    finishOld()
    await flushPromises()
    expect(toggles(wrapper)).toHaveLength(2)
    await save(wrapper)
    expect((puts()[0]![1] as FakeRequest).headers).toEqual({ 'X-Extended-Scope-View': 'CLOSED' })
  })
})
