/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 401 の後の認証更新に失敗した書き込みは再送されず、サーバーは処理していない。
 * 確定した拒否と同じく、取り直さずに入力を保つ。
 */
import { computed } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamPermissionGroupsPage from '~/pages/teams/[slug]/permission-groups.vue'
import TeamMemberPermissionGroupsDialog from '~/components/team/TeamMemberPermissionGroupsDialog.vue'
import { resetViewWriteLocks, viewWriteRegistrySizes } from '~/composables/useViewWriteOperations'
import { primeStubs } from '../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-1' }, query: {}, path: '/teams/team-1/permission-groups' }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
vi.mock('~/composables/useTeamShellContext', () => ({
  useTeamShellContext: () => ({
    canViewPermissionGroups: computed(() => true),
    canManagePermissionGroups: computed(() => true),
    canGrantAdminOnlyPermissions: computed(() => true),
    displayName: computed(() => 'チームA'),
    team: computed(() => ({ numericId: 7 })),
  }),
}))

async function settle() {
  for (let i = 0; i < 6; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
/** 次の書き込みを `message` で失敗させ、以後の取得も失敗させる。 */
let writeAttempts = 0
function failWrites(message: string) {
  boundary.api.mockImplementation(async (url: string, o) => {
    if ((o?.method ?? 'GET') === 'GET') return server.api(url, o)
    writeAttempts++
    server.failGroups = true
    server.failMembers = true
    throw new Error(message)
  })
}

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  writeAttempts = 0
  resetViewWriteLocks()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
})

const stubs = { ...primeStubs, NuxtLink: true, PageHeader: true }

describe.each(['token_refresh_transient', 'token_refresh_failed', 'not_authenticated'])('書き込みが %s で終わる', (message) => {
  it('グループの編集: 取り直さず、入力を保って保存し直せる', async () => {
    const w = await mountSuspended(TeamPermissionGroupsPage, { global: { stubs } })
    await settle()
    await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    await w.find('[data-testid="pf-name"]').setValue('改名後')
    failWrites(message)
    const before = server.gets.groups
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(writeAttempts).toBe(1)
    // 送る直前の照合の 1 回だけ。
    expect(server.gets.groups - before).toBe(1)
    expect((w.find('[data-testid="pf-name"]').element as HTMLInputElement).value).toBe('改名後')
    expect(viewWriteRegistrySizes().locks).toBe(0)
  })

  it('メンバーの割当: 取り直さず、選択を保つ', async () => {
    server.assignments = { 42: [] }
    const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
      props: {
        visible: true, scopeType: 'team' as const, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true,
        member: { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [] },
      },
      global: { stubs: primeStubs },
    })
    await settle()
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    failWrites(message)
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect(writeAttempts).toBe(1)
    expect(w.find('[data-testid="pg-assign-error"]').exists()).toBe(true)
    expect((w.find('[data-testid="pg-check-3"]').element as HTMLInputElement).checked).toBe(true)
  })
})

describe('割当ダイアログの読み込み: 親の行が変わって捨てた取得', () => {
  it('ロックを解除しない', async () => {
    server.assignments = { 42: [] }
    const member = { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [] }
    const props = { visible: true, scopeType: 'team' as const, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member }
    const first = await mountSuspended(TeamMemberPermissionGroupsDialog, { props, global: { stubs: primeStubs } })
    await settle()
    await first.find('[data-testid="pg-check-3"]').setValue(true)
    await first.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    first.unmount()
    expect(viewWriteRegistrySizes().locks).toBe(1)

    let release!: () => void
    server.holdMembers = new Promise<void>((resolve) => { release = resolve })
    const w = await mountSuspended(TeamMemberPermissionGroupsDialog, { props, global: { stubs: primeStubs } })
    await settle()
    await w.setProps({ member: { ...member } })
    server.failGroups = true
    release()
    await settle()
    expect(w.find('[data-testid="pg-load-error"]').exists()).toBe(true)
    expect(viewWriteRegistrySizes().locks).toBe(1)
  })
})
