import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { ref, computed } from 'vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import { useTeamStore } from '~/stores/useTeamStore'
import { useOrganizationStore } from '~/stores/useOrganizationStore'
import { scopeRouteMountOptions, signOutFromScopeRoute, warmUpScopeRoute } from '../helpers/scopeRoute'

/**
 * CMP-260909-1141 Phase 3 のユニットテスト。
 *
 * <p>運営管理ページ群への導線を2系統で検証する:</p>
 * <ul>
 *   <li>テナント ADMIN 向け5枚 → TeamSidebar / OrganizationSidebar の absolutePath</li>
 *   <li>SYSTEM_ADMIN 向け5枚 → SystemAdminQuickLinks の quickLinks</li>
 * </ul>
 *
 * テストケース一覧:
 *  P3-TEAM-001: DEPUTY_ADMIN + repair_longterm_plan 有効なら vendors がクエリ付きで出る
 *  P3-TEAM-002: repair_longterm_plan 無効なら vendors は出ない（moduleSlug 判定が効いている証明）
 *  P3-TEAM-003: MEMBER には vendors・line-settings 等の DEPUTY_ADMIN 限定リンクが出ない
 *  P3-TEAM-004: DEPUTY_ADMIN なら line/sns/schedule-settings が絶対パスで出る（委任なしでは bulletin-categories を出さない）
 *  P3-TEAM-005: MANAGE_CONTENT を委任された DEPUTY_ADMIN には bulletin-categories が出る
 *  P3-ORG-001: 組織サイドバーでも vendors がクエリ付きで出る（repair_longterm_plan は ORGANIZATION でも有効）
 *  P3-QL-001: SYSTEM_ADMIN 向け5枚が SystemAdminQuickLinks に出る
 */

const roleName = ref<string | null>('ADMIN')
const delegated = ref<string[]>([])
vi.mock('~/composables/useRoleAccess', () => ({
  useRoleAccess: () => ({
    roleName,
    isScopeAdmin: computed(() => roleName.value === 'ADMIN'),
    // クイック確認の資格（CMP-261020-1531。実体は BE の canManageConfirmable、旧 BE は isScopeAdmin か SEND_NOTIFICATION 付きの DEPUTY_ADMIN）
    canManageConfirmable: computed(() => roleName.value === 'ADMIN' || (roleName.value === 'DEPUTY_ADMIN' && delegated.value.includes('SEND_NOTIFICATION'))),
    can: (permission: string) => delegated.value.includes(permission),
    isAdmin: computed(() => roleName.value === 'ADMIN'),
    // スコープの ADMIN・DEPUTY_ADMIN 割当（BE の scopeAdminOrDeputy。組織メニューの権限グループ。CMP-261211-1354）
    canManageScope: computed(() => roleName.value === 'ADMIN' || roleName.value === 'DEPUTY_ADMIN'),
    isAdminOrDeputy: computed(
      () => roleName.value === 'ADMIN' || roleName.value === 'DEPUTY_ADMIN',
    ),
    loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
  }),
}))

const enabledModules = ref<{ moduleSlug: string, isEnabled: boolean }[]>([])
vi.mock('~/composables/useOrganizationModuleApi', () => ({
  useOrganizationModuleApi: () => ({
    getOrganizationModules: () => Promise.resolve(enabledModules.value),
  }),
}))
vi.mock('~/composables/useModuleApi', () => ({
  useModuleApi: () => ({
    getTeamModules: () => Promise.resolve({ data: enabledModules.value }),
  }),
}))

const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default
const OrganizationSidebar = (await import('~/components/OrganizationSidebar.vue')).default
const SystemAdminQuickLinks = (await import('~/components/system-admin/SystemAdminQuickLinks.vue')).default

// /admin/* 項目は current を部品のスコープへ揃えてから出す。揃える書き込みはルートがそのスコープのときだけなので、ログイン済みでスコープのページに載せる（CMP-260902-1016 AC-7）。
async function mountTeamSidebar() {
  const wrapper = await mountSuspended(TeamSidebar, { ...scopeRouteMountOptions('team', 'team-1'), props: { teamId: 'team-1' } })
  await new Promise(resolve => setTimeout(resolve, 0))
  await wrapper.vm.$nextTick()
  return wrapper
}

async function mountOrgSidebar() {
  const wrapper = await mountSuspended(OrganizationSidebar, { ...scopeRouteMountOptions('organization', 'org-1'), props: { orgId: 'org-1' } })
  await new Promise(resolve => setTimeout(resolve, 0))
  await wrapper.vm.$nextTick()
  return wrapper
}

describe('Phase 3 運営管理ページ導線', () => {
  // mountSuspended の初回マウントが timeout を食う既知の罠への対処（既存作法に倣うウォームアップ）。
  beforeAll(async () => {
    await warmUpScopeRoute()
    // ウォームアップの描画でも所属一覧を置いておく。空だと実 API へ取りに行き、失敗応答が後のテストの最中に届いて
    // beforeEach で置いた所属一覧を空へ書き換える（数値 ID が消えて /admin/* が出なくなる）。
    useTeamStore().myTeams = [{ id: 101, slug: 'team-1', name: 'T', nickname1: null, iconUrl: null, role: 'ADMIN', template: 'x', memberCount: 1 }]
    roleName.value = 'ADMIN'
    enabledModules.value = [{ moduleSlug: 'repair_longterm_plan', isEnabled: true }]
    await mountTeamSidebar()
  }, 30000)

  beforeEach(() => {
    // 先行リリースの閉鎖（A4-2。CMP-261201-2347）は開にして従来の導線を検証する（閉鎖中は useRouteAvailability の spec で検証）。
    useFeatureFlagStore().closureState = 'open'
    vi.clearAllMocks()
    // 業者マスタの scopeId は数値 ID。所属一覧（ストア）から slug で解決する（slug を scopeId に流さない。CMP-260902-1016）。
    useTeamStore().myTeams = [{ id: 101, slug: 'team-1', name: 'T', nickname1: null, iconUrl: null, role: 'ADMIN', template: 'x', memberCount: 1 }]
    useOrganizationStore().myOrganizations = [{ id: 201, slug: 'org-1', name: 'O', nickname1: null, iconUrl: null, role: 'ADMIN', orgType: 'x', memberCount: 1 }]
    roleName.value = 'ADMIN'
    delegated.value = []
    enabledModules.value = [{ moduleSlug: 'repair_longterm_plan', isEnabled: true }]
  })

  it('P3-TEAM-001: DEPUTY_ADMIN + repair_longterm_plan 有効なら vendors がクエリ付きで出る', async () => {
    roleName.value = 'DEPUTY_ADMIN'
    const wrapper = await mountTeamSidebar()
    expect(wrapper.html()).toContain('href="/admin/vendors?scope=teams&amp;scopeId=101"')
  })

  it('P3-TEAM-002: repair_longterm_plan 無効なら vendors は出ない', async () => {
    enabledModules.value = [{ moduleSlug: 'repair_longterm_plan', isEnabled: false }]
    const wrapper = await mountTeamSidebar()
    expect(wrapper.html()).not.toContain('/admin/vendors')
  })

  it('P3-TEAM-003: MEMBER には DEPUTY_ADMIN 限定リンクが出ない', async () => {
    roleName.value = 'MEMBER'
    const wrapper = await mountTeamSidebar()
    const html = wrapper.html()
    expect(html).not.toContain('/admin/vendors')
    expect(html).not.toContain('/admin/line-settings')
    expect(html).not.toContain('/admin/sns-settings')
    expect(html).not.toContain('/admin/schedule-settings')
    // カテゴリ CRUD は BE が requireManageContent（DEPUTY_ADMIN 付与判定）を要求するため、
    // 一般 MEMBER に見せると押しても 403 になる導線を作ることになる。
    expect(html).not.toContain('/admin/bulletin-categories')
  })

  it('P3-TEAM-004: DEPUTY_ADMIN なら line/sns/schedule-settings が出る。委任なしでは bulletin-categories を出さない', async () => {
    roleName.value = 'DEPUTY_ADMIN'
    enabledModules.value = [
      { moduleSlug: 'repair_longterm_plan', isEnabled: true },
      { moduleSlug: 'bulletin', isEnabled: true },
    ]
    const wrapper = await mountTeamSidebar()
    const html = wrapper.html()
    expect(html).toContain('href="/admin/line-settings?scope=teams&amp;scopeId=101"')
    expect(html).toContain('href="/admin/sns-settings?scope=teams&amp;scopeId=101"')
    expect(html).toContain('href="/admin/schedule-settings?scope=teams&amp;scopeId=101"')
    expect(html).not.toContain('/admin/bulletin-categories')
  })

  it('P3-TEAM-005: MANAGE_CONTENT を委任された DEPUTY_ADMIN には bulletin-categories が出る', async () => {
    roleName.value = 'DEPUTY_ADMIN'
    delegated.value = ['MANAGE_CONTENT']
    enabledModules.value = [{ moduleSlug: 'bulletin', isEnabled: true }]
    const wrapper = await mountTeamSidebar()
    expect(wrapper.html()).toContain('href="/admin/bulletin-categories?scope=teams&amp;scopeId=101"')
  })

  it('P3-ORG-001: 組織サイドバーでも vendors がクエリ付きで出る', async () => {
    roleName.value = 'DEPUTY_ADMIN'
    const wrapper = await mountOrgSidebar()
    expect(wrapper.html()).toContain('href="/admin/vendors?scope=organizations&amp;scopeId=201"')
  })
})

describe('Phase 3 SYSTEM_ADMIN クイックリンク', () => {
  // サイドバーの検証はログイン済みでスコープのページに載せる。この部品は '/' で描画するので、元の未ログインの前提へ戻す
  // （ログイン済みのまま '/' へ移ると別画面へ転送され、その読み込みで時間切れになる）。
  beforeEach(signOutFromScopeRoute)

  async function mountQuickLinks() {
    return mountSuspended(SystemAdminQuickLinks)
  }

  it('P3-QL-001: 5枚のリンクがすべて出る', async () => {
    useFeatureFlagStore().closureState = 'open'
    const wrapper = await mountQuickLinks()
    const html = wrapper.html()
    expect(html).toContain('href="/admin/villages/creation-requests"')
    expect(html).toContain('href="/admin/seasonal-wallpapers"')
    expect(html).toContain('href="/admin/storage-plans"')
    expect(html).toContain('href="/admin/point-card-synonyms"')
    expect(html).toContain('href="/admin/appeals"')
  })

  it('P3-QL-002: 先行リリースの閉鎖中は季節壁紙・ストレージプランのリンクを出さない', async () => {
    useFeatureFlagStore().closureState = 'closed'
    const wrapper = await mountQuickLinks()
    expect(wrapper.html()).not.toContain('href="/admin/seasonal-wallpapers"')
    expect(wrapper.html()).not.toContain('href="/admin/storage-plans"')
    expect(wrapper.html()).toContain('href="/admin/feature-flags"')
  })
})
