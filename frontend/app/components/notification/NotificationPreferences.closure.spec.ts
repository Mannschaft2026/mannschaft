/**
 * S11（陣 A4-7 T8b。CMP-261217-2355）: 通知種別の設定は取得時の表示版を添えて保存し、409／003／001 で種別一覧を取り直す。
 */
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import NotificationPreferences from './NotificationPreferences.vue'
import { apiError, requireMatch, respond, type FakeRequest, type ServerView } from '../../../tests/unit/helpers/extendedScopeApi'

const boundary = vi.hoisted(() => ({ api: vi.fn(), success: vi.fn(), error: vi.fn(), warn: vi.fn(), getAnonymousFlags: vi.fn() }))
mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.getAnonymousFlags, getPublicFlags: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => ({
  success: boundary.success, error: boundary.error, warn: boundary.warn,
  showSuccess: boundary.success, showError: boundary.error, showWarn: boundary.warn, showInfo: vi.fn(),
}))

const server = { view: 'CLOSED' as ServerView, saved: 0, rejectOnce: null as null | [number, string] }
const types = () => (server.view === 'OPEN' ? ['CHAT', 'RESERVATION'] : ['CHAT']).map(notificationType => ({
  notificationType, label: notificationType, isEnabled: true, isLocked: false, channelOverride: false,
  inAppEnabled: true, pushEnabled: true,
}))

function install() {
  boundary.api.mockImplementation(async (url: string, options?: FakeRequest) => {
    if (url === '/api/v1/notification-preferences') return { data: [] }
    if (url === '/api/v1/notification-settings') return { data: { priorityAutoDelivery: true } }
    if (options?.method === 'PUT') {
      if (server.rejectOnce) {
        const [status, code] = server.rejectOnce
        server.rejectOnce = null
        throw apiError(status, code)
      }
      requireMatch(server.view, options)
      server.saved++
      return {}
    }
    return respond(server.view, options, { data: types() })
  })
  boundary.getAnonymousFlags.mockImplementation(async () => [
    { flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: server.view === 'OPEN' },
  ])
}

async function mountPrefs() {
  const wrapper = await mountSuspended(NotificationPreferences, {
    global: {
      mocks: { $t: (key: string) => key },
      stubs: {
        SectionCard: { template: '<section><slot /></section>' },
        LoadingBounce: true, ToggleSwitch: true, Checkbox: true, Tag: true,
        DashboardErrorState: {
          emits: ['retry'],
          template: `<button data-testid="types-retry" @click="$emit('retry')">retry</button>`,
        },
        Button: { props: ['label', 'disabled'], emits: ['click'], template: '<button data-testid="btn" :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' },
      },
    },
  })
  await flushPromises()
  return wrapper
}
async function clickSave(w: Awaited<ReturnType<typeof mountPrefs>>) {
  await w.findAll('[data-testid="btn"]').at(-1)!.trigger('click')
  await flushPromises()
}
const puts = () => boundary.api.mock.calls.filter(([url, o]) => url === '/api/v1/notification-type-preferences' && (o as FakeRequest | undefined)?.method === 'PUT')

describe('NotificationPreferences の表示版（S11）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    server.view = 'CLOSED'
    server.saved = 0
    server.rejectOnce = null
    install()
    useFeatureFlagStore().closureState = 'closed'
  })

  it('取得時の表示版を添えて保存する', async () => {
    const wrapper = await mountPrefs()
    await clickSave(wrapper)
    expect((puts()[0]![1] as FakeRequest).headers).toEqual({ 'X-Extended-Scope-View': 'CLOSED' })
    expect(server.saved).toBe(1)
  })

  it('開閉が変わった 409 は、保存せず種別一覧と公開フラグを取り直す', async () => {
    const wrapper = await mountPrefs()
    server.view = 'OPEN'
    await clickSave(wrapper)
    expect(server.saved).toBe(0)
    expect(boundary.warn).toHaveBeenCalledWith('extended_scope.reloaded')
    expect(boundary.error).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('RESERVATION')
    expect(useFeatureFlagStore().closureState).toBe('open')
  })

  it('409 の後の再取得に失敗したら保存を止め、再試行で取り直せる（検分 P2）', async () => {
    const wrapper = await mountPrefs()
    server.view = 'OPEN'
    const original = boundary.api.getMockImplementation()!
    boundary.api.mockImplementation(async (url: string, options?: FakeRequest) => {
      if (url === '/api/v1/notification-type-preferences' && options?.method !== 'PUT') throw new Error('offline')
      return original(url, options)
    })
    await clickSave(wrapper)
    const saveButton = () => wrapper.findAll('[data-testid="btn"]').at(-1)!
    expect(saveButton().attributes('disabled')).toBeDefined()
    await clickSave(wrapper)
    expect(puts()).toHaveLength(1)

    boundary.api.mockImplementation(original)
    await wrapper.get('[data-testid="types-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="types-retry"]').exists()).toBe(false)
    expect(saveButton().attributes('disabled')).toBeUndefined()
    await clickSave(wrapper)
    expect((puts()[1]![1] as FakeRequest).headers).toEqual({ 'X-Extended-Scope-View': 'OPEN' })
    expect(server.saved).toBe(1)
  })

  it.each([[400, 'FEATURE_GATE_003'], [403, 'FEATURE_GATE_001']] as const)('%i %s でも取り直す', async (status, code) => {
    const wrapper = await mountPrefs()
    const before = boundary.api.mock.calls.length
    server.rejectOnce = [status, code]
    await clickSave(wrapper)
    expect(boundary.warn).toHaveBeenCalledWith('extended_scope.reloaded')
    expect(boundary.api.mock.calls.length).toBe(before + 2)
  })
})
