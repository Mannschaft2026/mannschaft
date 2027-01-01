/**
 * S11b（陣 A4-7 T8a。CMP-261217-2355）: チームの権限グループ画面（一覧＋作成・編集ダイアログ。通信は実物の composable）。
 * 表示版を保持して保存に添え、食い違い・409・400・403・開閉の変化で取り直して選択を初期化する。
 */
import { computed } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamPermissionGroupsPage from '~/pages/teams/[slug]/permission-groups.vue'
import { primeStubs } from '../../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), warn: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: boundary.warn, info: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-1' }, query: {}, path: '/teams/team-1/permission-groups' }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
vi.mock('~/composables/useTeamShellContext', () => ({
  useTeamShellContext: () => ({
    canViewPermissionGroups: computed(() => true),
    canManagePermissionGroups: computed(() => true),
    canGrantAdminOnlyPermissions: computed(() => true),
    displayName: computed(() => 'チームA'),
    team: computed(() => ({ numericId: 77 })),
  }),
}))

const stubs = { ...primeStubs, NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' }, PageHeader: true }

async function settle() {
  for (let i = 0; i < 6; i++) await flushPromises()
}
async function mountPage() {
  const w = await mountSuspended(TeamPermissionGroupsPage, { global: { stubs } })
  await settle()
  return w
}
type Page = Awaited<ReturnType<typeof mountPage>>
async function openEdit(w: Page, id: number) {
  await w.find(`[data-testid="group-edit-${id}"]`).trigger('click')
  await settle()
}
const checkbox = (w: Page, id: number) => w.find(`[data-testid="pf-perm-${id}"]`)
const isChecked = (w: Page, id: number) => (checkbox(w, id).element as HTMLInputElement).checked
const submit = (w: Page) => w.find('[data-testid="pf-submit"]')
const canSubmit = (w: Page) => submit(w).exists() && !(submit(w).element as HTMLButtonElement).disabled

beforeAll(async () => {
  server.reset()
  boundary.api.mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockImplementation(async () => server.flags())
  ;(await mountSuspended(TeamPermissionGroupsPage, { global: { stubs } })).unmount()
})

beforeEach(() => {
  server.reset()
  boundary.warn.mockReset()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
})

describe('チームの権限グループ画面の表示版（S11b）', () => {
  it.each(['CLOSED', 'OPEN'] as const)('%s: 作成・更新は取得時の表示版を添える', async (view) => {
    server.view = view
    const w = await mountPage()
    await openEdit(w, 3)
    await submit(w).trigger('click')
    await settle()
    expect(server.writes).toHaveLength(1)
    expect(server.writes[0]!.method).toBe('PATCH')
    expect(server.writes[0]!.headers).toEqual({ 'X-Extended-Scope-View': view })

    await w.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    await w.find('[data-testid="pf-name"]').setValue('新規')
    await checkbox(w, 2).setValue(true)
    await submit(w).trigger('click')
    await settle()
    expect(server.writes[1]!.method).toBe('POST')
    expect(server.writes[1]!.headers).toEqual({ 'X-Extended-Scope-View': view })
  })

  it('閉鎖中の範囲外を含むグループは、制限の注記を出し対象ロールを変えられない', async () => {
    const w = await mountPage()
    expect(w.find('[data-testid="group-restricted-1"]').exists()).toBe(true)
    expect(w.find('[data-testid="group-restricted-3"]').exists()).toBe(false)
    await openEdit(w, 1)
    expect(w.find('[data-testid="pf-extended-scope-restricted"]').exists()).toBe(true)
    expect((w.find('[data-testid="pf-target-role"]').element as HTMLSelectElement).disabled).toBe(true)
  })

  it('絞り込み前: 範囲外だけのグループは、既存の ID を復元して保存できる', async () => {
    const w = await mountPage()
    await openEdit(w, 2)
    expect(isChecked(w, 5)).toBe(true)
    expect(canSubmit(w)).toBe(true)
    await submit(w).trigger('click')
    await settle()
    expect((server.writes[0]!.body as { permissionIds: number[] }).permissionIds).toEqual([5])
  })

  it('絞り込み後: 範囲外だけのグループは選べる権限が 0 件で、保存できない', async () => {
    server.namesHidden = true
    const w = await mountPage()
    await openEdit(w, 2)
    expect(checkbox(w, 5).exists()).toBe(false)
    expect(canSubmit(w)).toBe(false)
    expect(server.writes).toHaveLength(0)
  })

  it('絞り込み後: 混在グループは範囲内の ID だけで保存でき、範囲外の権限は BE の合成で残る', async () => {
    server.namesHidden = true
    const w = await mountPage()
    await openEdit(w, 1)
    await submit(w).trigger('click')
    await settle()
    expect((server.writes[0]!.body as { permissionIds: number[] }).permissionIds).toEqual([2])
    expect(server.writes[0]!.headers).toEqual({ 'X-Extended-Scope-View': 'CLOSED' })
    expect(server.stored.find(g => g.id === 1)!.permissions).toContain('MANAGE_FILES')
  })

  it('一覧とカタログの表示版が食い違えば両方を取り直し、揃えば保存できる', async () => {
    const w = await mountPage()
    server.view = 'OPEN'
    await openEdit(w, 3)
    expect(server.gets.groups).toBe(2)
    expect(server.gets.catalog).toBeGreaterThanOrEqual(2)
    expect(w.find('[data-testid="pf-load-error"]').exists()).toBe(false)
    await submit(w).trigger('click')
    await settle()
    expect(server.writes[0]!.headers).toEqual({ 'X-Extended-Scope-View': 'OPEN' })
  })

  it('取り直しても食い違えば、エラー区画にして保存させない（取り直しは 1 回）', async () => {
    server.catalogView = 'OPEN'
    const w = await mountPage()
    await openEdit(w, 3)
    expect(w.find('[data-testid="pf-load-error"]').exists()).toBe(true)
    expect(submit(w).exists()).toBe(false)
    expect(server.gets.groups).toBe(2)
  })

  it.each([[409, 'FEATURE_GATE_002'], [400, 'FEATURE_GATE_003'], [403, 'FEATURE_GATE_001']] as const)(
    '保存が %i %s なら、両方を取り直して選択を初期化する', async (status, code) => {
      const w = await mountPage()
      await openEdit(w, 3)
      await checkbox(w, 4).setValue(true)
      const before = { ...server.gets }
      server.rejectOnce = [status, code]
      await submit(w).trigger('click')
      await settle()
      expect(server.writes).toHaveLength(0)
      expect(boundary.warn).toHaveBeenCalledTimes(1)
      expect(server.gets.groups).toBeGreaterThan(before.groups)
      expect(server.gets.catalog).toBeGreaterThan(before.catalog)
      expect(isChecked(w, 2)).toBe(true)
      expect(isChecked(w, 4)).toBe(false)
      expect(w.find('[data-testid="pf-error"]').exists()).toBe(false)
    })

  it('取り直しに失敗したら、ダイアログを閉じて一覧をエラーにする（古い内容を操作させない）', async () => {
    const w = await mountPage()
    await openEdit(w, 3)
    server.rejectOnce = [409, 'FEATURE_GATE_002']
    server.failGroupsAfterWrite = true
    await submit(w).trigger('click')
    await settle()
    expect(submit(w).exists()).toBe(false)
    expect(w.find('[data-testid="pf-name"]').exists()).toBe(false)
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="group-edit-3"]').exists()).toBe(false)
  })

  it('開放で取得した後に閉鎖を知ったら、取り直して範囲外を含むグループを制限する（開いているダイアログも）', async () => {
    server.view = 'OPEN'
    const w = await mountPage()
    await openEdit(w, 1)
    expect(w.find('[data-testid="pf-extended-scope-restricted"]').exists()).toBe(false)
    server.view = 'CLOSED'
    await useFeatureFlagStore().refreshClosureState()
    await settle()
    expect(w.find('[data-testid="pf-extended-scope-restricted"]').exists()).toBe(true)
    expect(w.find('[data-testid="group-restricted-1"]').exists()).toBe(true)
  })

  it('取得の途中で閉鎖になった古い開放の応答は、表示せずに取り直す', async () => {
    server.view = 'OPEN'
    useFeatureFlagStore().closureState = 'open'
    let release!: () => void
    server.holdGroups = new Promise<void>(resolve => { release = resolve })
    const w = await mountPage()
    server.view = 'CLOSED'
    await useFeatureFlagStore().refreshClosureState()
    release()
    await settle()
    expect(w.find('[data-testid="group-restricted-1"]').exists()).toBe(true)
  })

  it('取得の途中で開閉の取り直しに失敗した（状態が不明になった）古い開放の応答も、取り直す', async () => {
    server.view = 'OPEN'
    useFeatureFlagStore().closureState = 'open'
    let release!: () => void
    server.holdGroups = new Promise<void>(resolve => { release = resolve })
    const w = await mountPage()
    server.view = 'CLOSED'
    server.failFlags = true
    await expect(useFeatureFlagStore().refreshClosureState()).rejects.toThrow()
    release()
    await settle()
    expect(w.find('[data-testid="group-restricted-1"]').exists()).toBe(true)
  })

  it('公開フラグは閉鎖なのに応答が開放のままなら、表示せずエラーにする', async () => {
    server.view = 'OPEN'
    boundary.flags.mockImplementation(async () => [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: false }])
    const w = await mountPage()
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="group-edit-1"]').exists()).toBe(false)
  })

  async function openCreate(w: Page) {
    await w.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
  }

  it('閉鎖中は、範囲外の権限をすべて新規に選べない（ファイル以外も）', async () => {
    const w = await mountPage()
    await openCreate(w)
    expect(checkbox(w, 2).exists()).toBe(true)
    for (const id of [5, 6, 7]) expect(checkbox(w, id).exists()).toBe(false)
  })

  it('開放中は範囲外の権限も選べる', async () => {
    server.view = 'OPEN'
    const w = await mountPage()
    await openCreate(w)
    for (const id of [5, 6, 7]) expect(checkbox(w, id).exists()).toBe(true)
  })

  it('開閉が確認できないときは、応答が開放でも範囲外を新規に選べない', async () => {
    server.view = 'OPEN'
    server.failFlags = true
    const w = await mountPage()
    await openCreate(w)
    expect(checkbox(w, 2).exists()).toBe(true)
    for (const id of [5, 6, 7]) expect(checkbox(w, id).exists()).toBe(false)
  })

  it('閉鎖中の編集は、保持している範囲外だけを外せない形で残して送る', async () => {
    const w = await mountPage()
    await openEdit(w, 1)
    expect(isChecked(w, 5)).toBe(true)
    expect((checkbox(w, 5).element as HTMLInputElement).disabled).toBe(true)
    for (const id of [6, 7]) expect(checkbox(w, id).exists()).toBe(false)
    await submit(w).trigger('click')
    await settle()
    expect((server.writes[0]!.body as { permissionIds: number[] }).permissionIds).toEqual([2, 5])
  })

  it('取得の途中で開放になった古い閉鎖の応答は、表示せずに取り直す', async () => {
    useFeatureFlagStore().closureState = 'closed'
    let release!: () => void
    server.holdGroups = new Promise<void>(resolve => { release = resolve })
    const w = await mountPage()
    server.view = 'OPEN'
    await useFeatureFlagStore().refreshClosureState()
    release()
    await settle()
    expect(server.gets.groups).toBe(2)
    expect(w.find('[data-testid="group-edit-1"]').exists()).toBe(true)
    expect(w.find('[data-testid="group-restricted-1"]').exists()).toBe(false)
  })

  it('公開フラグは開放なのに応答が閉鎖のままなら、表示せずエラーにする', async () => {
    boundary.flags.mockImplementation(async () => [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true }])
    useFeatureFlagStore().closureState = 'open'
    const w = await mountPage()
    expect(w.find('[data-testid="permission-groups-load-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="group-edit-1"]').exists()).toBe(false)
  })
})
