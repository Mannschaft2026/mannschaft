import { beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, ref } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import TeamIndexPage from '~/pages/teams/[slug]/index.vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import type { ClosureState } from '~/constants/featureGates'

/**
 * 先行リリース A4-2 T4（CMP-261201-2347）: チームのダッシュボードの学校出欠（範囲外）は、
 * 閉鎖中・閉鎖状態が未取得のときは導線を出さず、権限 API も呼ばない。開放中は従来どおり。
 */
const loadAttendancePermissions = vi.fn()

mockNuxtImport('useAuthStore', () => () => ({ user: { id: 'self' } }))
mockNuxtImport('useScopeFeatureVisibility', () => () => ({ isVisible: () => true }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 't1' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useTeamAccessGate', () => () => ({
  state: ref('ok'),
  error: ref(null),
  load: vi.fn(),
}))
mockNuxtImport('useAttendancePermissions', () => () => ({
  ready: ref(true),
  canRecordDaily: ref(true),
  canRecordPeriod: ref(true),
  loadPermissions: loadAttendancePermissions,
}))
vi.mock('~/composables/useTeamShellContext', () => ({
  useTeamShellContext: () => ({
    team: ref({ numericId: 1, location: {} }),
    displayName: ref('T'),
    effectiveViewerRole: ref('MEMBER'),
    roleName: ref('MEMBER'),
    roleResolved: ref(true),
    roleLoadFailed: ref(false),
    adminLens: ref(false),
    isAdminOrDeputy: ref(false),
    widgetVisibilitySettings: computed(() => ({})),
  }),
}))

const stubs = { ScopeDashboard: true, ScopeNotFound: true, LoadingBounce: true, DashboardErrorState: true }

function setState(state: ClosureState) {
  const store = useFeatureFlagStore()
  store.closureState = state
  store.publicLoaded = true
  store.flags = { FEATURE_FAMILY_CARE_ENABLED: true, FEATURE_SCHOOL_ENABLED: true, FEATURE_FAMILY_ENABLED: true }
}

describe('teams/[slug]/index.vue の学校出欠', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では導線を出さず、権限 API を呼ばない', async (state) => {
    setState(state)
    const wrapper = await mountSuspended(TeamIndexPage, { global: { stubs } })
    await flushPromises()
    expect(wrapper.find('[data-testid="school-attendance-links"]').exists()).toBe(false)
    expect(loadAttendancePermissions).not.toHaveBeenCalled()
  })

  it('閉鎖が開なら従来どおり導線を出し、権限 API を呼ぶ', async () => {
    setState('open')
    const wrapper = await mountSuspended(TeamIndexPage, { global: { stubs } })
    await flushPromises()
    expect(loadAttendancePermissions).toHaveBeenCalled()
    expect(wrapper.find('[data-testid="school-attendance-daily-roll-call-link"]').exists()).toBe(true)
  })
})
