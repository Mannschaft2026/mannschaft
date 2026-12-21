import { beforeEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import type { TeamResponse } from '~/types/team'
import TeamPageHeader from './TeamPageHeader.vue'
import { GATE_ROUTE_MAP } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * チームヘッダーの募集作成入口（CMP-261005-2105 ⑧）。AC-11。
 * ADMIN・DEPUTY_ADMIN というロールではなく MANAGE_RECRUITMENTS の保有（canCreateListing）で出し分ける。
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
  return mountSuspended(TeamPageHeader, {
    props: {
      team: { id: 1, slug: 'team-a', timestamps: { archivedAt: null } } as unknown as TeamResponse,
      displayName: 'チーム', roleName, isAdmin: roleName === 'ADMIN', isAdminOrDeputy: roleName !== 'MEMBER',
      followStatus: 'NONE', followLoading: false, followPermissionSyncError: false,
      joinRequestStatus: 'NONE', joinRequestLoading: false, templateLabel: {},
      ...(canCreateListing === undefined ? {} : { canCreateListing }),
    },
    global: { stubs },
  })
}
const menuKeys = (w: Awaited<ReturnType<typeof mountHeader>>) =>
  (w.findComponent(MenuStub).props('model') as { key?: string }[]).map(i => i.key)

describe('TeamPageHeader 募集作成入口（AC-11）', () => {
  it('AC-11: MANAGE_RECRUITMENTS 保有なら PC ボタンとモバイルメニューの両方に出る', async () => {
    const w = await mountHeader('DEPUTY_ADMIN', true)
    expect(w.find('[data-testid="team-listing-new-link"]').exists()).toBe(true)
    expect(menuKeys(w)).toContain('listing-new')
    w.unmount()
  })

  it('AC-11: 権限の無い DEPUTY_ADMIN には PC・モバイルとも出さない', async () => {
    const w = await mountHeader('DEPUTY_ADMIN', false)
    expect(w.find('[data-testid="team-listing-new-link"]').exists()).toBe(false)
    expect(menuKeys(w)).not.toContain('listing-new')
    w.unmount()
  })

  it('AC-11: 権限未判明（prop 未指定）でも出さない', async () => {
    const w = await mountHeader('ADMIN', undefined)
    expect(w.find('[data-testid="team-listing-new-link"]').exists()).toBe(false)
    expect(menuKeys(w)).not.toContain('listing-new')
    w.unmount()
  })
})
