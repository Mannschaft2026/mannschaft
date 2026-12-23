import { beforeEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import type { OrgDetail } from '~/composables/useOrgDetail'
import OrgPageHeader from './OrgPageHeader.vue'
import { GATE_ROUTE_MAP } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * 組織ヘッダーの募集作成入口（CMP-261005-2105 ⑧）。AC-25。
 */
beforeEach(() => {
  const store = useFeatureFlagStore()
  store.closureState = 'open'
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map(key => [key, true]))
})

const MenuStub = { props: ['model'], template: '<div />' }
const stubs = {
  ProfileHeader: { template: '<div><slot /></div>' }, FavoriteToggleButton: true, RoleBadge: true, Tag: true,
  Menu: MenuStub, BroadcastWizard: true,
  Button: { props: ['label', 'disabled'], template: '<button :disabled="disabled">{{ label }}</button>' },
}

async function mountHeader(roleName: string, canCreateListing: boolean | undefined) {
  return mountSuspended(OrgPageHeader, {
    props: {
      org: { id: 1, numericId: 1, basicInfo: { name: '組織' }, timestamps: {} } as unknown as OrgDetail,
      orgId: 'org-a', roleName, isAdmin: roleName === 'ADMIN', isAdminOrDeputy: roleName !== 'MEMBER',
      followStatus: 'NONE', followLoading: false, followPermissionSyncError: false,
      joinRequestStatus: 'NONE', joinRequestLoading: false, ancestors: [],
      ...(canCreateListing === undefined ? {} : { canCreateListing }),
    },
    global: { stubs },
  })
}
const menuKeys = (w: Awaited<ReturnType<typeof mountHeader>>) =>
  (w.findComponent(MenuStub).props('model') as { key?: string }[]).map(i => i.key)

describe('OrgPageHeader 募集作成入口（AC-25）', () => {
  it('AC-25: MANAGE_RECRUITMENTS 保有なら PC ボタンとモバイルメニューの両方に出る', async () => {
    const w = await mountHeader('DEPUTY_ADMIN', true)
    expect(w.find('[data-testid="organization-listing-new-link"]').exists()).toBe(true)
    expect(menuKeys(w)).toContain('listing-new')
    w.unmount()
  })

  it('AC-25: 権限の無い DEPUTY_ADMIN には PC・モバイルとも出さない', async () => {
    const w = await mountHeader('DEPUTY_ADMIN', false)
    expect(w.find('[data-testid="organization-listing-new-link"]').exists()).toBe(false)
    expect(menuKeys(w)).not.toContain('listing-new')
    w.unmount()
  })

  it('AC-25: 権限未判明（prop 未指定）でも出さない', async () => {
    const w = await mountHeader('ADMIN', undefined)
    expect(w.find('[data-testid="organization-listing-new-link"]').exists()).toBe(false)
    expect(menuKeys(w)).not.toContain('listing-new')
    w.unmount()
  })
})
