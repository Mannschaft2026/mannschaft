import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { computed, ref } from 'vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * CMP-261211-1354 アリシゼーション #2 — 組織メニュー（≡）の「権限グループ」は、組織のタブと同じ基準で出す。
 *
 *   OSPG-01 組織の ADMIN・DEPUTY_ADMIN（BE の scopeAdminOrDeputy）には出す
 *   OSPG-02 MEMBER・SYSTEM_ADMIN 単独（組織の ADMIN・DEPUTY_ADMIN 割当なし）には出さない
 *   OSPG-03 レンズが「メンバー」プレビュー中は出さない
 */
const state = { role: 'ADMIN' as string | null, scopeAdminOrDeputy: true }
const roleName = ref<string | null>('ADMIN')
vi.mock('~/composables/useRoleAccess', () => ({
  useRoleAccess: () => ({
    roleName,
    isScopeAdmin: computed(() => roleName.value === 'ADMIN'),
    // クイック確認の資格（CMP-261020-1531。実体は BE の canManageConfirmable、旧 BE は isScopeAdmin か SEND_NOTIFICATION 付きの DEPUTY_ADMIN）
    canManageConfirmable: computed(() => roleName.value === 'ADMIN'),
    canManageScope: computed(() => state.scopeAdminOrDeputy),
    can: vi.fn(() => false),
    isAdmin: computed(() => roleName.value === 'ADMIN' || roleName.value === 'SYSTEM_ADMIN'),
    isAdminOrDeputy: computed(() => ['ADMIN', 'DEPUTY_ADMIN', 'SYSTEM_ADMIN'].includes(roleName.value ?? '')),
    isMember: computed(() => roleName.value !== null),
    loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
  }),
}))
vi.mock('~/composables/useOrganizationModuleApi', () => ({
  useOrganizationModuleApi: () => ({ getOrganizationModules: () => Promise.resolve([]) }),
}))
vi.mock('~/composables/useModuleApi', () => ({
  useModuleApi: () => ({ getTeamModules: () => Promise.resolve({ data: [] }) }),
}))

const OrganizationSidebar = (await import('~/components/OrganizationSidebar.vue')).default
const LINK = 'href="/organizations/my-org/permission-groups"'

async function mountSidebar(memberLensActive = false) {
  const wrapper = await mountSuspended(OrganizationSidebar, { props: { orgId: 'my-org', memberLensActive } })
  await new Promise(resolve => setTimeout(resolve, 0))
  await wrapper.vm.$nextTick()
  return wrapper
}

describe('OrganizationSidebar — 権限グループ（CMP-261211-1354）', () => {
  beforeEach(() => {
    useFeatureFlagStore().closureState = 'open'
  })

  it.each([
    ['ADMIN', true],
    ['DEPUTY_ADMIN', true],
  ] as const)('OSPG-01 %s: メニューに権限グループを出す', async (role, scopeAdminOrDeputy) => {
    roleName.value = role
    state.scopeAdminOrDeputy = scopeAdminOrDeputy
    expect((await mountSidebar()).html()).toContain(LINK)
  })

  it.each([
    ['MEMBER', false],
    ['SYSTEM_ADMIN', false],
  ] as const)('OSPG-02 %s: メニューに権限グループを出さない', async (role, scopeAdminOrDeputy) => {
    roleName.value = role
    state.scopeAdminOrDeputy = scopeAdminOrDeputy
    expect((await mountSidebar()).html()).not.toContain(LINK)
  })

  it('OSPG-03: メンバーのプレビュー中は出さない', async () => {
    roleName.value = 'ADMIN'
    state.scopeAdminOrDeputy = true
    expect((await mountSidebar(true)).html()).not.toContain(LINK)
  })
})
