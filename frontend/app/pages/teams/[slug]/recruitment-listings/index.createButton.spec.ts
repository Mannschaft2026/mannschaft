// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import IndexPage from './index.vue'

/**
 * 募集一覧の作成ボタン（CMP-261005-2105 ⑧）。AC-11
 * MANAGE_RECRUITMENTS を持たない者には作成ボタンを出さない。
 */
const mocks = vi.hoisted(() => ({ canCreate: { value: false } as { value: boolean } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useRoute', () => () => ({ path: '/x', params: { slug: 'x' }, query: {} }))
mockNuxtImport('useRouter', () => () => ({ push: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success: vi.fn() }))
mockNuxtImport('useOrganizationNumericId', () => () => ({ resolveOrganizationNumericId: vi.fn().mockResolvedValue(1) }))
mockNuxtImport('useRecruitmentApi', () => () => ({
  listTeamListings: vi.fn().mockResolvedValue({ data: [] }),
  listOrganizationListings: vi.fn().mockResolvedValue({ data: [] }),
}))
mockNuxtImport('useTeamAccessGate', () => () => ({
  state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => unknown) => { void fn() },
}))
mockNuxtImport('useRecruitmentCreateAccess', () => () => ({
  state: ref('allowed'),
  canCreate: mocks.canCreate,
  reload: vi.fn(),
  access: { canManageScope: ref(false), loadPermissions: vi.fn() },
}))

const stubButton = defineComponent({ setup: (_, { attrs }) => () => h('button', { 'data-testid': 'create-button' }, String(attrs.label)) })
function mountPage() {
  return mount(IndexPage, {
    global: { stubs: { NuxtLink: true, PageHeader: true, ScopeNotFound: true, LoadingBounce: true, DashboardEmptyState: true, Button: stubButton } },
  })
}

beforeEach(() => { vi.clearAllMocks() })

describe('AC-11 team 募集一覧の作成ボタン', () => {
  it('MANAGE_RECRUITMENTS 保有なら作成ボタンを出す', async () => {
    mocks.canCreate = ref(true)
    const w = mountPage()
    await flushPromises()
    expect(w.find('[data-testid="create-button"]').exists()).toBe(true)
  })

  it('MANAGE_RECRUITMENTS が無ければ作成ボタンを出さない', async () => {
    mocks.canCreate = ref(false)
    const w = mountPage()
    await flushPromises()
    expect(w.find('[data-testid="create-button"]').exists()).toBe(false)
  })
})
