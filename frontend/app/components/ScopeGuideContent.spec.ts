import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import ScopeGuideContent from './ScopeGuideContent.vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'

const catalogMock = vi.fn()
const storageMock = vi.fn()

mockNuxtImport('useAdminDashboardApi', () => () => ({ getModuleCatalogWithView: catalogMock }))
mockNuxtImport('useStorageUsageApi', () => () => ({ getMyStorageUsage: storageMock }))

/** 開放中の BE の応答（版付き）。このファイルは開放時の機能カタログの表示を扱う。閉鎖側は closure.spec。 */
const openCatalog = (data: object) => ({ data, view: 'OPEN' as const })

async function mountGuide(scopeType: 'team' | 'organization') {
  useFeatureFlagStore().closureState = 'open'
  const wrapper = await mountSuspended(ScopeGuideContent, {
    props: { scopeType, slug: scopeType === 'team' ? 'team-a' : 'org-a' },
    global: {
      stubs: {
        PageHeader: { template: '<header><slot /></header>' },
        PageLoading: { template: '<div data-testid="loading" />' },
        SectionCard: { template: '<section><slot /></section>' },
        Tag: { template: '<span />' },
        NuxtLink: { template: '<a><slot /></a>' },
        Message: { template: '<p><slot /></p>' },
      },
    },
  })
  await flushPromises()
  return wrapper
}

describe('ScopeGuideContent', () => {
  beforeEach(() => {
    catalogMock.mockReset()
    storageMock.mockReset()
    storageMock.mockResolvedValue([])
  })

  it('チーム固有の機能カタログとQ&Aを表示する', async () => {
    catalogMock.mockResolvedValue(openCatalog({
      planLimit: 10,
      enabledCount: 1,
      modules: [{ moduleId: 1, name: '試合分析', description: '試合を分析', isEnabled: true }],
    }))
    const wrapper = await mountGuide('team')

    expect(catalogMock).toHaveBeenCalledWith('team', 'team-a')
    expect(wrapper.text()).toContain('試合分析')
    expect(wrapper.text()).toContain('How is a team different from an organization?')
    expect(wrapper.text()).not.toContain('Is storage shared with teams?')
  })

  it('組織固有のカタログが403なら機能情報を表示しない', async () => {
    catalogMock.mockRejectedValue(new Error('403'))
    const wrapper = await mountGuide('organization')

    expect(catalogMock).toHaveBeenCalledWith('organization', 'org-a')
    expect(wrapper.find('[data-testid="scope-guide-load-error"]').exists()).toBe(true)
    expect(storageMock).not.toHaveBeenCalled()
  })

  it('組織ではチームと異なる機能カタログとQ&Aを表示する', async () => {
    catalogMock.mockResolvedValue(openCatalog({
      planLimit: 10,
      enabledCount: 1,
      modules: [{ moduleId: 2, name: '組織向け機能', description: '組織で使う', isEnabled: true }],
    }))
    const wrapper = await mountGuide('organization')

    expect(catalogMock).toHaveBeenCalledWith('organization', 'org-a')
    expect(wrapper.text()).toContain('組織向け機能')
    expect(wrapper.text()).toContain('Is storage shared with teams?')
    expect(wrapper.text()).not.toContain('How is a team different from an organization?')
  })
})

describe('機能カタログの言語表示', () => {
  const modules = [
    { moduleId: 31, slug: 'reservation', name: '予約管理', description: '施設・サービス予約', isEnabled: false },
    { moduleId: 999, slug: 'unknown_future_module', name: '未知機能', description: '未知の説明', isEnabled: false },
  ]
  const translations = [
    ['ja', '予約管理', '施設・サービス予約'],
    ['en', 'Reservations', 'Book facilities and services'],
    ['de', 'Reservierungen', 'Einrichtungen und Dienstleistungen buchen'],
    ['es', 'Reservas', 'Reserva de instalaciones y servicios'],
    ['ko', '예약 관리', '시설 및 서비스 예약'],
    ['zh', '预订管理', '设施与服务预订'],
  ] as const

  beforeEach(() => {
    catalogMock.mockReset()
    catalogMock.mockResolvedValue(openCatalog({ planLimit: 10, enabledCount: 0, modules }))
    storageMock.mockReset()
    storageMock.mockResolvedValue([])
  })

  it('チーム画面で同じカタログを言語切替に追従させ、未知の機能は元の名前と説明を保つ', async () => {
    const i18n = useNuxtApp().$i18n
    const originalLocale = i18n.locale.value
    let wrapper: Awaited<ReturnType<typeof mountGuide>> | undefined
    try {
      await i18n.setLocale('ja')
      wrapper = await mountGuide('team')
      for (const [locale, name, description] of translations) {
        await i18n.setLocale(locale)
        await flushPromises()
        expect(wrapper.text()).toContain(name)
        expect(wrapper.text()).toContain(description)
        expect(wrapper.text()).toContain('未知機能')
        expect(wrapper.text()).toContain('未知の説明')
      }
      expect(catalogMock).toHaveBeenCalledTimes(1)
    } finally {
      wrapper?.unmount()
      await i18n.setLocale(originalLocale)
    }
  }, 30000)

  it('組織のガイドでも同じカタログの名前と説明を英語で表示する', async () => {
    const i18n = useNuxtApp().$i18n
    const originalLocale = i18n.locale.value
    let wrapper: Awaited<ReturnType<typeof mountGuide>> | undefined
    try {
      await i18n.setLocale('en')
      wrapper = await mountGuide('organization')
      expect(wrapper.text()).toContain('Reservations')
      expect(wrapper.text()).toContain('Book facilities and services')
      expect(wrapper.text()).toContain('未知機能')
      expect(wrapper.text()).toContain('未知の説明')
      expect(catalogMock).toHaveBeenCalledWith('organization', 'org-a')
    } finally {
      wrapper?.unmount()
      await i18n.setLocale(originalLocale)
    }
  })
})
