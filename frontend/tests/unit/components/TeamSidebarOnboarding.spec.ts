import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref, computed } from 'vue'

/**
 * CMP-261224-1538: チームサイドバーの「オンボーディング」導線。
 *
 * 組織サイドバー（orgSidebar.onboarding）と同じ条件（モジュール不問・ADMIN 以上）で、
 * /teams/{slug}/onboarding への入口を出す。
 */

vi.setConfig({ testTimeout: 30000 })

mockNuxtImport('useScopeFeatureVisibility', () => () => ({
  loading: ref(false),
  ready: ref(true),
  error: ref(undefined),
  refresh: vi.fn(),
  isVisible: () => true,
}))

mockNuxtImport('useFeatureFlagStore', () => () => ({
  closureState: 'open',
  isEnabled: () => true,
}))

const roleName = ref<string | null>('ADMIN')
vi.mock('~/composables/useRoleAccess', () => ({
  useRoleAccess: () => ({
    roleName,
    isScopeAdmin: computed(() => roleName.value === 'ADMIN'),
    // クイック確認の資格（CMP-261020-1531。実体は BE の canManageConfirmable、旧 BE は isScopeAdmin か SEND_NOTIFICATION 付きの DEPUTY_ADMIN）
    canManageConfirmable: computed(() => roleName.value === 'ADMIN'),
    // 実体の useRoleAccess と同じく、スコープの ADMIN・DEPUTY_ADMIN 割当
    canManageScope: computed(() => roleName.value === 'ADMIN' || roleName.value === 'DEPUTY_ADMIN'),
    can: vi.fn(() => false),
    isAdmin: computed(() => roleName.value === 'ADMIN' || roleName.value === 'SYSTEM_ADMIN'),
    isAdminOrDeputy: computed(() => ['ADMIN', 'SYSTEM_ADMIN', 'DEPUTY_ADMIN'].includes(roleName.value ?? '')),
    loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
  }),
}))

vi.mock('~/composables/useModuleApi', () => ({
  useModuleApi: () => ({ getTeamModules: () => Promise.resolve({ data: [] }) }),
}))
vi.mock('~/composables/useOrganizationModuleApi', () => ({
  useOrganizationModuleApi: () => ({ getOrganizationModules: () => Promise.resolve([]) }),
}))

const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default

const HREF = 'href="/teams/my-team/onboarding"'

async function mountSidebar() {
  const wrapper = await mountSuspended(TeamSidebar, { props: { teamId: 'my-team' } })
  await new Promise(resolve => setTimeout(resolve, 0))
  await wrapper.vm.$nextTick()
  return wrapper
}

describe('TeamSidebar オンボーディング導線', () => {
  beforeEach(() => {
    roleName.value = 'ADMIN'
  })

  it('ADMIN にはリンクが出る', async () => {
    expect((await mountSidebar()).html()).toContain(HREF)
  })

  it.each(['DEPUTY_ADMIN', 'MEMBER', 'SUPPORTER', 'GUEST'])('%s には出ない', async (role) => {
    roleName.value = role
    expect((await mountSidebar()).html()).not.toContain(HREF)
  })

  it('6言語すべてに teamSidebar.item.onboarding がある', () => {
    for (const locale of ['ja', 'en', 'zh', 'ko', 'es', 'de']) {
      const json = JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/team_sidebar.json`), 'utf-8'))
      expect(json.teamSidebar?.item?.onboarding, locale).toBeTruthy()
    }
  })
})
