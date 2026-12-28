import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref, computed } from 'vue'
import { featureForSidebar } from '~/constants/featureDisplay'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * CMP-261227-0652: チームサイドバーの「ナレッジベース」導線。
 *
 * pages/teams/[slug]/kb.vue はあるのに、サイドバーに入口が無かった。OPTIONAL モジュール
 * knowledge_base が有効なチームで、メンバー以上に「データ」分類へ出す。
 *
 *  TEAM-SB-KB-001: knowledge_base モジュール有効 + MEMBER ならリンクが出る
 *  TEAM-SB-KB-002: knowledge_base モジュール無効ならリンクは出ない
 *  TEAM-SB-KB-003: SUPPORTER / GUEST には出ない
 *  TEAM-SB-KB-004: 表示方針の一覧でチームのナレッジベースキーが解決できる
 *  TEAM-SB-KB-005: 6言語すべてに orgSidebar.kb がある
 */

vi.setConfig({ testTimeout: 30000 })

mockNuxtImport('useScopeFeatureVisibility', () => () => ({
  loading: ref(false),
  error: ref(undefined),
  refresh: vi.fn(),
  isVisible: () => true,
}))

const roleName = ref<string | null>('MEMBER')
vi.mock('~/composables/useRoleAccess', () => ({
  useRoleAccess: () => ({
    roleName,
    isScopeAdmin: computed(() => roleName.value === 'ADMIN'),
    // クイック確認の資格（CMP-261020-1531。実体は BE の canManageConfirmable、旧 BE は isScopeAdmin か SEND_NOTIFICATION 付きの DEPUTY_ADMIN）
    canManageConfirmable: computed(() => roleName.value === 'ADMIN'),
    // 実体の useRoleAccess と同じく、スコープの ADMIN・DEPUTY_ADMIN 割当（BE の scopeAdminOrDeputy の代用）
    canManageScope: computed(() => roleName.value === 'ADMIN' || roleName.value === 'DEPUTY_ADMIN'),
    // 実体の useRoleAccess と同じく、クイック確認の管理可否（BE の canManageConfirmable の代用）
    canManageConfirmable: computed(() => roleName.value === 'ADMIN' || roleName.value === 'DEPUTY_ADMIN'),
    can: vi.fn(() => false),
    isAdmin: computed(() => roleName.value === 'ADMIN'),
    isAdminOrDeputy: computed(
      () => ['ADMIN', 'DEPUTY_ADMIN'].includes(roleName.value ?? ''),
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
    getOrganizationModules: () => Promise.resolve([]),
  }),
}))

const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default

const KB_HREF = 'href="/teams/my-team/kb"'

async function mountSidebar() {
  const wrapper = await mountSuspended(TeamSidebar, { props: { teamId: 'my-team' } })
  await new Promise(resolve => setTimeout(resolve, 0))
  await wrapper.vm.$nextTick()
  return wrapper
}

describe('TeamSidebar ナレッジベース導線', () => {
  beforeEach(() => {
    // 先行リリースの閉鎖は開にして導線を検証する（閉鎖中は useRouteAvailability の spec で検証）。
    useFeatureFlagStore().closureState = 'open'
    vi.clearAllMocks()
    roleName.value = 'MEMBER'
    enabledModules.value = [{ moduleSlug: 'knowledge_base', isEnabled: true }]
  })

  it('TEAM-SB-KB-001: knowledge_base モジュール有効 + MEMBER ならリンクが出る', async () => {
    const wrapper = await mountSidebar()
    expect(wrapper.html()).toContain(KB_HREF)
  })

  it('TEAM-SB-KB-002: knowledge_base モジュール無効ならリンクは出ない', async () => {
    enabledModules.value = [{ moduleSlug: 'knowledge_base', isEnabled: false }]
    const wrapper = await mountSidebar()
    expect(wrapper.html()).not.toContain(KB_HREF)
  })

  it.each(['SUPPORTER', 'GUEST'])('TEAM-SB-KB-003: %s には出ない', async (role) => {
    roleName.value = role
    const wrapper = await mountSidebar()
    expect(wrapper.html()).not.toContain(KB_HREF)
  })

  it('TEAM-SB-KB-004: 表示方針の一覧でチームのナレッジベースキーが解決できる', () => {
    expect(featureForSidebar('kb', 'team')).toBe('kb')
    expect(featureForSidebar('kb', 'organization')).toBe('kb')
  })

  it('TEAM-SB-KB-005: 6言語すべてに orgSidebar.kb がある', () => {
    for (const locale of ['ja', 'en', 'zh', 'ko', 'es', 'de']) {
      const json = JSON.parse(
        readFileSync(resolve(__dirname, `../../../app/locales/${locale}/org_sidebar.json`), 'utf-8'),
      )
      expect(json.orgSidebar?.kb, locale).toBeTruthy()
    }
  })
})
