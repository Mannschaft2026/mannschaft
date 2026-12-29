import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { ref, computed } from 'vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import { useOrganizationStore } from '~/stores/useOrganizationStore'
import { scopeRouteMountOptions, warmUpScopeRoute } from '../helpers/scopeRoute'

/**
 * CMP-260907-0851 組織サイドバーの領収書導線のユニットテスト。
 *
 * <p>領収書の 2 画面（`/admin/receipts` / `/admin/receipt-settings`）は
 * スコープ配下ではなく横断ルートに置かれており、これまでアプリ内のどこからも
 * 辿り着けなかった。組織サイドバーからの導線が「決済(payment)モジュール有効」
 * かつ「DEPUTY_ADMIN 以上」のときにだけ出ることを固定する。</p>
 *
 * テストケース一覧:
 *  ORG-SB-RCP-001: payment 有効 + ADMIN なら領収書・発行者設定リンクが絶対パスで出る
 *  ORG-SB-RCP-002: payment 無効なら領収書リンクは出ない（死んだ導線を作らない）
 *  ORG-SB-RCP-003: 一般メンバー（MEMBER）には領収書リンクは出ない
 */

const roleName = ref<string | null>('ADMIN')
vi.mock('~/composables/useRoleAccess', () => ({
  useRoleAccess: () => ({
    roleName,
    isScopeAdmin: computed(() => roleName.value === 'ADMIN'),
    // クイック確認の資格（CMP-261020-1531。実体は BE の canManageConfirmable、旧 BE は isScopeAdmin か SEND_NOTIFICATION 付きの DEPUTY_ADMIN）
    canManageConfirmable: computed(() => roleName.value === 'ADMIN'),
    can: vi.fn(() => false),
    isAdmin: computed(() => roleName.value === 'ADMIN'),
    // スコープの ADMIN・DEPUTY_ADMIN 割当（BE の scopeAdminOrDeputy。組織メニューの権限グループ。CMP-261211-1354）
    canManageScope: computed(() => roleName.value === 'ADMIN' || roleName.value === 'DEPUTY_ADMIN'),
    isAdminOrDeputy: computed(
      () => roleName.value === 'ADMIN' || roleName.value === 'DEPUTY_ADMIN',
    ),
    loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
  }),
}))

const enabledModules = ref<{ moduleSlug: string; isEnabled: boolean }[]>([])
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

const OrganizationSidebar = (await import('~/components/OrganizationSidebar.vue')).default

// /admin/* 項目は current を部品のスコープへ揃えてから出す。揃える書き込みはルートがそのスコープのときだけなので、ログイン済みでスコープのページに載せる（CMP-260902-1016 AC-7）。
beforeAll(warmUpScopeRoute, 30000)

async function mountSidebar() {
  const wrapper = await mountSuspended(OrganizationSidebar, { ...scopeRouteMountOptions('organization', 'my-org'), props: { orgId: 'my-org' } })
  // onMounted 内のモジュール取得完了を待つ。
  await new Promise(resolve => setTimeout(resolve, 0))
  await wrapper.vm.$nextTick()
  return wrapper
}

function receiptLinks(html: string): string[] {
  // リンクは対象スコープをクエリで運ぶ（AC-7 Codex再検分P1）。出ているかどうかはクエリの有無を問わず数える。
  return ['/admin/receipts', '/admin/receipt-settings'].filter(p => html.includes(`href="${p}"`) || html.includes(`href="${p}?`))
}

describe('OrganizationSidebar 領収書導線', () => {
  beforeEach(() => {
    // 先行リリースの閉鎖（A4-2。CMP-261201-2347）は開にして従来の導線を検証する（閉鎖中は useRouteAvailability の spec で検証）。
    useFeatureFlagStore().closureState = 'open'
    // /admin/* 項目は数値スコープ ID（所属一覧から slug で解決）が確定してから出る（CMP-260902-1016）。
    useOrganizationStore().myOrganizations = [{ id: 201, slug: 'my-org', name: 'O', nickname1: null, iconUrl: null, role: 'ADMIN', orgType: 'x', memberCount: 1 }]
    vi.clearAllMocks()
    roleName.value = 'ADMIN'
    enabledModules.value = [{ moduleSlug: 'payment', isEnabled: true }]
  })

  it('ORG-SB-RCP-001: payment 有効 + ADMIN なら領収書2画面へのリンクが出る', async () => {
    const wrapper = await mountSidebar()
    expect(receiptLinks(wrapper.html()).sort()).toEqual([
      '/admin/receipt-settings',
      '/admin/receipts',
    ])
    expect(wrapper.html()).toContain('href="/admin/receipts?scope=organizations&amp;scopeId=201"')
    expect(wrapper.html()).toContain('href="/admin/receipt-settings?scope=organizations&amp;scopeId=201"')
  })

  it('ORG-SB-RCP-002: payment 無効なら領収書リンクは出ない', async () => {
    enabledModules.value = [{ moduleSlug: 'payment', isEnabled: false }]
    const wrapper = await mountSidebar()
    expect(receiptLinks(wrapper.html())).toEqual([])
  })

  it('ORG-SB-RCP-003: 一般メンバーには領収書リンクは出ない', async () => {
    roleName.value = 'MEMBER'
    const wrapper = await mountSidebar()
    expect(receiptLinks(wrapper.html())).toEqual([])
  })
})
