import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref, computed } from 'vue'

/**
 * CMP-261127-1814 ALIC-7: チームサイドバーの「デジタルサイネージ」導線。
 *
 * pages/teams/[slug]/signage.vue はあるのに、チームのサイドバー・タブ・ダッシュボードのどこにも
 * 入口が無く、URL を直打ちしないと管理画面へ辿り着けなかった。組織サイドバー（orgSidebar.signage）に倣い、
 * 画面の作成・トークン発行ができる管理者（BE の checkAdminOrAbove＝ADMIN/DEPUTY_ADMIN）にだけ出す。
 * OPTIONAL モジュール digital_signage の ON/OFF（/teams/{slug}/modules）と機能ゲートにも従う。
 *
 *  TEAM-SB-SG-001: digital_signage 有効 + ADMIN / DEPUTY_ADMIN ならリンクが出る
 *  TEAM-SB-SG-002: MEMBER / SUPPORTER / GUEST には出ない
 *  TEAM-SB-SG-003: digital_signage 無効なら管理者にも出ない
 *  TEAM-SB-SG-004: 機能ゲート FEATURE_PROMOTION_ENABLED が閉じていれば出ない（route ゲートと揃える）
 *  TEAM-SB-SG-005: 6言語すべてに teamSidebar.item.signage がある
 */

vi.setConfig({ testTimeout: 30000 })

mockNuxtImport('useScopeFeatureVisibility', () => () => ({
  loading: ref(false),
  ready: ref(true),
  error: ref(undefined),
  refresh: vi.fn(),
  isVisible: () => true,
}))

const gateOpen = ref(true)
mockNuxtImport('useFeatureFlagStore', () => () => ({
  // 先行リリースの閉鎖（A4-2。CMP-261201-2347）は開にして従来の導線を検証する。
  closureState: 'open',
  isEnabled: (key: string) => key === 'FEATURE_PROMOTION_ENABLED' ? gateOpen.value : true,
}))

const roleName = ref<string | null>('ADMIN')
vi.mock('~/composables/useRoleAccess', () => ({
  useRoleAccess: () => ({
    roleName,
    isScopeAdmin: computed(() => roleName.value === 'ADMIN'),
    // クイック確認の資格（CMP-261020-1531。実体は BE の canManageConfirmable、旧 BE は isScopeAdmin か SEND_NOTIFICATION 付きの DEPUTY_ADMIN）
    canManageConfirmable: computed(() => roleName.value === 'ADMIN'),
    // 実体の useRoleAccess と同じく、スコープの ADMIN・DEPUTY_ADMIN 割当（BE の scopeAdminOrDeputy の代用）
    canManageScope: computed(() => roleName.value === 'ADMIN' || roleName.value === 'DEPUTY_ADMIN'),
    can: vi.fn(() => false),
    isAdmin: computed(() => roleName.value === 'ADMIN' || roleName.value === 'SYSTEM_ADMIN'),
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
    getOrganizationModules: () => Promise.resolve([]),
  }),
}))

const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default

const SIGNAGE_HREF = 'href="/teams/my-team/signage"'

async function mountSidebar() {
  const wrapper = await mountSuspended(TeamSidebar, { props: { teamId: 'my-team' } })
  await new Promise(resolve => setTimeout(resolve, 0))
  await wrapper.vm.$nextTick()
  return wrapper
}

describe('TeamSidebar デジタルサイネージ導線', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    roleName.value = 'ADMIN'
    gateOpen.value = true
    enabledModules.value = [{ moduleSlug: 'digital_signage', isEnabled: true }]
  })

  it.each(['ADMIN', 'DEPUTY_ADMIN'])('TEAM-SB-SG-001: %s にはリンクが出る', async (role) => {
    roleName.value = role
    const wrapper = await mountSidebar()
    expect(wrapper.html()).toContain(SIGNAGE_HREF)
  })

  it.each(['MEMBER', 'SUPPORTER', 'GUEST'])('TEAM-SB-SG-002: %s には出ない', async (role) => {
    roleName.value = role
    const wrapper = await mountSidebar()
    expect(wrapper.html()).not.toContain(SIGNAGE_HREF)
  })

  it('TEAM-SB-SG-003: digital_signage モジュール無効なら出ない', async () => {
    enabledModules.value = [{ moduleSlug: 'digital_signage', isEnabled: false }]
    const wrapper = await mountSidebar()
    expect(wrapper.html()).not.toContain(SIGNAGE_HREF)
  })

  it('TEAM-SB-SG-004: 機能ゲートが閉じていれば出ない', async () => {
    gateOpen.value = false
    const wrapper = await mountSidebar()
    expect(wrapper.html()).not.toContain(SIGNAGE_HREF)
  })

  it('TEAM-SB-SG-005: 6言語すべてに teamSidebar.item.signage がある', () => {
    for (const locale of ['ja', 'en', 'zh', 'ko', 'es', 'de']) {
      const json = JSON.parse(
        readFileSync(resolve(__dirname, `../../../app/locales/${locale}/team_sidebar.json`), 'utf-8'),
      )
      expect(json.teamSidebar?.item?.signage ?? json.item?.signage, locale).toBeTruthy()
    }
  })
})
