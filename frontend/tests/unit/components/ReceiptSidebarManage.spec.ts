import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref, computed } from 'vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import { useTeamStore } from '~/stores/useTeamStore'
import { useOrganizationStore } from '~/stores/useOrganizationStore'
import { scopeRouteMountOptions, warmUpScopeRoute } from '../helpers/scopeRoute'

/**
 * CMP-261208-1107: 領収書の導線は「ADMIN と、RECEIPT_MANAGE を委譲された DEPUTY_ADMIN」だけに出す。
 *
 * BE は領収書の管理経路（一覧・詳細・PDF・CSV 等）を ADMIN と RECEIPT_MANAGE 付き DEPUTY_ADMIN にだけ許す。
 * 委譲なしの DEPUTY_ADMIN に「領収書」を出すと、押した先が必ず 403 になる行き止まりの導線になる。
 * 発行者設定（/admin/receipt-settings）は今回の範囲外で、従来どおり DEPUTY_ADMIN 以上に出す。
 *
 *  RCP-SB-MNG-001: [チーム/組織] ADMIN には領収書が出る
 *  RCP-SB-MNG-002: [チーム/組織] RECEIPT_MANAGE を持つ DEPUTY_ADMIN には領収書が出る
 *  RCP-SB-MNG-003: [チーム/組織] 委譲なし DEPUTY_ADMIN には領収書が出ない（発行者設定は出る）
 *  RCP-SB-MNG-004: [チーム/組織] MEMBER は RECEIPT_MANAGE を持っていても出ない（BE は DEPUTY_ADMIN のときだけ効かせる）
 *  RCP-SB-MNG-005: [チーム/組織] payment モジュール無効なら ADMIN にも出ない（モジュール判定は残す）
 *  RCP-SB-MNG-006: [チーム/組織] スコープの管理者でない SYSTEM_ADMIN には出ない（BE が 403）
 */

vi.setConfig({ testTimeout: 30000 })

mockNuxtImport('useScopeFeatureVisibility', () => () => ({
  loading: ref(false),
  ready: ref(true),
  error: ref(undefined),
  refresh: vi.fn(),
  isVisible: () => true,
}))

const roleName = ref<string | null>('ADMIN')
const permissions = ref<string[]>([])
vi.mock('~/composables/useRoleAccess', () => ({
  useRoleAccess: () => ({
    roleName,
    permissions,
    isScopeAdmin: computed(() => roleName.value === 'ADMIN'),
    // クイック確認の資格（CMP-261020-1531。実体は BE の canManageConfirmable、旧 BE は isScopeAdmin か SEND_NOTIFICATION 付きの DEPUTY_ADMIN）
    canManageConfirmable: computed(() => roleName.value === 'ADMIN' || (roleName.value === 'DEPUTY_ADMIN' && permissions.value.includes('SEND_NOTIFICATION'))),
    can: (permission: string) => permissions.value.includes(permission),
    isAdmin: computed(() => roleName.value === 'ADMIN' || roleName.value === 'SYSTEM_ADMIN'),
    // スコープの ADMIN・DEPUTY_ADMIN 割当（BE の scopeAdminOrDeputy。組織メニューの権限グループ。CMP-261211-1354）
    canManageScope: computed(() => roleName.value === 'ADMIN' || roleName.value === 'DEPUTY_ADMIN'),
    isAdminOrDeputy: computed(
      () => ['ADMIN', 'SYSTEM_ADMIN', 'DEPUTY_ADMIN'].includes(roleName.value ?? ''),
    ),
    loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
  }),
}))

const enabledModules = ref<{ moduleSlug: string; isEnabled: boolean }[]>([])
vi.mock('~/composables/useModuleApi', () => ({
  useModuleApi: () => ({
    getTeamModules: () => Promise.resolve({ data: enabledModules.value }),
  }),
}))
vi.mock('~/composables/useOrganizationModuleApi', () => ({
  useOrganizationModuleApi: () => ({
    getOrganizationModules: () => Promise.resolve(enabledModules.value),
  }),
}))

const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default
const OrganizationSidebar = (await import('~/components/OrganizationSidebar.vue')).default

// 否定の検査はクエリの有無を問わない前方一致（リンクが出ていないこと）。肯定の検査は対象スコープのクエリまで一致させる（AC-7 Codex再検分P1）。
const RECEIPTS = 'href="/admin/receipts'
const RECEIPT_SETTINGS = 'href="/admin/receipt-settings'

// /admin/* 項目は current を部品のスコープへ揃えてから出す。揃える書き込みはルートがそのスコープのときだけなので、ログイン済みでスコープのページに載せる（CMP-260902-1016 AC-7）。
const sidebars = [
  { name: 'チーム', query: '?scope=teams&amp;scopeId=101"', mount: () => mountSuspended(TeamSidebar, { ...scopeRouteMountOptions('team', 'my-team'), props: { teamId: 'my-team' } }) },
  { name: '組織', query: '?scope=organizations&amp;scopeId=201"', mount: () => mountSuspended(OrganizationSidebar, { ...scopeRouteMountOptions('organization', 'my-org'), props: { orgId: 'my-org' } }) },
]

beforeAll(warmUpScopeRoute, 30000)

async function render(mount: () => ReturnType<typeof mountSuspended>) {
  const wrapper = await mount()
  await new Promise(resolve => setTimeout(resolve, 0))
  await wrapper.vm.$nextTick()
  return wrapper.html()
}

describe.each(sidebars)('$name サイドバーの領収書導線（CMP-261208-1107 RECEIPT_MANAGE）', ({ mount, query }) => {
  beforeEach(() => {
    // 先行リリースの閉鎖（A4-2。CMP-261201-2347）は開にして従来の導線を検証する（閉鎖中は useRouteAvailability の spec で検証）。
    useFeatureFlagStore().closureState = 'open'
    // /admin/* 項目は数値スコープ ID（所属一覧から slug で解決）が確定してから出る（CMP-260902-1016）。
    useTeamStore().myTeams = [{ id: 101, slug: 'my-team', name: 'T', nickname1: null, iconUrl: null, role: 'ADMIN', template: 'x', memberCount: 1 }]
    useOrganizationStore().myOrganizations = [{ id: 201, slug: 'my-org', name: 'O', nickname1: null, iconUrl: null, role: 'ADMIN', orgType: 'x', memberCount: 1 }]
    vi.clearAllMocks()
    roleName.value = 'ADMIN'
    permissions.value = []
    enabledModules.value = [{ moduleSlug: 'payment', isEnabled: true }]
  })

  it('RCP-SB-MNG-001: ADMIN には領収書が出る', async () => {
    expect(await render(mount)).toContain(RECEIPTS + query)
  })

  it('RCP-SB-MNG-002: RECEIPT_MANAGE を持つ DEPUTY_ADMIN には領収書が出る', async () => {
    roleName.value = 'DEPUTY_ADMIN'
    permissions.value = ['RECEIPT_MANAGE']
    expect(await render(mount)).toContain(RECEIPTS + query)
  })

  it('RCP-SB-MNG-003: 委譲なし DEPUTY_ADMIN には領収書が出ない（発行者設定は従来どおり出る）', async () => {
    roleName.value = 'DEPUTY_ADMIN'
    permissions.value = ['MANAGE_SHIFTS']
    const html = await render(mount)
    expect(html).not.toContain(RECEIPTS + query)
    expect(html).toContain(RECEIPT_SETTINGS + query)
  })

  it('RCP-SB-MNG-004: MEMBER は RECEIPT_MANAGE を持っていても領収書が出ない', async () => {
    roleName.value = 'MEMBER'
    permissions.value = ['RECEIPT_MANAGE']
    expect(await render(mount)).not.toContain(RECEIPTS + query)
  })

  it('RCP-SB-MNG-005: payment モジュール無効なら ADMIN にも出ない', async () => {
    enabledModules.value = [{ moduleSlug: 'payment', isEnabled: false }]
    expect(await render(mount)).not.toContain(RECEIPTS + query)
  })

  it('RCP-SB-MNG-006: スコープの管理者でない SYSTEM_ADMIN には出ない', async () => {
    roleName.value = 'SYSTEM_ADMIN'
    expect(await render(mount)).not.toContain(RECEIPTS + query)
  })
})
