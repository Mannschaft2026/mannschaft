import { computed } from 'vue'
import { describe, it, expect, beforeAll, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import OrgAdminConsolePage from '~/pages/organizations/[slug]/admin/index.vue'
import { GATE_ROUTE_MAP } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * ALIC-3 の根治テスト（アリシゼーション・殿が実機で確定）。
 *
 * `pages/organizations/[slug]/admin/index.vue` は `<component :is="card.to ? 'NuxtLink' : 'div'">`
 * と**文字列**で NuxtLink を渡していたため、Vue がコンポーネントを解決できず
 * `<nuxtlink>` という未知タグとして描画され href が無かった（実機で org-000004 の
 * ADMIN で確認・6カード全て遷移しない）。`pages/villages/[id]/admin/index.vue` /
 * `components/ActivityItem.vue` と同じ作法（`#components` から NuxtLink を明示 import
 * してコンポーネント実体を渡す）で修正した。
 *
 * 検証観点:
 *   OAC-001 遷移先ありのカードが実リンク（a[href]）として描画される
 *   OAC-002 「設定」カードの href が想定の遷移先を指す
 */

/** 管理者ダッシュボードのカードは数値スコープ ID が確定してから出す。 */
const scope = vi.hoisted(() => ({ numericId: null as number | null }))
mockNuxtImport('useAlignedScopeNumericId', () => () => ({
  alignedNumericScopeId: computed(() => scope.numericId),
  loadError: computed(() => null),
  ensureLoaded: vi.fn(async () => ({ ok: true })),
}))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-000004' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

const loadPermissions = vi.fn(async () => {})
const access = { isAdmin: true }
mockNuxtImport('useRoleAccess', () => () => ({
  isAdminOrDeputy: { value: true },
  isAdmin: { get value() { return access.isAdmin } },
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
  // 先行リリースの閉鎖（A4-2。CMP-261201-2347）は開・機能別キーは全 ON にして従来のカードを検証する（閉鎖中・未取得のカードは本ファイルの OAC-003 で検証する）。
  const store = useFeatureFlagStore()
  store.closureState = 'open'
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map((key) => [key, true]))
  const warmup = await mountSuspended(OrgAdminConsolePage)
  warmup.unmount()
})

describe('pages/organizations/[slug]/admin/index.vue — カードが実リンクとして描画される', () => {
  it('OAC-001: 遷移先ありのカードが a[href] として描画される（NuxtLink 文字列渡しの罠の再発防止）', async () => {
    const wrapper = await mountSuspended(OrgAdminConsolePage)
    await flushMicrotasks()

    // to を持つカードは budget/payments/paymentRequests/members/memberCards/settings/teamAffiliation/pointCards/personReports の9件（approvals は to: null）。
    const anchors = wrapper.findAll('a[href]')
    expect(anchors.length).toBe(9)
    expect(anchors.map(anchor => anchor.attributes('href'))).toContain('/organizations/org-000004/admin/person-reports')
  })

  it('OAC-002: 設定ハブ・メンバー管理・QR会員証管理がそれぞれの画面を指す', async () => {
    const wrapper = await mountSuspended(OrgAdminConsolePage)
    await flushMicrotasks()

    const anchors = wrapper.findAll('a[href]')
    const hrefs = anchors.map(a => a.attributes('href'))
    expect(hrefs).toContain('/organizations/org-000004/admin/settings')
    expect(hrefs).not.toContain('/organizations/org-000004/settings/faq-settings')
    expect(hrefs).toContain('/organizations/org-000004/members')
    expect(hrefs).toContain('/organizations/org-000004/member-cards')
  })
})

describe('pages/organizations/[slug]/admin/index.vue — チーム加盟の設定カード', () => {
  it('OAC-003: ADMIN には「チーム加盟の設定」カードが出て、設定画面を指す', async () => {
    access.isAdmin = true
    const wrapper = await mountSuspended(OrgAdminConsolePage)
    await flushMicrotasks()
    const hrefs = wrapper.findAll('a[href]').map(a => a.attributes('href'))
    expect(hrefs).toContain('/organizations/org-000004/settings/team-affiliation')
  })

  it('OAC-004: DEPUTY_ADMIN にはそのカードを出さない', async () => {
    access.isAdmin = false
    const wrapper = await mountSuspended(OrgAdminConsolePage)
    await flushMicrotasks()
    const hrefs = wrapper.findAll('a[href]').map(a => a.attributes('href'))
    expect(hrefs).not.toContain('/organizations/org-000004/settings/team-affiliation')
    access.isAdmin = true
  })
})

describe('pages/organizations/[slug]/admin/index.vue — 閉鎖中の範囲外カード', () => {
  it.each(['closed', 'unknown'] as const)('OAC-003: 閉鎖状態 %s では予算・支払い・支払い依頼・ポイントカード・通報のカードを出さない', async (state) => {
    useFeatureFlagStore().closureState = state
    try {
      const wrapper = await mountSuspended(OrgAdminConsolePage)
      await flushMicrotasks()
      const hrefs = wrapper.findAll('a[href]').map(a => a.attributes('href'))
      expect(hrefs).not.toContain('/organizations/org-000004/budget')
      expect(hrefs).not.toContain('/organizations/org-000004/payments')
      expect(hrefs).not.toContain('/organizations/org-000004/payment-requests')
      expect(hrefs).not.toContain('/organizations/org-000004/admin/point-cards')
      expect(hrefs).not.toContain('/organizations/org-000004/admin/person-reports')
      expect(hrefs).toContain('/organizations/org-000004/members')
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

  it('OAC-DASH-1: 数値スコープ ID を運ぶリンクと表示名を出す', async () => {
    scope.numericId = 42
    try {
      const wrapper = await mountSuspended(OrgAdminConsolePage)
      await flushMicrotasks()
      expect(wrapper.find(link).attributes('href')).toBe('/admin/dashboard?scope=organizations&scopeId=42')
      expect(wrapper.find(link).text()).toContain('adminConsole.cards.dashboard.title')
    } finally {
      scope.numericId = null
    }
  })

  it('OAC-DASH-2: 数値スコープ ID が未確定の間はカードを出さない', async () => {
    const wrapper = await mountSuspended(OrgAdminConsolePage)
    await flushMicrotasks()
    expect(wrapper.find(link).exists()).toBe(false)
  })
})
