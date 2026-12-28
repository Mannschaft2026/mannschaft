/** S11b（陣 A4-7 T8a。CMP-261217-2355）: メンバーの権限グループ割当ダイアログの制限と表示版（通信は実物の composable）。 */
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamMemberPermissionGroupsDialog from '~/components/team/TeamMemberPermissionGroupsDialog.vue'
import { primeStubs } from '../organization/member-teams/stubs'
import { createPermissionGroupServer } from '../../helpers/permissionGroupServer'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), warn: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: boundary.warn, info: vi.fn() }))

async function settle() {
  for (let i = 0; i < 6; i++) await flushPromises()
}
async function mountDialog(current: number[] = [], props: Record<string, unknown> = {}) {
  server.assignments = { 42: current }
  const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
    props: {
      visible: true, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true,
      member: { userId: 42, displayName: '山田', roleName: 'MEMBER', permissionGroups: current.map(id => ({ id, name: String(id) })) },
      ...props,
    },
    global: { stubs: primeStubs },
  })
  await settle()
  return w
}
type W = Awaited<ReturnType<typeof mountDialog>>
const input = (w: W, id: number) => w.find(`[data-testid="pg-check-${id}"]`).element as HTMLInputElement
const submit = (w: W) => w.find('[data-testid="pg-assign-submit"]')

beforeEach(() => {
  server.reset()
  resetViewWriteLocks()
  boundary.warn.mockReset()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
})

describe('TeamMemberPermissionGroupsDialog の表示版と制限（S11b）', () => {
  it.each([['team', '/api/v1/teams/team-1'], ['organization', '/api/v1/organizations/team-1']] as const)(
    '%s: 制限されたグループは新しく付けられず、付いているものは外せる。保存は表示版を添える', async (scopeType, base) => {
      const w = await mountDialog([1], { scopeType })
      expect(input(w, 2).disabled).toBe(true)
      expect(input(w, 3).disabled).toBe(false)
      expect(input(w, 1).disabled).toBe(false)
      expect(w.find('[data-testid="pg-restricted-2"]').exists()).toBe(true)
      await w.find('[data-testid="pg-check-1"]').setValue(false)
      // 保存前に外した「付いているグループ」は付け直せる（BE は既存の割当を残すのを許す）。
      expect(input(w, 1).disabled).toBe(false)
      await submit(w).trigger('click')
      await settle()
      expect(server.writes[0]).toMatchObject({
        url: `${base}/members/42/permission-groups`,
        method: 'PUT',
        headers: { 'X-Extended-Scope-View': 'CLOSED' },
        body: { groupIds: [] },
      })
    })

  it('開放中は制限しない', async () => {
    server.view = 'OPEN'
    const w = await mountDialog()
    expect(input(w, 2).disabled).toBe(false)
    expect(w.find('[data-testid="pg-restricted-2"]').exists()).toBe(false)
  })

  it.each([[409, 'FEATURE_GATE_002'], [400, 'FEATURE_GATE_003'], [403, 'FEATURE_GATE_001']] as const)(
    '%i %s なら取り直して選択を初期化する', async (status, code) => {
      const w = await mountDialog([1])
      await w.find('[data-testid="pg-check-3"]').setValue(true)
      server.rejectOnce = [status, code]
      await submit(w).trigger('click')
      await settle()
      expect(server.writes).toHaveLength(0)
      // 開いたとき・送る直前の照合・拒否後の取り直し。
      expect(server.gets.groups).toBe(3)
      expect(boundary.warn).toHaveBeenCalledTimes(1)
      expect(input(w, 3).checked).toBe(false)
      expect(input(w, 1).checked).toBe(true)
      expect(w.find('[data-testid="pg-assign-error"]').exists()).toBe(false)
    })

  it('取り直しに失敗したら、選択肢も保存も出さない', async () => {
    const w = await mountDialog()
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    server.rejectOnce = [409, 'FEATURE_GATE_002']
    // 送る直前の照合は成功させ、拒否後の取り直しを失敗させる。
    server.failGroupsAfterWrite = true
    await submit(w).trigger('click')
    await settle()
    expect(w.find('[data-testid="pg-load-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="pg-check-3"]').exists()).toBe(false)
    expect(submit(w).exists()).toBe(false)
  })

  it('開放で取得した後に閉鎖を知ったら、取り直して選択を初期化し制限する', async () => {
    server.view = 'OPEN'
    const w = await mountDialog()
    await w.find('[data-testid="pg-check-2"]').setValue(true)
    server.view = 'CLOSED'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
    expect(input(w, 2).checked).toBe(false)
    expect(input(w, 2).disabled).toBe(true)
  })

  it('取得の途中で開放になった古い閉鎖の応答は、表示せずに取り直す', async () => {
    useFeatureFlagStore().closureState = 'closed'
    let release!: () => void
    server.holdGroups = new Promise<void>(resolve => { release = resolve })
    const w = await mountDialog()
    server.view = 'OPEN'
    await useFeatureFlagStore().refreshClosureState()
    release()
    await settle()
    expect(server.gets.groups).toBe(2)
    expect(input(w, 2).disabled).toBe(false)
    expect(w.find('[data-testid="pg-restricted-2"]').exists()).toBe(false)
  })

  it('公開フラグは開放なのに応答が閉鎖のままなら、表示せずエラーにする', async () => {
    boundary.flags.mockImplementation(async () => [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true }])
    useFeatureFlagStore().closureState = 'open'
    const w = await mountDialog()
    expect(w.find('[data-testid="pg-load-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="pg-check-2"]').exists()).toBe(false)
  })
})
