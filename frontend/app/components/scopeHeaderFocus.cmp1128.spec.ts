import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, ref, type Component, type VNode } from 'vue'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { VueWrapper } from '@vue/test-utils'
import type { TeamResponse } from '~/types/team'
import type { OrgDetail } from '~/composables/useOrgDetail'
import TeamPageHeader from './team/TeamPageHeader.vue'
import OrgPageHeader from './organization/OrgPageHeader.vue'
import { GATE_ROUTE_MAP } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * CMP-261010-1128 修正の第3回検分（Codex）低-3（FE 試練）: シェルのヘッダの実物（TeamPageHeader・OrgPageHeader）が公開する
 * `focusHeading()` で、実際のスコープ名の h1 にフォーカスが移ること。
 * シェル（pages/teams/[slug].vue・pages/organizations/[slug].vue）は承認の後、この関数でフォーカスを引き継ぐ。
 * ページ側の試験（pages/teams/[slug].cmp1128-focus.spec.ts）はヘッダを代役にしているので、実物の公開と h1 はここで固定する。
 * マウント流儀は TeamPageHeader.archive.spec.ts・OrgPageHeader.listingNew.spec.ts に合わせる（依存は最小限の mock）。
 */
mockNuxtImport('useTeamArchiveAction', () => () => ({ available: ref(false), busy: ref(false), syncError: ref(false), retrySync: vi.fn(), request: vi.fn() }))

const MenuStub = { props: ['model'], template: '<div />' }
const stubs = {
  ProfileHeader: { template: '<div><slot /></div>' }, FavoriteToggleButton: true, RoleBadge: true, Tag: true,
  Menu: MenuStub, BroadcastWizard: true,
  Button: { props: ['label', 'disabled'], template: '<button :disabled="disabled">{{ label }}</button>' },
}

type Exposed = { focusHeading?: () => void }

/**
 * シェルと同じく、親から template ref でヘッダの公開を受け取る（mountSuspended は部品を複製して包むので、
 * 包みの vm からは子の defineExpose が見えない）。
 */
async function mountWithRef(component: Component, props: Record<string, unknown>) {
  const header = ref<Exposed | null>(null)
  const Parent = defineComponent({
    setup: () => (): VNode => h(component, { ...props, ref: header }),
  })
  wrapper = await mountSuspended(Parent, { attachTo: document.body, global: { stubs } })
  return header
}
let wrapper: VueWrapper | undefined
beforeEach(() => {
  const store = useFeatureFlagStore()
  store.closureState = 'open'
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map(key => [key, true]))
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('シェルのヘッダの実物の focusHeading()（検分3 低-3）', () => {
  it('TeamPageHeader: focusHeading() で実際のスコープ名の h1（tabindex="-1"）にフォーカスが移る', async () => {
    const header = await mountWithRef(TeamPageHeader, {
      team: { id: 1, slug: 'team-a', timestamps: { archivedAt: null } } as unknown as TeamResponse,
      displayName: 'Team A', roleName: 'SUPPORTER', isAdmin: false, isAdminOrDeputy: false,
      followStatus: 'NONE', followLoading: false, followPermissionSyncError: false,
      joinRequestStatus: 'NONE', joinRequestLoading: false, templateLabel: {},
    })
    if (!wrapper) throw new Error('マウントできていない')
    const h1 = wrapper.find('h1')
    expect(h1.text()).toBe('Team A')
    expect(h1.attributes('tabindex')).toBe('-1')
    expect(document.activeElement).not.toBe(h1.element)

    const exposed = header.value ?? {}
    expect(typeof exposed.focusHeading, 'focusHeading を defineExpose で公開する').toBe('function')
    exposed.focusHeading?.()
    expect(document.activeElement).toBe(h1.element)
  })

  it('OrgPageHeader: focusHeading() で実際のスコープ名の h1（tabindex="-1"）にフォーカスが移る', async () => {
    const header = await mountWithRef(OrgPageHeader, {
      org: { id: 1, numericId: 1, basicInfo: { name: 'Org A' }, timestamps: {} } as unknown as OrgDetail,
      orgId: 'org-a', roleName: 'SUPPORTER', isAdmin: false, isAdminOrDeputy: false,
      followStatus: 'NONE', followLoading: false, followPermissionSyncError: false,
      joinRequestStatus: 'NONE', joinRequestLoading: false, ancestors: [],
    })
    if (!wrapper) throw new Error('マウントできていない')
    const h1 = wrapper.find('h1')
    expect(h1.text()).toContain('Org A')
    expect(h1.attributes('tabindex')).toBe('-1')
    expect(document.activeElement).not.toBe(h1.element)

    const exposed = header.value ?? {}
    expect(typeof exposed.focusHeading, 'focusHeading を defineExpose で公開する').toBe('function')
    exposed.focusHeading?.()
    expect(document.activeElement).toBe(h1.element)
  })
})
