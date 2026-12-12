import { beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, reactive, ref, unref } from 'vue'
import type { Ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { TeamResponse } from '~/types/team'
import type { OrgDetail } from '~/composables/useOrgDetail'
import type { TeamModuleItem } from '~/composables/useModuleApi'
import type { OrgModuleItem } from '~/composables/useOrganizationModuleApi'
import TeamPageHeader from '~/components/team/TeamPageHeader.vue'
import OrgPageHeader from '~/components/organization/OrgPageHeader.vue'

// AC03/17/18: 市や募集一覧を経由せず自scopeの免除入口へ到達する。
const state = vi.hoisted(() => ({
  role: 'ADMIN', permissions: [] as string[], recruitment: true, allowedType: 'team', allowedId: 'team-a', publicLoaded: true,
  getTeamModules: vi.fn(), getOrganizationModules: vi.fn(), roleResolved: true, roleLoadFailed: false,
}))
const reactiveState = reactive(state)
mockNuxtImport('useRoleAccess', () => (type: string, id: string | Ref<string>) => {
  const same = computed(() => type === reactiveState.allowedType && unref(id) === reactiveState.allowedId)
  return {
    roleName: computed(() => same.value ? reactiveState.role : null), roleResolved: computed(() => reactiveState.roleResolved), roleLoadFailed: computed(() => reactiveState.roleLoadFailed), loading: ref(false),
    isAdmin: computed(() => same.value && ['ADMIN', 'SYSTEM_ADMIN'].includes(reactiveState.role)),
    isScopeAdmin: computed(() => same.value && reactiveState.role === 'ADMIN'),
    isAdminOrDeputy: computed(() => same.value && ['ADMIN', 'DEPUTY_ADMIN', 'SYSTEM_ADMIN'].includes(reactiveState.role)),
    can: (permission: string) => same.value && reactiveState.permissions.includes(permission),
    loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
  }
})
mockNuxtImport('useModuleApi', () => () => ({ getTeamModules: reactiveState.getTeamModules }))
mockNuxtImport('useOrganizationModuleApi', () => () => ({ getOrganizationModules: reactiveState.getOrganizationModules }))
// 先行リリースの閉鎖（A4-2。CMP-261201-2347）は開にして従来の導線を検証する（閉鎖中は tests/unit/components/scope-admin-closed-links.spec.ts で検証）。
mockNuxtImport('useFeatureFlagStore', () => () => ({
  closureState: 'open',
  get publicLoaded() { return reactiveState.publicLoaded }, isEnabled: (key: string) => key === 'FEATURE_RECRUITMENT_ENABLED' && reactiveState.recruitment,
  loadPublicFlags: vi.fn().mockResolvedValue(undefined),
}))
mockNuxtImport('useTeamArchiveAction', () => () => ({
  available: ref(false), busy: ref(false), syncError: ref(false), retrySync: vi.fn(), request: vi.fn(),
}))
const stubs = { ProfileHeader: { template: '<div><slot /></div>' }, FavoriteToggleButton: true,
  RoleBadge: true, Tag: true, Menu: true, BroadcastWizard: true, TeamAffiliationApplyButton: true }
const team = { id: 'team-a', slug: 'team-a', numericId: 101 } satisfies TeamResponse
const org = { id: 'org-a', numericId: 202, basicInfo: { name: 'Org A' } } satisfies OrgDetail
const teamRecruitment: TeamModuleItem = { moduleId: 12, moduleName: 'Recruitment', moduleSlug: 'recruitment', isEnabled: true, enabledAt: null, trialExpiresAt: null }
const orgRecruitment: OrgModuleItem = { moduleId: 12, moduleName: 'Recruitment', moduleSlug: 'recruitment', isEnabled: true, enabledAt: null }
const common = { followStatus: 'NONE' as const, followLoading: false, followPermissionSyncError: false,
  joinRequestStatus: 'NONE' as const, joinRequestLoading: false }
async function mountTeam() {
  const wrapper = await mountSuspended(TeamPageHeader, { props: {
    ...common, team,
    displayName: 'Team A', roleName: reactiveState.role, isAdmin: reactiveState.role === 'ADMIN',
    isAdminOrDeputy: ['ADMIN', 'DEPUTY_ADMIN'].includes(reactiveState.role), templateLabel: {},
  }, global: { stubs } })
  await flushPromises()
  return wrapper
}
async function mountOrg() {
  const wrapper = await mountSuspended(OrgPageHeader, { props: {
    ...common, org,
    orgId: 'org-a', roleName: reactiveState.role, isAdmin: reactiveState.role === 'ADMIN',
    isAdminOrDeputy: ['ADMIN', 'DEPUTY_ADMIN'].includes(reactiveState.role), ancestors: [],
  }, global: { stubs } })
  await flushPromises()
  return wrapper
}
beforeEach(() => {
  reactiveState.role = 'ADMIN'; reactiveState.permissions = []; reactiveState.recruitment = true; reactiveState.publicLoaded = true
  reactiveState.allowedType = 'team'; reactiveState.allowedId = 'team-a'; reactiveState.roleResolved = true; reactiveState.roleLoadFailed = false
  reactiveState.getTeamModules.mockReset().mockResolvedValue({ data: [teamRecruitment] })
  reactiveState.getOrganizationModules.mockReset().mockResolvedValue([orgRecruitment])
})
describe('欠席免除のヘッダ入口', () => {
  for (const scope of [
    { name: 'TEAM', type: 'team', id: 'team-a', path: '/scopes/TEAM/101/no-show-waivers', mount: mountTeam, api: reactiveState.getTeamModules, response: (enabled: boolean) => ({ data: [{ ...teamRecruitment, isEnabled: enabled }] }), empty: { data: [] } },
    { name: 'ORGANIZATION', type: 'organization', id: 'org-a', path: '/scopes/ORGANIZATION/202/no-show-waivers', mount: mountOrg, api: reactiveState.getOrganizationModules, response: (enabled: boolean) => [{ ...orgRecruitment, isEnabled: enabled }], empty: [] },
  ]) {
    for (const role of ['ADMIN', 'DEPUTY_ADMIN']) {
      it(`${scope.name}: ${role} は募集ONなら数値IDの専用入口へ進める`, async () => {
        reactiveState.allowedType = scope.type; reactiveState.allowedId = scope.id; reactiveState.role = role
        reactiveState.permissions = role === 'DEPUTY_ADMIN' ? ['MANAGE_RECRUITMENT_PENALTIES'] : []
        const wrapper = await scope.mount()
        expect(wrapper.find(`a[href="${scope.path}"]`).exists()).toBe(true)
      })
    }
    for (const scenario of ['無効', '行なし']) {
      it(`${scope.name}: 募集moduleが${scenario}なら入口を表示しない`, async () => {
        reactiveState.allowedType = scope.type; reactiveState.allowedId = scope.id
        scope.api.mockResolvedValue(scenario === '無効' ? scope.response(false) : scope.empty)
        const wrapper = await scope.mount()
        expect(wrapper.find(`a[href="${scope.path}"]`).exists()).toBe(false)
      })
    }
    it(`${scope.name}: module取得中は隠し、ONの応答後に表示する`, async () => {
      reactiveState.allowedType = scope.type; reactiveState.allowedId = scope.id
      let resolve: (value: ReturnType<typeof scope.response>) => void = () => {}
      scope.api.mockReturnValue(new Promise<ReturnType<typeof scope.response>>(r => { resolve = r }))
      const wrapper = await scope.mount()
      expect(wrapper.find(`a[href="${scope.path}"]`).exists()).toBe(false)
      resolve(scope.response(true))
      await flushPromises()
      expect(wrapper.find(`a[href="${scope.path}"]`).exists()).toBe(true)
    })
    it(`${scope.name}: 取得失敗を表示して再試行し、ONなら入口を表示する`, async () => {
      reactiveState.allowedType = scope.type; reactiveState.allowedId = scope.id
      scope.api.mockRejectedValueOnce(new Error('module fetch failed')).mockResolvedValue(scope.response(true))
      const wrapper = await scope.mount()
      await flushPromises()
      expect(wrapper.find(`a[href="${scope.path}"]`).exists()).toBe(false)
      expect(wrapper.find('[data-testid="waiver-module-error"]').exists()).toBe(true)
      await wrapper.get('[data-testid="waiver-module-retry"]').trigger('click')
      await flushPromises()
      expect(wrapper.find(`a[href="${scope.path}"]`).exists()).toBe(true)
      expect(scope.api).toHaveBeenCalledTimes(2)
    })
    for (const scenario of ['権限未解決', '権限取得失敗']) {
      it(`${scope.name}: ${scenario}では入口を表示しない`, async () => {
        reactiveState.allowedType = scope.type; reactiveState.allowedId = scope.id
        if (scenario === '権限未解決') reactiveState.roleResolved = false
        else reactiveState.roleLoadFailed = true
        const wrapper = await scope.mount()
        expect(wrapper.find(`a[href="${scope.path}"]`).exists()).toBe(false)
      })
    }
    for (const scenario of ['一般', '未付与補佐', '別scope', '募集OFF', '募集フラグ未取得']) {
      it(`${scope.name}: ${scenario} には専用入口を表示しない`, async () => {
        reactiveState.allowedType = scope.type; reactiveState.allowedId = scope.id
        if (scenario === '一般') reactiveState.role = 'MEMBER'
        if (scenario === '未付与補佐') reactiveState.role = 'DEPUTY_ADMIN'
        if (scenario === '別scope') reactiveState.allowedId = 'other-scope'
        if (scenario === '募集OFF') reactiveState.recruitment = false
        if (scenario === '募集フラグ未取得') reactiveState.publicLoaded = false
        const wrapper = await scope.mount()
        expect(wrapper.find(`a[href="${scope.path}"]`).exists()).toBe(false)
      })
    }
  }
})


describe('scope切替中の遅延応答', () => {
  it('前のチームのON応答が後着しても現在のOFF入口を表示しない', async () => {
    let resolveOld: (value: { data: TeamModuleItem[] }) => void = () => {}
    reactiveState.getTeamModules.mockReturnValueOnce(new Promise<{ data: TeamModuleItem[] }>(r => { resolveOld = r }))
      .mockResolvedValue({ data: [{ ...teamRecruitment, isEnabled: false }] })
    const wrapper = await mountTeam()
    reactiveState.allowedId = 'team-b'
    await wrapper.setProps({ team: { ...team, id: 'team-b', slug: 'team-b', numericId: 102 } })
    await flushPromises()
    resolveOld({ data: [teamRecruitment] })
    await flushPromises()
    expect(wrapper.find('a[href="/scopes/TEAM/101/no-show-waivers"]').exists()).toBe(false)
    expect(wrapper.find('a[href="/scopes/TEAM/102/no-show-waivers"]').exists()).toBe(false)
  })
})


describe('同じ補佐の権限更新', () => {
  it('付与でmoduleを一度確認して入口を出し、剥奪で直ちに閉じる', async () => {
    reactiveState.role = 'DEPUTY_ADMIN'
    const wrapper = await mountTeam()
    expect(wrapper.find('a[href="/scopes/TEAM/101/no-show-waivers"]').exists()).toBe(false)
    expect(reactiveState.getTeamModules).not.toHaveBeenCalled()
    reactiveState.permissions = ['MANAGE_RECRUITMENT_PENALTIES']
    await flushPromises()
    expect(wrapper.find('a[href="/scopes/TEAM/101/no-show-waivers"]').exists()).toBe(true)
    expect(reactiveState.getTeamModules).toHaveBeenCalledTimes(1)
    reactiveState.permissions = []
    await flushPromises()
    expect(wrapper.find('a[href="/scopes/TEAM/101/no-show-waivers"]').exists()).toBe(false)
    expect(reactiveState.getTeamModules).toHaveBeenCalledTimes(1)
  })
})
