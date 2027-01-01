import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { computed, ref } from 'vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * CMP-261226-0545 — 組織メニュー（≡）の「居住者」は、組織の管理者・副管理者にだけ出す。
 * 住民台帳の機能（resident_register）が無効な組織では、従来どおり誰にも出さない。
 */
const state = { scopeAdminOrDeputy: true, moduleEnabled: true }
const roleName = ref<string | null>('ADMIN')
vi.mock('~/composables/useRoleAccess', () => ({
  useRoleAccess: () => ({
    roleName,
    isScopeAdmin: computed(() => roleName.value === 'ADMIN'),
    canManageScope: computed(() => state.scopeAdminOrDeputy),
    // クイック確認の資格（CMP-261020-1531。実体は BE の canManageConfirmable、旧 BE は isScopeAdmin か SEND_NOTIFICATION 付きの DEPUTY_ADMIN）
    canManageConfirmable: computed(() => roleName.value === 'ADMIN'),
    can: vi.fn(() => false),
    isAdmin: computed(() => roleName.value === 'ADMIN'),
    isAdminOrDeputy: computed(() => ['ADMIN', 'DEPUTY_ADMIN'].includes(roleName.value ?? '')),
    isMember: computed(() => roleName.value !== null),
    loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
  }),
}))
vi.mock('~/composables/useOrganizationModuleApi', () => ({
  useOrganizationModuleApi: () => ({
    getOrganizationModules: () => Promise.resolve([{ moduleSlug: 'resident_register', isEnabled: state.moduleEnabled }]),
  }),
}))
vi.mock('~/composables/useModuleApi', () => ({
  useModuleApi: () => ({ getTeamModules: () => Promise.resolve({ data: [] }) }),
}))
// 会員向けの表示設定は「すべて表示」にする（未取得だと会員向けの項目が一律に隠れ、出し分けを確かめられない）
vi.mock('~/composables/useApi', () => ({
  useApi: () => (url: string) => Promise.resolve({ data: url.endsWith('/feature-display-policies') ? { features: [] } : [] }),
}))

const OrganizationSidebar = (await import('~/components/OrganizationSidebar.vue')).default
const LINK = 'href="/organizations/my-org/residents"'

async function sidebarHtml(memberLensActive = false) {
  const wrapper = await mountSuspended(OrganizationSidebar, { props: { orgId: 'my-org', memberLensActive } })
  await flushPromises()
  return wrapper.html()
}

describe('OrganizationSidebar — 居住者（CMP-261226-0545）', () => {
  beforeEach(() => {
    useFeatureFlagStore().closureState = 'open'
    state.moduleEnabled = true
  })

  it.each([
    ['ADMIN', true],
    ['DEPUTY_ADMIN', true],
    ['MEMBER', false],
    ['SUPPORTER', false],
    ['SYSTEM_ADMIN', false],
    [null, false],
  ] as const)('%s: 居住者を出すか → %s', async (role, visible) => {
    roleName.value = role
    state.scopeAdminOrDeputy = visible
    expect((await sidebarHtml()).includes(LINK)).toBe(visible)
  })

  it('メンバーのプレビュー中と、住民台帳の機能が無効な組織では、管理者にも出さない', async () => {
    roleName.value = 'ADMIN'
    state.scopeAdminOrDeputy = true
    expect(await sidebarHtml(true)).not.toContain(LINK)
    state.moduleEnabled = false
    expect(await sidebarHtml()).not.toContain(LINK)
  })
})
