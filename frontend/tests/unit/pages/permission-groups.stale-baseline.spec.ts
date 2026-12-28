/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 保存直前の照合で前提の食い違いが見つかったら、種類で扱いを分ける。
 * (a) 割当そのものが変わった: 入力を捨てて基準を取り直す。
 * (b) グループの定義だけが変わった: 入力を持ち越し、変わった分だけを選び直してもらう。
 * (c) グループが消えた: その分だけを外して知らせ、残りは持ち越す。
 */
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamMemberPermissionGroupsDialog from '~/components/team/TeamMemberPermissionGroupsDialog.vue'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'
import { primeStubs } from '../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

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

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  resetViewWriteLocks()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
})

/** A=3（予定）が変わる側、B=1（混在）は変わらない側、C=2（範囲外だけ）。 */
const A = 3
const B = 1
const C = 2

async function mountMember(assigned: number[]) {
  server.assignments = { 42: assigned }
  const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
    props: {
      visible: true, scopeType: 'team' as const, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true,
      member: { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: assigned.map(id => ({ id, name: String(id) })) },
    },
    global: { stubs: primeStubs },
  })
  await settle()
  return w
}
type Dialog = Awaited<ReturnType<typeof mountMember>>

const box = (w: Dialog, id: number) => w.find(`[data-testid="pg-check-${id}"]`)
const checked = (w: Dialog, id: number) => (box(w, id).element as HTMLInputElement).checked
const text = (w: Dialog, testid: string) => {
  const found = w.find(`[data-testid="${testid}"]`)
  return found.exists() ? found.text() : ''
}
const puts = () => server.writes.filter(write => write.method === 'PUT')
async function click(w: Dialog, testid: string) {
  await w.find(`[data-testid="${testid}"]`).trigger('click')
  await settle()
}

const changes = {
  '(a) 割当': () => { server.assignments[42] = [...(server.assignments[42] ?? []), C] },
  '(b) 定義': () => { server.stored.find(g => g.id === A)!.permissions.push('MANAGE_POSTS') },
  '(c) 削除': () => {
    server.stored = server.stored.filter(g => g.id !== A)
    server.assignments[42] = (server.assignments[42] ?? []).filter(id => id !== A)
  },
}

/** [食い違い, 開いたときの割当, 付けるグループ, 読み直し後も選ばれている新規の選択] */
const TABLE = [
  ['(a) 割当', [], [A], []],
  ['(a) 割当', [], [A, B], []],
  ['(b) 定義', [], [A], []],
  ['(b) 定義', [], [A, B], [B]],
  ['(b) 定義', [A], [B], [B]],
  ['(c) 削除', [], [A], []],
  ['(c) 削除', [], [A, B], [B]],
  ['(c) 削除', [A], [B], [B]],
] as const

describe('保存直前の照合の食い違い × 選択', () => {
  it.each(TABLE)('%s × 割当 %j に %j を追加', async (kind, assigned, adds, kept) => {
    const w = await mountMember([...assigned])
    for (const id of adds) await box(w, id).setValue(true)
    changes[kind]()
    await click(w, 'pg-assign-submit')
    expect(puts()).toEqual([])
    expect(w.find('[data-testid="pg-assigned-changed"]').exists()).toBe(true)

    await click(w, 'pg-reload')

    for (const id of kept) expect(checked(w, id)).toBe(true)
    for (const id of adds.filter(id => !(kept as readonly number[]).includes(id))) {
      if (box(w, id).exists()) expect(checked(w, id)).toBe(false)
    }
    const touchedA = [...assigned, ...adds].includes(A as never)
    expect(text(w, 'pg-reconfirm').includes('予定')).toBe(kind === '(b) 定義' && touchedA)
    expect(text(w, 'pg-groups-removed').includes('予定')).toBe(kind === '(c) 削除' && touchedA)
  })

  it('(b) 定義: 変わった分を選び直せば、持ち越した選択と一緒に送れる', async () => {
    const w = await mountMember([])
    await box(w, A).setValue(true)
    await box(w, B).setValue(true)
    changes['(b) 定義']()
    await click(w, 'pg-assign-submit')
    await click(w, 'pg-reload')
    await box(w, A).setValue(true)
    await settle()
    await click(w, 'pg-assign-submit')
    expect(puts()).toHaveLength(1)
    expect(puts()[0]!.body).toEqual({ groupIds: [B, A] })
  })

  it('(c) 削除: 残った選択をそのまま送れる', async () => {
    const w = await mountMember([])
    await box(w, A).setValue(true)
    await box(w, B).setValue(true)
    changes['(c) 削除']()
    await click(w, 'pg-assign-submit')
    await click(w, 'pg-reload')
    await click(w, 'pg-assign-submit')
    expect(puts()).toHaveLength(1)
    expect(puts()[0]!.body).toEqual({ groupIds: [B] })
  })
})
