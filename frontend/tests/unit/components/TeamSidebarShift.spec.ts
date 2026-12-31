import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref, computed } from 'vue'

/**
 * CMP-261014-1425: チームサイドバーのシフト導線を機能ゲート FEATURE_SHIFT_ENABLED で出し分ける。
 *
 * フラグ OFF でも「シフト」「シフト設定」が残り、押すと feature-gate ミドルウェアに /dashboard へ戻されていた。
 * route 層（GATE_ROUTE_MAP の `/teams/{slug}/shifts`・`/teams/{slug}/settings/shift`）と同じ gate_key で導線を隠す。
 *
 *  TEAM-SB-SFT-001: ゲート ON + MEMBER + shift モジュール有効ならシフトのリンクが出る
 *  TEAM-SB-SFT-002: ゲート OFF ならシフトのリンクは出ない
 *  TEAM-SB-SFT-003: フラグ未取得なら（fail-closed）出ない
 *  TEAM-SB-SFT-004: SYSTEM_ADMIN でもゲート OFF なら出ない
 *  TEAM-SB-SFT-005: ADMIN にはゲート ON ならシフト設定のリンクが出る
 *  TEAM-SB-SFT-006: ADMIN でもゲート OFF ならシフト設定のリンクは出ない（access 判定より先にゲートを見る）
 *  TEAM-SB-SFT-007: ゲート OFF でもゲート対象外の項目（スケジュール）は回帰せず出る
 */

vi.setConfig({ testTimeout: 30000 })

mockNuxtImport('useScopeFeatureVisibility', () => () => ({
  loading: ref(false),
  ready: ref(true),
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
const { useFeatureFlagStore } = await import('~/stores/featureFlags')

const GATE = 'FEATURE_SHIFT_ENABLED'
const SHIFTS_HREF = 'href="/teams/my-team/shifts"'
const SHIFT_SETTINGS_HREF = 'href="/teams/my-team/settings/shift"'
const SCHEDULE_HREF = 'href="/teams/my-team/schedule"'

async function mountSidebar() {
  const wrapper = await mountSuspended(TeamSidebar, { props: { teamId: 'my-team' } })
  await new Promise(resolve => setTimeout(resolve, 0))
  await wrapper.vm.$nextTick()
  return wrapper
}

function setFlags(flags: Record<string, boolean>) {
  useFeatureFlagStore().flags = flags
}

describe('TeamSidebar シフト導線の機能ゲート', () => {
  beforeEach(() => {
    // 先行リリースの閉鎖（A4-2。CMP-261201-2347）は開にして従来の導線を検証する（閉鎖中は useRouteAvailability の spec で検証）。
    useFeatureFlagStore().closureState = 'open'
    vi.clearAllMocks()
    roleName.value = 'MEMBER'
    enabledModules.value = [
      { moduleSlug: 'shift', isEnabled: true },
      { moduleSlug: 'schedule', isEnabled: true },
    ]
    setFlags({ [GATE]: true })
  })

  it('TEAM-SB-SFT-001: ゲート ON + MEMBER ならシフトのリンクが出る', async () => {
    const wrapper = await mountSidebar()
    expect(wrapper.html()).toContain(SHIFTS_HREF)
  })

  it('TEAM-SB-SFT-002: ゲート OFF ならシフトのリンクは出ない', async () => {
    setFlags({ [GATE]: false })
    const wrapper = await mountSidebar()
    expect(wrapper.html()).not.toContain(SHIFTS_HREF)
  })

  it('TEAM-SB-SFT-003: フラグ未取得なら（fail-closed）出ない', async () => {
    setFlags({})
    const wrapper = await mountSidebar()
    expect(wrapper.html()).not.toContain(SHIFTS_HREF)
  })

  it('TEAM-SB-SFT-004: SYSTEM_ADMIN でもゲート OFF なら出ない', async () => {
    roleName.value = 'SYSTEM_ADMIN'
    setFlags({ [GATE]: false })
    const wrapper = await mountSidebar()
    expect(wrapper.html()).not.toContain(SHIFTS_HREF)
    expect(wrapper.html()).not.toContain(SHIFT_SETTINGS_HREF)
  })

  it('TEAM-SB-SFT-005: ADMIN にはゲート ON ならシフト設定のリンクが出る', async () => {
    roleName.value = 'ADMIN'
    const wrapper = await mountSidebar()
    expect(wrapper.html()).toContain(SHIFT_SETTINGS_HREF)
  })

  it('TEAM-SB-SFT-006: ADMIN でもゲート OFF ならシフト設定のリンクは出ない', async () => {
    roleName.value = 'ADMIN'
    setFlags({ [GATE]: false })
    const wrapper = await mountSidebar()
    expect(wrapper.html()).not.toContain(SHIFT_SETTINGS_HREF)
    expect(wrapper.html()).not.toContain(SHIFTS_HREF)
  })

  it('TEAM-SB-SFT-007: ゲート OFF でもゲート対象外の項目（スケジュール）は出る', async () => {
    setFlags({ [GATE]: false })
    const wrapper = await mountSidebar()
    expect(wrapper.html()).toContain(SCHEDULE_HREF)
  })
})
