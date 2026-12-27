/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 進行中・無効化の状態は、現在の対象の操作にだけ紐付ける。対象を切り替えた後は、
 * 前の対象の通信が遅れても・失敗しても、新しい対象の保存を止めない。
 */
import { defineComponent, h } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamMemberPermissionGroupsDialog from '~/components/team/TeamMemberPermissionGroupsDialog.vue'
import TeamPermissionGroupFormDialog from '~/components/team/TeamPermissionGroupFormDialog.vue'
import { primeStubs } from '../organization/member-teams/stubs'
import { createPermissionGroupServer } from '../../helpers/permissionGroupServer'
import { groupListScopes, resetViewWriteLocks, useViewWriteOperations, viewTargetKeys } from '~/composables/useViewWriteOperations'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))

async function settle() {
  for (let i = 0; i < 6; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}

/** 別の画面で、同じ一覧を変える書き込みをする（開いているダイアログが一覧を取り直す）。 */
let otherWrite: () => Promise<void>
async function mountOtherScreen() {
  const scope = { type: 'team', id: 7 } as const
  await mountSuspended(defineComponent({
    setup() {
      const writes = useViewWriteOperations({
        reloading: () => false, reloadSince: async () => 'applied', scope: () => scope,
        listScopes: () => groupListScopes('team', 7),
      })
      otherWrite = () => writes.run({
        target: viewTargetKeys.groupCreate(scope), hold: 'write', effect: { kind: 'groupCreate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } }, sendable: () => 'target',
        write: async () => {}, onSuccess: () => {}, onFailure: () => {},
      })
      return () => h('div')
    },
  }))
}

const member = (userId: number) => ({ userId, displayName: `利用者${userId}`, roleName: 'MEMBER', permissionGroups: [] })
async function mountMemberDialog() {
  const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
    props: { visible: true, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member: member(42) },
    global: { stubs: primeStubs },
  })
  await settle()
  return w
}
type Dialog = Awaited<ReturnType<typeof mountMemberDialog>>
const disabled = (w: Dialog, testid: string) => (w.find(`[data-testid="${testid}"]`).element as HTMLButtonElement).disabled
async function tick(w: Dialog) {
  await w.find('[data-testid="pg-check-3"]').setValue(true)
}

/** 前の対象の通信。応答を保留にしてから始める。 */
function held() {
  let answer!: () => void
  let fail!: () => void
  const promise = new Promise<void>((resolve, reject) => {
    answer = resolve
    fail = () => reject(Object.assign(new Error('fetch failed'), { name: 'FetchError' }))
  })
  // 待つ側がいない失敗を未処理扱いにしない（失敗は偽の BE を通して画面に届く）。
  promise.catch((error: unknown) => error)
  return { promise, answer, fail }
}
const communications = {
  'グループ一覧の再取得': async (_: Dialog, hold: Promise<void>) => {
    server.holdGroups = hold
    await otherWrite()
  },
  '保存前の照合': async (w: Dialog, hold: Promise<void>) => {
    await tick(w)
    server.holdGroups = hold
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
  },
}
const switches = {
  '閉じて別の人を開く': async (w: Dialog) => {
    await w.setProps({ visible: false })
    await settle()
    await w.setProps({ visible: true, member: member(43) })
  },
  '開いたまま切り替える': async (w: Dialog) => {
    await w.setProps({ member: member(43) })
  },
  '閉じて同じ人を開き直す': async (w: Dialog) => {
    await w.setProps({ visible: false })
    await settle()
    await w.setProps({ visible: true })
  },
}
const outcomes = ['成功', '失敗', '遅延'] as const
const cases = Object.keys(communications).flatMap(communication =>
  Object.keys(switches).flatMap(change => outcomes.map(outcome => [communication, change, outcome] as const)))

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  server.assignments = { 42: [], 43: [] }
  resetViewWriteLocks()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
})

describe('割当ダイアログ: 対象の切り替え × 前の対象の通信', () => {
  it.each(cases)('%s × %s × %s: 新しい対象は保存できる', async (communication, change, outcome) => {
    await mountOtherScreen()
    const w = await mountMemberDialog()
    const old = held()
    await communications[communication as keyof typeof communications](w, old.promise)
    await settle()
    await switches[change as keyof typeof switches](w)
    await settle()
    if (outcome === '成功') old.answer()
    if (outcome === '失敗') old.fail()
    await settle()
    await tick(w)
    expect(disabled(w, 'pg-assign-submit')).toBe(false)
    expect(disabled(w, 'pg-assign-cancel')).toBe(false)
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    const userId = change === '閉じて同じ人を開き直す' ? 42 : 43
    expect(server.writes.map(write => write.url)).toEqual([`/api/v1/teams/team-1/members/${userId}/permission-groups`])
  })

  it('同じ対象の一覧を取り直している間は、保存できない', async () => {
    await mountOtherScreen()
    const w = await mountMemberDialog()
    await tick(w)
    const old = held()
    server.holdGroups = old.promise
    await otherWrite()
    await settle()
    expect(disabled(w, 'pg-assign-submit')).toBe(true)
    old.answer()
    await settle()
    expect(disabled(w, 'pg-assign-submit')).toBe(false)
  })

  it('送った書き込み(取得ではない)の応答待ちは、終わるまで次を送らず、終われば新しい対象を保存できる', async () => {
    const w = await mountMemberDialog()
    await tick(w)
    const old = held()
    server.holdWrite = old.promise
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    await w.setProps({ member: member(43) })
    await settle()
    // 保存状態を解くのは書き込みの完了だけ（既存の規則）。
    expect(disabled(w, 'pg-assign-cancel')).toBe(true)
    expect(disabled(w, 'pg-assign-submit')).toBe(true)
    old.answer()
    await settle()
    await tick(w)
    expect(disabled(w, 'pg-assign-cancel')).toBe(false)
    expect(disabled(w, 'pg-assign-submit')).toBe(false)
  })
})

describe('作成・編集ダイアログ: 対象の切り替え × 前の対象の保存前の照合', () => {
  it.each(outcomes)('%s: 新しい対象は保存できる', async (outcome) => {
    const group = (id: number) => ({ ...server.stored.find(g => g.id === id)!, createdAt: '2026-01-01T00:00:00' })
    const w = await mountSuspended(TeamPermissionGroupFormDialog, {
      props: { visible: true, teamSlug: 'team-1', teamId: 7, group: group(3), canGrantAdminOnly: true },
      global: { stubs: primeStubs },
    })
    await settle()
    const old = held()
    server.holdGroups = old.promise
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await w.setProps({ group: group(1) })
    await settle()
    if (outcome === '成功') old.answer()
    if (outcome === '失敗') old.fail()
    await settle()
    const submit = w.find('[data-testid="pf-submit"]').element as HTMLButtonElement
    expect(submit.disabled).toBe(false)
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(server.writes.map(write => write.url)).toEqual(['/api/v1/teams/team-1/permission-groups/1'])
  })
})

/** 保存前の照合の GET が返らないまま開閉が切り替わっても、保存中のままにしない。 */
describe('保存前の照合中の開閉の切り替え × 返らない照合', () => {
  async function switchToClosed() {
    server.view = 'CLOSED'
    useFeatureFlagStore().closureState = 'closed'
    await settle()
  }

  it.each(outcomes)('割当ダイアログ × 古い照合が%s: すぐ閉じられて保存し直せ、後の応答は何も変えない', async (outcome) => {
    const w = await mountMemberDialog()
    await tick(w)
    const old = held()
    server.holdGroups = old.promise
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    await switchToClosed()
    expect(disabled(w, 'pg-assign-cancel')).toBe(false)
    if (!(w.find('[data-testid="pg-check-3"]').element as HTMLInputElement).checked) await tick(w)
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect(server.writes).toHaveLength(1)
    const shown = w.text()
    if (outcome === '成功') old.answer()
    if (outcome === '失敗') old.fail()
    await settle()
    expect(server.writes).toHaveLength(1)
    expect(w.text()).toBe(shown)
  })

  it.each(outcomes)('作成・編集ダイアログ × 古い照合が%s: すぐ閉じられて保存し直せ、後の応答は何も変えない', async (outcome) => {
    const group = () => ({ ...server.stored[2]!, createdAt: '2026-01-01T00:00:00' })
    const w = await mountSuspended(TeamPermissionGroupFormDialog, {
      props: { visible: true, teamSlug: 'team-1', teamId: 7, group: group(), groupsView: 'OPEN', generation: 1, canGrantAdminOnly: true },
      global: { stubs: primeStubs },
    })
    await settle()
    const old = held()
    server.holdGroups = old.promise
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    await switchToClosed()
    // 画面と同じく、親が一覧を取り直す。
    await w.setProps({ groupsReloading: true })
    await w.setProps({ group: group(), groupsView: 'CLOSED', generation: 2, groupsReloading: false })
    await settle()
    const button = (testid: string) => w.find(`[data-testid="${testid}"]`).element as HTMLButtonElement
    expect(button('pf-cancel').disabled).toBe(false)
    expect(button('pf-submit').disabled).toBe(false)
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(server.writes).toHaveLength(1)
    const shown = w.text()
    if (outcome === '成功') old.answer()
    if (outcome === '失敗') old.fail()
    await settle()
    expect(server.writes).toHaveLength(1)
    expect(w.text()).toBe(shown)
  })
})
