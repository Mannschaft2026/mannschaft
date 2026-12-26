import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import ModuleSettingsPanel from './ModuleSettingsPanel.vue'

const mocks = vi.hoisted(() => ({ catalog: vi.fn(), toggle: vi.fn(), success: vi.fn(), error: vi.fn() }))
// パネルは版付きの関数でカタログを取る（CMP-261217-2355）。表示版なしとして包む
mockNuxtImport('useAdminDashboardApi', () => () => ({
  getModuleCatalogWithView: async (...args: unknown[]) => ({ data: await mocks.catalog(...args), view: null }),
  toggleModule: mocks.toggle,
}))
mockNuxtImport('useNotification', () => () => ({ success: mocks.success, error: mocks.error }))

async function mountPanel(scopeType: 'team' | 'organization') {
  const wrapper = await mountSuspended(ModuleSettingsPanel, {
    props: { scopeType, scopeId: 'scope-a' },
    global: { stubs: {
      Button: true,
      FeatureDisplaySettingsPanel: true,
      ModuleSettingsGuideModal: true,
      ToggleSwitch: { props: ['modelValue', 'disabled'], emits: ['update:modelValue'], template: '<button class="test-switch" :disabled="disabled" @click="$emit(\'update:modelValue\', !modelValue)">toggle</button>' },
    } },
  })
  await flushPromises()
  return wrapper
}

describe('機能設定のカタログ', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.catalog.mockResolvedValue({ planLimit: 10, enabledCount: 0, hasPaidPlan: false, modules: [
      { moduleId: 31, slug: 'reservation', name: '予約管理', description: '施設・サービス予約', isEnabled: false, levelAvailable: true },
      { moduleId: 999, slug: 'unknown_future_module', name: '未知機能', description: '未知の説明', isEnabled: false, levelAvailable: true },
    ] })
    mocks.toggle.mockResolvedValue(undefined)
  })

  it.each(['team', 'organization'] as const)('%s の同一カタログを日英で表示し未知の機能を保つ', async (scopeType) => {
    const i18n = useNuxtApp().$i18n
    const originalLocale = i18n.locale.value
    let wrapper: Awaited<ReturnType<typeof mountPanel>> | undefined
    try {
      await i18n.setLocale('ja')
      wrapper = await mountPanel(scopeType)
      expect(wrapper.text()).toContain('予約管理')
      expect(wrapper.text()).toContain('施設・サービス予約')
      await i18n.setLocale('en')
      await flushPromises()
      expect(wrapper.text()).toContain('Reservations')
      expect(wrapper.text()).toContain('Book facilities and services')
      expect(wrapper.text()).toContain('未知機能')
      expect(wrapper.text()).toContain('未知の説明')
      expect(mocks.catalog).toHaveBeenCalledWith(scopeType, 'scope-a')
    } finally {
      wrapper?.unmount()
      await i18n.setLocale(originalLocale)
    }
  }, 30000)

  it.each(['team', 'organization'] as const)('%s の切替は従来のIDで送信し通知する', async (scopeType) => {
    const i18n = useNuxtApp().$i18n
    const originalLocale = i18n.locale.value
    let wrapper: Awaited<ReturnType<typeof mountPanel>> | undefined
    try {
      await i18n.setLocale('en')
      wrapper = await mountPanel(scopeType)
      await wrapper.findAll('.test-switch')[0]!.trigger('click')
      await flushPromises()
      expect(mocks.toggle).toHaveBeenCalledWith(scopeType, 'scope-a', '31', true)
      expect(mocks.success).toHaveBeenCalledWith('Reservations has been enabled')
    } finally {
      wrapper?.unmount()
      await i18n.setLocale(originalLocale)
    }
  })

  it('翻訳のない項目と slug が欠けた項目は API の原文を保つ', async () => {
    const i18n = useNuxtApp().$i18n
    const originalLocale = i18n.locale.value
    let wrapper: Awaited<ReturnType<typeof mountPanel>> | undefined
    try {
      await i18n.setLocale('en')
      mocks.catalog.mockResolvedValue({ planLimit: 10, enabledCount: 0, modules: [
        { moduleId: 1, name: 'スラッグなし', description: '原文説明', isEnabled: false },
        { moduleId: 2, slug: 'future_module', name: '新機能', isEnabled: false },
      ] })
      wrapper = await mountPanel('team')
      expect(wrapper.text()).toContain('スラッグなし')
      expect(wrapper.text()).toContain('原文説明')
      expect(wrapper.text()).toContain('新機能')
      expect(wrapper.text()).not.toContain('module_catalog.')
    } finally {
      wrapper?.unmount()
      await i18n.setLocale(originalLocale)
    }
  })

  it('日本語では辞書のある機能も API の原文を表示する', async () => {
    const i18n = useNuxtApp().$i18n
    const originalLocale = i18n.locale.value
    let wrapper: Awaited<ReturnType<typeof mountPanel>> | undefined
    try {
      await i18n.setLocale('ja')
      mocks.catalog.mockResolvedValue({ planLimit: 10, enabledCount: 0, modules: [
        { moduleId: 31, slug: 'reservation', name: 'API 独自名称', description: 'API 独自説明', isEnabled: false },
      ] })
      wrapper = await mountPanel('team')
      expect(wrapper.text()).toContain('API 独自名称')
      expect(wrapper.text()).toContain('API 独自説明')
      expect(wrapper.text()).not.toContain('予約管理')
    } finally {
      wrapper?.unmount()
      await i18n.setLocale(originalLocale)
    }
  })

  it('片方だけ翻訳された項目は、翻訳のない説明を API から表示する', async () => {
    const i18n = useNuxtApp().$i18n
    const originalLocale = i18n.locale.value
    let originalMessages: ReturnType<typeof i18n.getLocaleMessage> | undefined
    let wrapper: Awaited<ReturnType<typeof mountPanel>> | undefined
    try {
      await i18n.setLocale('en')
      originalMessages = JSON.parse(JSON.stringify(i18n.getLocaleMessage('en')))
      i18n.mergeLocaleMessage('en', { module_catalog: { incomplete_test: { name: 'Translated name' } } })
      mocks.catalog.mockResolvedValue({ planLimit: 10, enabledCount: 0, modules: [
        { moduleId: 1, slug: 'incomplete_test', name: '原文名', description: '原文説明', isEnabled: false },
      ] })
      wrapper = await mountPanel('team')
      expect(wrapper.text()).toContain('Translated name')
      expect(wrapper.text()).toContain('原文説明')
    } finally {
      wrapper?.unmount()
      if (originalMessages) i18n.setLocaleMessage('en', originalMessages)
      await i18n.setLocale(originalLocale)
    }
  })
})
