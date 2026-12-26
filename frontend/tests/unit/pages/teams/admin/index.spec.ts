import { computed } from 'vue'
import { describe, it, expect, beforeAll, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamAdminConsolePage from '~/pages/teams/[slug]/admin/index.vue'
import { GATE_ROUTE_MAP } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * ALIC-3 の根治テスト（アリシゼーション・殿が実機で確定。組織版と対になるチーム版）。
 *
 * `pages/teams/[slug]/admin/index.vue` は `<component :is="card.to ? 'NuxtLink' : 'div'">`
 * と**文字列**で NuxtLink を渡していたため、Vue がコンポーネントを解決できず
 * `<nuxtlink>` という未知タグとして描画され href が無かった。`pages/villages/[id]/admin/index.vue` /
 * `components/ActivityItem.vue` と同じ作法（`#components` から NuxtLink を明示 import
 * してコンポーネント実体を渡す）で修正した。
 *
 * 検証観点:
 *   TAC-001 遷移先ありのカードが実リンク（a[href]）として描画される
 *   TAC-002 「設定」カードの href が想定の遷移先を指す
 */

mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
/** 管理者ダッシュボードのカードは数値スコープ ID が確定してから出す。 */
const scope = vi.hoisted(() => ({ numericId: null as number | null }))
mockNuxtImport('useAlignedScopeNumericId', () => () => ({
  alignedNumericScopeId: computed(() => scope.numericId),
  loadError: computed(() => null),
  ensureLoaded: vi.fn(async () => ({ ok: true })),
}))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-000001' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

const loadPermissions = vi.fn(async () => {})
mockNuxtImport('useRoleAccess', () => () => ({
  isAdminOrDeputy: { value: true },
  loadPermissions,
}))

const getAdminActionRequired = vi.fn(async () => ({
  totalPending: 0,
  domains: [],
}))
mockNuxtImport('useScopeTabApi', () => () => ({
  getAdminActionRequired,
}))

beforeAll(async () => {
  // 先行リリースの閉鎖（A4-2。CMP-261201-2347）は開・機能別キーは全 ON にして従来のカードを検証する（閉鎖中・未取得のカードは本ファイルの TAC-003 で検証する）。
  const store = useFeatureFlagStore()
  store.closureState = 'open'
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map((key) => [key, true]))
  const warmup = await mountSuspended(TeamAdminConsolePage)
  warmup.unmount()
})

describe('pages/teams/[slug]/admin/index.vue — カードが実リンクとして描画される', () => {
  it('TAC-001: 遷移先ありのカードが a[href] として描画される（NuxtLink 文字列渡しの罠の再発防止）', async () => {
    const wrapper = await mountSuspended(TeamAdminConsolePage)
    await flushMicrotasks()

    // to を持つカードは reservations/budget/paymentRequests/members/memberCards/settings/personReports の7件（approvals は to: null）。
    const anchors = wrapper.findAll('a[href]')
    expect(anchors.length).toBe(7)
    expect(anchors.map(anchor => anchor.attributes('href'))).toContain('/teams/team-000001/admin/person-reports')
  })

  it('TAC-002: 設定ハブ・メンバー管理・QR会員証管理がそれぞれの画面を指す', async () => {
    const wrapper = await mountSuspended(TeamAdminConsolePage)
    await flushMicrotasks()

    const anchors = wrapper.findAll('a[href]')
    const hrefs = anchors.map(a => a.attributes('href'))
    expect(hrefs).toContain('/teams/team-000001/admin/settings')
    expect(hrefs).not.toContain('/teams/team-000001/settings/shift')
    expect(hrefs).toContain('/teams/team-000001/members')
    expect(hrefs).toContain('/teams/team-000001/member-cards')
  })
})

describe('pages/teams/[slug]/admin/index.vue — 閉鎖中の範囲外カード', () => {
  it.each(['closed', 'unknown'] as const)('TAC-003: 閉鎖状態 %s では予約・予算・支払い依頼・通報のカードを出さない', async (state) => {
    useFeatureFlagStore().closureState = state
    try {
      const wrapper = await mountSuspended(TeamAdminConsolePage)
      await flushMicrotasks()
      const hrefs = wrapper.findAll('a[href]').map(a => a.attributes('href'))
      expect(hrefs).not.toContain('/teams/team-000001/admin/reservations')
      expect(hrefs).not.toContain('/teams/team-000001/admin/person-reports')
      expect(hrefs).not.toContain('/teams/team-000001/budget')
      expect(hrefs).not.toContain('/teams/team-000001/payment-requests')
      expect(hrefs).toContain('/teams/team-000001/members')
    } finally {
      useFeatureFlagStore().closureState = 'open'
    }
  })
})

async function flushMicrotasks() {
  await new Promise(resolve => setTimeout(resolve, 0))
}

describe('管理者ダッシュボードのカード', () => {
  const link = 'a[href^="/admin/dashboard"]'

  it('TAC-DASH-1: 数値スコープ ID を運ぶリンクと表示名を出す', async () => {
    scope.numericId = 42
    try {
      const wrapper = await mountSuspended(TeamAdminConsolePage)
      await flushMicrotasks()
      expect(wrapper.find(link).attributes('href')).toBe('/admin/dashboard?scope=teams&scopeId=42')
      expect(wrapper.find(link).text()).toContain('adminConsole.cards.dashboard.title')
    } finally {
      scope.numericId = null
    }
  })

  it('TAC-DASH-2: 数値スコープ ID が未確定の間はカードを出さない', async () => {
    const wrapper = await mountSuspended(TeamAdminConsolePage)
    await flushMicrotasks()
    expect(wrapper.find(link).exists()).toBe(false)
  })
})
