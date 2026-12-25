/**
 * S10（陣 A4-7 T8b。CMP-261217-2355）: 閉鎖中は有料の 3 文言（札・上限・有料必須）を閉鎖用に替え、切替の 403 は専用の文言にする。
 */
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import ModuleSettingsPanel from './ModuleSettingsPanel.vue'
import { apiError, respond, type FakeRequest, type ServerView } from '../../tests/unit/helpers/extendedScopeApi'

const boundary = vi.hoisted(() => ({ api: vi.fn(), success: vi.fn(), error: vi.fn(), warn: vi.fn(), getAnonymousFlags: vi.fn() }))
mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.getAnonymousFlags, getPublicFlags: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => ({ success: boundary.success, error: boundary.error, warn: boundary.warn, info: vi.fn() }))
mockNuxtImport('useModuleCatalogI18n', () => () => ({
  moduleName: (m: { name?: string }) => m.name ?? '',
  moduleDescription: () => '',
}))

const server = { view: 'CLOSED' as ServerView, toggleError: null as string | null, enabledCount: 0 }

function install() {
  boundary.api.mockImplementation(async (_url: string, options?: FakeRequest) => {
    if (options?.method === 'PATCH') {
      if (server.toggleError) {
        const code = server.toggleError
        server.toggleError = null
        throw apiError(403, code)
      }
      return {}
    }
    return respond(server.view, options, {
      data: {
        planLimit: 10,
        enabledCount: server.enabledCount,
        hasPaidPlan: false,
        modules: [
          { moduleId: 1, name: 'paid', isEnabled: false, requiresPaidPlan: true, levelAvailable: true },
          { moduleId: 2, name: 'free', isEnabled: false, requiresPaidPlan: false, levelAvailable: true },
        ],
      },
    })
  })
  boundary.getAnonymousFlags.mockImplementation(async () => [
    { flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: server.view === 'OPEN' },
  ])
}

async function mountPanel() {
  const wrapper = await mountSuspended(ModuleSettingsPanel, {
    props: { scopeType: 'team', scopeId: 'team-a' },
    global: {
      stubs: {
        FeatureDisplaySettingsPanel: true,
        ModuleSettingsGuideModal: true,
        LoadingBounce: true,
        DashboardErrorState: {
          emits: ['retry'],
          template: `<button data-testid="catalog-retry" @click="$emit('retry')">retry</button>`,
        },
      },
    },
  })
  await flushPromises()
  return wrapper
}

describe('ModuleSettingsPanel の閉鎖中の文言（S10）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    // 保留させた応答（mockImplementationOnce）を次のテストへ持ち越さない
    boundary.api.mockReset()
    boundary.getAnonymousFlags.mockReset()
    server.view = 'CLOSED'
    server.toggleError = null
    server.enabledCount = 0
    install()
    useFeatureFlagStore().closureState = 'closed'
  })

  it('閉鎖中は有料の札を閉鎖用の文言にする', async () => {
    const wrapper = await mountPanel()
    expect(wrapper.text()).toContain('module_settings.badge.paid_plan_closed')
    expect(wrapper.text()).not.toMatch(/module_settings\.badge\.paid_plan(?!_closed)/)
  })

  it('開放中は従来の有料の札', async () => {
    server.view = 'OPEN'
    useFeatureFlagStore().closureState = 'open'
    const wrapper = await mountPanel()
    expect(wrapper.text()).toContain('module_settings.badge.paid_plan')
    expect(wrapper.text()).not.toContain('paid_plan_closed')
  })

  it.each([
    ['CLOSED', 'TMPL_004', 'module_settings.error.paid_required_closed'],
    ['CLOSED', 'TMPL_003', 'module_settings.error.limit_reached_closed'],
    ['OPEN', 'TMPL_004', 'module_settings.error.paid_required'],
    ['OPEN', 'TMPL_003', 'module_settings.error.limit_reached'],
  ] as const)('%s の切替エラー %s は %s', async (view, code, key) => {
    server.view = view
    useFeatureFlagStore().closureState = view === 'OPEN' ? 'open' : 'closed'
    const wrapper = await mountPanel()
    server.toggleError = code
    wrapper.findAllComponents({ name: 'ToggleSwitch' })[1]!.vm.$emit('update:modelValue', true)
    await flushPromises()
    expect(boundary.error).toHaveBeenCalledWith(key)
  })

  it('切替の 403 FEATURE_GATE_001 は閉鎖の文言にし、カタログを取り直す', async () => {
    server.view = 'OPEN'
    useFeatureFlagStore().closureState = 'open'
    const wrapper = await mountPanel()
    const before = boundary.api.mock.calls.length
    server.view = 'CLOSED'
    server.toggleError = 'FEATURE_GATE_001'
    wrapper.findAllComponents({ name: 'ToggleSwitch' })[1]!.vm.$emit('update:modelValue', true)
    await flushPromises()
    expect(boundary.error).toHaveBeenCalledWith('module_settings.error.feature_closed')
    expect(useFeatureFlagStore().closureState).toBe('closed')
    expect(boundary.api.mock.calls.length).toBeGreaterThan(before + 1)
    expect(wrapper.text()).toContain('module_settings.badge.paid_plan_closed')
  })

  const gets = () => boundary.api.mock.calls.filter(([, o]) => (o as FakeRequest | undefined)?.method !== 'PATCH')
  const catalog = (name: string) => ({
    data: { planLimit: 10, enabledCount: 0, hasPaidPlan: false, modules: [{ moduleId: 9, name, isEnabled: false, requiresPaidPlan: true, levelAvailable: true }] },
  })

  it('開閉の変化後の再取得に失敗したら古い一覧を捨て、再試行できる（検分 P2）', async () => {
    server.view = 'OPEN'
    useFeatureFlagStore().closureState = 'open'
    const wrapper = await mountPanel()
    expect(wrapper.text()).toContain('paid')
    server.view = 'CLOSED'
    boundary.api.mockRejectedValueOnce(new Error('offline'))
    useFeatureFlagStore().closureState = 'closed'
    await flushPromises()
    expect(wrapper.findAllComponents({ name: 'ToggleSwitch' })).toHaveLength(0)
    expect(wrapper.text()).not.toContain('module_settings.badge.paid_plan')
    expect(wrapper.text()).not.toContain('module_settings.empty')

    await wrapper.get('[data-testid="catalog-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.findAllComponents({ name: 'ToggleSwitch' })).toHaveLength(2)
    expect(wrapper.text()).toContain('module_settings.badge.paid_plan_closed')
  })

  it.each(['open', 'unknown'] as const)(
    '初回の取得中（開始時 %s）に閉鎖へ変わったら、古い OPEN の応答を使わない（検分 P2）', async (started) => {
      let finishOld!: () => void
      boundary.api.mockImplementationOnce((_url: string, options?: FakeRequest) => new Promise((resolve) => {
        finishOld = () => resolve(respond('OPEN', options, catalog('open-only')))
      }))
      useFeatureFlagStore().closureState = started
      const wrapper = await mountPanel()
      useFeatureFlagStore().closureState = 'closed'
      await flushPromises()
      finishOld()
      await flushPromises()
      expect(wrapper.text()).not.toContain('open-only')
      expect(wrapper.text()).toContain('module_settings.badge.paid_plan_closed')
      expect(gets()).toHaveLength(2)
    })

  /** 次の GET を保留し、あとから OPEN の応答を返す。 */
  function holdOpenResponse() {
    let finish!: () => void
    boundary.api.mockImplementationOnce((_url: string, options?: FakeRequest) => new Promise((resolve) => {
      finish = () => resolve(respond('OPEN', options, catalog('open-only')))
    }))
    return () => finish()
  }

  it.each(['取り直し成功', '取り直し失敗'])(
    '開始時 unknown の取得中に閉鎖が確定したら、遅れた OPEN は途中でも表示しない（公開フラグの%s。再検分 P2）', async (result) => {
      const finishOld = holdOpenResponse()
      useFeatureFlagStore().closureState = 'unknown'
      const wrapper = await mountPanel()
      // 閉鎖確定後の取り直しは保留する（途中の表示を見るため）
      boundary.api.mockImplementationOnce(() => new Promise(() => {}))
      if (result === '取り直し失敗') boundary.getAnonymousFlags.mockRejectedValue(new Error('offline'))
      useFeatureFlagStore().closureState = 'closed'
      await flushPromises()
      finishOld()
      await flushPromises()
      expect(wrapper.text()).not.toContain('open-only')
      expect(wrapper.findAllComponents({ name: 'ToggleSwitch' })).toHaveLength(0)
    })

  it.each(['取り直し成功', '取り直し失敗'])(
    '公開フラグと食い違う OPEN の応答は表示せず、次の取得に失敗しても残さない（公開フラグの%s。再検分 P2）', async (result) => {
      const finishOld = holdOpenResponse()
      useFeatureFlagStore().closureState = 'closed'
      const wrapper = await mountPanel()
      if (result === '取り直し失敗') boundary.getAnonymousFlags.mockRejectedValue(new Error('offline'))
      boundary.api.mockRejectedValue(new Error('offline'))
      finishOld()
      await flushPromises()
      expect(wrapper.text()).not.toContain('open-only')
      expect(wrapper.findAllComponents({ name: 'ToggleSwitch' })).toHaveLength(0)
      expect(wrapper.find('[data-testid="catalog-retry"]').exists()).toBe(true)
    })

  it('FEATURE_GATE_001 の後の再取得は 1 回だけ（検分 P3）', async () => {
    server.view = 'OPEN'
    useFeatureFlagStore().closureState = 'open'
    const wrapper = await mountPanel()
    server.view = 'CLOSED'
    server.toggleError = 'FEATURE_GATE_001'
    wrapper.findAllComponents({ name: 'ToggleSwitch' })[1]!.vm.$emit('update:modelValue', true)
    await flushPromises()
    expect(gets()).toHaveLength(2)
  })

  it('応答の表示版と公開フラグが食い違ったら強制で取り直し、応答の表示版に従う', async () => {
    server.view = 'CLOSED'
    useFeatureFlagStore().closureState = 'open'
    const wrapper = await mountPanel()
    expect(boundary.getAnonymousFlags).toHaveBeenCalled()
    expect(useFeatureFlagStore().closureState).toBe('closed')
    expect(wrapper.text()).toContain('module_settings.badge.paid_plan_closed')
  })
})
