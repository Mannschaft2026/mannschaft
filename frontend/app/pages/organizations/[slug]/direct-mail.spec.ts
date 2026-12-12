import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, ref } from 'vue'
import DirectMailPage from './direct-mail.vue'

/**
 * 戦役 CMP-261201-2347 陣 A3-2（マスター裁可 3・検分【低】）: 通知クレジットを消費する送信画面には、
 * 無料枠の残量と上限・停止の予告（NotificationCreditQuotaPanel）を出す。残高 API は組織 ADMIN 専用なので ADMIN のときだけ。
 */
const mocks = vi.hoisted(() => ({
  getOrganization: vi.fn(),
  getMails: vi.fn(),
  loadPermissions: vi.fn(),
  isAdmin: { value: false },
}))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'acme' } }))
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization: mocks.getOrganization }))
mockNuxtImport('useDirectMailApi', () => () => ({ getMails: mocks.getMails }))
mockNuxtImport('useRoleAccess', () => () => ({
  loadPermissions: mocks.loadPermissions,
  isAdmin: ref(mocks.isAdmin.value),
}))

const stubs = {
  PageHeader: true,
  PageLoading: true,
  DashboardEmptyState: true,
  NotificationCreditQuotaPanel: defineComponent({
    props: { organizationId: { type: String, default: '' } },
    setup: props => () => h('div', { 'data-stub': 'NotificationCreditQuotaPanel', 'data-org-id': props.organizationId }),
  }),
}

function mountPage() {
  return mountSuspended(DirectMailPage, { global: { stubs } })
}

describe('organizations/[slug]/direct-mail', () => {
  beforeEach(() => {
    mocks.getOrganization.mockReset()
    mocks.getOrganization.mockResolvedValue({ data: { numericId: 42 } })
    mocks.getMails.mockReset()
    mocks.getMails.mockResolvedValue({ data: [] })
    mocks.loadPermissions.mockReset()
    mocks.loadPermissions.mockResolvedValue({ ok: true })
    mocks.isAdmin.value = false
  })

  it('組織 ADMIN には送信画面に通知クレジットの残量・停止予告を出す（数値 ID を渡す）', async () => {
    mocks.isAdmin.value = true
    const wrapper = await mountPage()
    await flushPromises()
    const panel = wrapper.find('[data-stub="NotificationCreditQuotaPanel"]')
    expect(panel.exists()).toBe(true)
    expect(panel.attributes('data-org-id')).toBe('42')
  })

  it('ADMIN でなければ残量パネルを出さない（残高 API は ADMIN 専用）', async () => {
    const wrapper = await mountPage()
    await flushPromises()
    expect(wrapper.find('[data-stub="NotificationCreditQuotaPanel"]').exists()).toBe(false)
  })

  it('権限の取得に失敗したら残量パネルを出さない', async () => {
    mocks.isAdmin.value = true
    mocks.loadPermissions.mockResolvedValue({ ok: false })
    const wrapper = await mountPage()
    await flushPromises()
    expect(wrapper.find('[data-stub="NotificationCreditQuotaPanel"]').exists()).toBe(false)
  })
})
