import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref, computed } from 'vue'

/**
 * CMP-261226-1955 AC-9: チームサイドバーの「サービス履歴」導線。
 *
 * /teams/{slug}/service-records へ、モジュール service_record が有効なチームのメンバー以上に入口を出す。
 * 定義（モジュール・閉鎖・全類型）の総当たりは SidebarVisibilityMatrix.spec.ts が見る。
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

const enabledModules = ref<{ moduleSlug: string, isEnabled: boolean }[]>([])
vi.mock('~/composables/useModuleApi', () => ({
  useModuleApi: () => ({ getTeamModules: () => Promise.resolve({ data: enabledModules.value }) }),
}))
vi.mock('~/composables/useOrganizationModuleApi', () => ({
  useOrganizationModuleApi: () => ({ getOrganizationModules: () => Promise.resolve([]) }),
}))

const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default

const HREF = '/teams/my-team/service-records'

async function links() {
  const wrapper = await mountSuspended(TeamSidebar, { props: { teamId: 'my-team' } })
  await new Promise(resolve => setTimeout(resolve, 0))
  await wrapper.vm.$nextTick()
  return wrapper.findAll(`a[href="${HREF}"]`)
}

describe('TeamSidebar サービス履歴導線（AC-9）', () => {
  beforeEach(() => {
    roleName.value = 'MEMBER'
    enabledModules.value = [{ moduleSlug: 'service_record', isEnabled: true }]
  })

  it.each(['MEMBER', 'DEPUTY_ADMIN', 'ADMIN'])('%s にはリンクがちょうど1つ出る', async (role) => {
    roleName.value = role
    expect(await links()).toHaveLength(1)
  })

  it.each(['SUPPORTER', 'GUEST'])('%s には出ない', async (role) => {
    roleName.value = role
    expect(await links()).toHaveLength(0)
  })

  it.each(['MEMBER', 'ADMIN'])('モジュール service_record が無効なら %s にも出ない', async (role) => {
    roleName.value = role
    enabledModules.value = [{ moduleSlug: 'service_record', isEnabled: false }]
    expect(await links()).toHaveLength(0)
  })

  it('6言語すべてに teamSidebar.item.serviceRecords がある', () => {
    const missing = ['ja', 'en', 'zh', 'ko', 'es', 'de'].filter((locale) => {
      const json = JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/team_sidebar.json`), 'utf-8'))
      return !json.teamSidebar?.item?.serviceRecords
    })
    expect(missing).toEqual([])
  })
})
