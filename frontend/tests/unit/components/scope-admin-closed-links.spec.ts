import { beforeEach, describe, expect, it } from 'vitest'
import { ref } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { VueWrapper } from '@vue/test-utils'
import SystemAdminQuickLinks from '~/components/system-admin/SystemAdminQuickLinks.vue'
import MemberProfileCard from '~/components/member-profile/MemberProfileCard.vue'
import TeamPageHeader from '~/components/team/TeamPageHeader.vue'
import OrgPageHeader from '~/components/organization/OrgPageHeader.vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import { GATE_ROUTE_MAP, type ClosureState } from '~/constants/featureGates'
import type { TeamResponse } from '~/types/team'

mockNuxtImport('useNoShowWaiverHeader', () => () => ({
  allowed: ref(true),
  moduleState: ref('on'),
  retry: () => {},
}))

/**
 * 先行リリース A4-2 T4（CMP-261201-2347）: チーム・組織・管理系の画面にある範囲外（閉鎖先）への導線は、
 * 閉鎖中・閉鎖状態が未取得のときは描かず、閉鎖が開のときだけ従来どおり出す（AC-1/2/4）。
 */

function setClosure(state: ClosureState) {
  const store = useFeatureFlagStore()
  store.closureState = state
  // 機能別キーは全て ON にして、閉鎖状態だけの違いを検証する。
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map((key) => [key, true]))
}

beforeEach(() => {
  // 各テストの前に閉鎖状態を未取得へ戻す（Nuxt アプリの pinia を使う）。
  setClosure('unknown')
})

describe('SystemAdminQuickLinks（管理メニュー）', () => {
  const closedTargets = [
    '/admin/advertiser-accounts',
    '/admin/ad-rate-cards',
    '/admin/reports',
    '/system-admin/billing',
    '/system-admin/ranch',
    '/admin/appeals',
  ]

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では閉鎖先のリンクを描かず、範囲内のリンクは残す', async (state) => {
    setClosure(state)
    const wrapper = await mountSuspended(SystemAdminQuickLinks)
    const hrefs = wrapper.findAll('a').map((a) => a.attributes('href'))
    for (const target of closedTargets) expect(hrefs).not.toContain(target)
    expect(hrefs).toContain('/admin/users')
    expect(hrefs).toContain('/admin/announcements')
  })

  it('閉鎖が開なら閉鎖先のリンクも従来どおり出す', async () => {
    setClosure('open')
    const wrapper = await mountSuspended(SystemAdminQuickLinks)
    const hrefs = wrapper.findAll('a').map((a) => a.attributes('href'))
    for (const target of closedTargets) expect(hrefs).toContain(target)
  })
})

describe('MemberProfileCard（メンバー別 試合分析への導線）', () => {
  const profile = { id: 1, userId: 7, displayName: 'A', fields: {} } as unknown as InstanceType<
    typeof MemberProfileCard
  >['$props']['profile']
  const link = '/teams/fc/members/7/match-analytics'

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では試合分析のリンクを描かない', async (state) => {
    setClosure(state)
    const wrapper = await mountSuspended(MemberProfileCard, { props: { profile, teamId: 'fc' } })
    expect(wrapper.find(`a[href="${link}"]`).exists()).toBe(false)
  })

  it('閉鎖が開なら試合分析のリンクを出す', async () => {
    setClosure('open')
    const wrapper = await mountSuspended(MemberProfileCard, { props: { profile, teamId: 'fc' } })
    expect(wrapper.find(`a[href="${link}"]`).exists()).toBe(true)
  })
})

describe('TeamPageHeader / OrgPageHeader（市・募集・免除申請の導線）', () => {
  const teamProps = {
    team: { id: 1, slug: 'fc', name: 'FC', numericId: 11 } as unknown as TeamResponse,
    displayName: 'FC',
    roleName: 'ADMIN',
    isAdmin: true,
    isAdminOrDeputy: true,
    canCreateListing: true,
    followStatus: 'NONE',
    followLoading: false,
    followPermissionSyncError: false,
    joinRequestStatus: 'NONE',
    joinRequestLoading: false,
    templateLabel: {},
  } as unknown as InstanceType<typeof TeamPageHeader>['$props']

  const orgProps = {
    orgId: 'org',
    org: { numericId: 21, basicInfo: { name: 'ORG' } },
    roleName: 'ADMIN',
    isAdmin: true,
    isAdminOrDeputy: true,
    canCreateListing: true,
    followStatus: 'NONE',
    followLoading: false,
    followPermissionSyncError: false,
    joinRequestStatus: 'NONE',
    joinRequestLoading: false,
    ancestors: [],
  } as unknown as InstanceType<typeof OrgPageHeader>['$props']

  // 2 つのコンポーネント型の union を describe.each に渡すと TS2590（union が複雑すぎる）になるため、
  // マウント処理を VueWrapper を返す関数にして型を揃える。
  interface HeaderCase {
    name: string
    pre: string
    mountHeader: () => Promise<VueWrapper>
  }
  const cases: HeaderCase[] = [
    { name: 'チーム', pre: 'team', mountHeader: () => mountSuspended(TeamPageHeader, { props: teamProps }) as Promise<VueWrapper> },
    { name: '組織', pre: 'organization', mountHeader: () => mountSuspended(OrgPageHeader, { props: orgProps }) as Promise<VueWrapper> },
  ]
  const TESTIDS = (pre: string) => [`${pre}-market-link`, `${pre}-listing-new-link`, `${pre}-waiver-link`]

  describe.each(cases)('$name', ({ pre, mountHeader }) => {
    it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では市・札・免除申請のボタン／リンクとメニュー項目を描かない', async (state) => {
      setClosure(state)
      const wrapper = await mountHeader()
      for (const id of TESTIDS(pre)) expect(wrapper.find(`[data-testid="${id}"]`).exists()).toBe(false)
      const keys = (wrapper.findComponent({ name: 'Menu' }).props('model') as Array<{ key?: string }>).map((i) => i.key)
      expect(keys).not.toContain('market')
      expect(keys).not.toContain('listing-new')
      expect(keys).not.toContain('waiver')
    })

    it('閉鎖が開なら市・札・免除申請のボタン／リンクとメニュー項目を出す', async () => {
      setClosure('open')
      const wrapper = await mountHeader()
      for (const id of TESTIDS(pre)) expect(wrapper.find(`[data-testid="${id}"]`).exists()).toBe(true)
      const keys = (wrapper.findComponent({ name: 'Menu' }).props('model') as Array<{ key?: string }>).map((i) => i.key)
      expect(keys).toEqual(expect.arrayContaining(['market', 'listing-new', 'waiver']))
    })
  })
})
