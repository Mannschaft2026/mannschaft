/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 同意を求めるときは、対象の内容（変更後の権限と、前回の内容との差分）をその場で
 * 見せる。照合の案内文は分類（target / groups / unknown）と 1 対 1 で対応させ、確かめられていないことを断定しない。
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

async function mountMemberDialog(current: number[] = []) {
  server.assignments = { 42: current }
  const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
    props: {
      visible: true, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true,
      member: { userId: 42, displayName: '山田', roleName: 'MEMBER', permissionGroups: current.map(id => ({ id, name: String(id) })) },
    },
    global: { stubs: primeStubs },
  })
  await settle()
  return w
}
type W = Awaited<ReturnType<typeof mountMemberDialog>>
const check = (w: W, id: number) => w.find(`[data-testid="pg-check-${id}"]`)
const submit = (w: W) => w.find('[data-testid="pg-assign-submit"]')
const text = (w: W, testid: string) => w.find(`[data-testid="${testid}"]`).exists() ? w.find(`[data-testid="${testid}"]`).text() : null
const i18n = (key: string, params: Record<string, unknown> = {}) => useNuxtApp().$i18n.t(`teamAffiliations.${key}`, params)
const label = (code: string) => i18n(`permission_names.${code}`)

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  resetViewWriteLocks()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
})

/** 同意した内容と今の内容に差が無い（今の内容は出ていて、差分は出ていない）。 */
function expectNoDiff(w: W) {
  expect(w.find('[data-testid="pg-content-current-3"]').exists()).toBe(true)
  expect(w.find('[data-testid="pg-content-added-3"]').exists()).toBe(false)
  expect(w.find('[data-testid="pg-content-removed-3"]').exists()).toBe(false)
}

describe('再確認の同意は、内容を見せてから', () => {
  it('権限だけの変更: 追加・削除と変更後の一覧を示し、同意すると送信される', async () => {
    await mountOtherScreen()
    const w = await mountMemberDialog()
    await check(w, 3).setValue(true)
    expectNoDiff(w)
    server.stored[2]!.permissions = ['MANAGE_POSTS']
    await otherWrite()
    await settle()

    expect((submit(w).element as HTMLButtonElement).disabled).toBe(true)
    expect(text(w, 'pg-content-added-3')).toContain(label('MANAGE_POSTS'))
    expect(text(w, 'pg-content-removed-3')).toContain(label('MANAGE_SCHEDULES'))
    expect(text(w, 'pg-content-current-3')).toContain(label('MANAGE_POSTS'))
    expect(text(w, 'pg-content-current-3')).not.toContain(label('MANAGE_SCHEDULES'))

    await check(w, 3).setValue(true)
    expectNoDiff(w)
    await submit(w).trigger('click')
    await settle()
    expect(server.writes.map(write => write.body)).toEqual([{ groupIds: [3] }])
  })

  it('付いたままのグループの変更も、内容を示す', async () => {
    await mountOtherScreen()
    const w = await mountMemberDialog([3])
    server.stored[2]!.permissions = ['MANAGE_SCHEDULES', 'MANAGE_POSTS']
    await otherWrite()
    await settle()
    expect(text(w, 'pg-content-added-3')).toContain(label('MANAGE_POSTS'))
    expect(w.find('[data-testid="pg-content-removed-3"]').exists()).toBe(false)
  })

  it('範囲外の権限が隠れている表示版では、隠れている旨を示す', async () => {
    await mountOtherScreen()
    server.view = 'CLOSED'
    server.namesHidden = true
    const w = await mountMemberDialog([1])
    server.stored[0]!.permissions = ['MANAGE_POSTS', 'MANAGE_FILES']
    await otherWrite()
    await settle()
    expect(text(w, 'pg-content-added-1')).toContain(label('MANAGE_POSTS'))
    expect(text(w, 'pg-content-hidden-1')).toContain(i18n('group_content.hidden'))
    expect(w.text()).not.toContain(label('MANAGE_FILES'))
  })

  it('保存直前に変わっていた場合も、読み込み直すと内容を示す', async () => {
    const w = await mountMemberDialog()
    await check(w, 3).setValue(true)
    server.stored[2]!.permissions = ['MANAGE_POSTS']
    await submit(w).trigger('click')
    await settle()
    expect(text(w, 'pg-assigned-changed')).toBe(i18n('member_menu.groups_changed_reload'))
    await w.find('[data-testid="pg-reload"]').trigger('click')
    await settle()
    expect(text(w, 'pg-content-added-3')).toContain(label('MANAGE_POSTS'))
    expect(server.writes).toHaveLength(0)
  })
})

describe('照合の案内文は分類に対応する', () => {
  it.each([
    ['target', () => { server.assignments = { 42: [1] } }, 'member_menu.assigned_changed'],
    ['groups', () => { server.stored[2]!.permissions = ['MANAGE_POSTS'] }, 'member_menu.groups_changed_reload'],
    ['unknown', () => { server.unknownAssignments = [42] }, 'member_menu.current_unknown'],
  ])('割当ダイアログ: %s', async (_, arrange, key) => {
    const w = await mountMemberDialog()
    await check(w, 3).setValue(true)
    arrange()
    await submit(w).trigger('click')
    await settle()
    expect(text(w, 'pg-assigned-changed')).toBe(i18n(key))
    expect(server.writes).toHaveLength(0)
  })

  it.each([
    ['target', () => { server.stored[2]!.permissions = ['MANAGE_POSTS'] }, 'group_form.changed_elsewhere'],
    ['unknown', () => { server.omitPermissions = true }, 'group_form.unverified_reload'],
  ])('作成・編集ダイアログ: %s', async (_, arrange, key) => {
    const w = await mountSuspended(TeamPermissionGroupFormDialog, {
      props: { visible: true, teamSlug: 'team-1', teamId: 7, group: { ...server.stored[2]! }, canGrantAdminOnly: true },
      global: { stubs: primeStubs },
    })
    await settle()
    arrange()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(text(w as unknown as W, 'pf-changed')).toContain(i18n(key))
    expect(server.writes).toHaveLength(0)
  })
})

describe('同意を記録するグループは、その内容を画面で見られる', () => {
  const PATHS = [
    ['開いた時点で付いている', [3], async () => {}],
    ['初めて選ぶ', [], async (w: W) => {
      await check(w, 3).setValue(true)
    }],
    ['外す', [3], async (w: W) => {
      await check(w, 3).setValue(false)
    }],
    ['選んで戻す', [], async (w: W) => {
      await check(w, 3).setValue(true)
      await check(w, 3).setValue(false)
    }],
  ] as const
  const VIEWS = ['全部見える', '隠れている権限がある', '権限が取れない'] as const

  // 隠れている権限を含むグループは閉鎖中の割当禁止なので、付いていないものは選べない。
  it.each(PATHS.flatMap(path => VIEWS.filter(view => view !== '隠れている権限がある' || path[1].length > 0)
    .map(view => [path[0], view, path] as const)))(
    '%s × %s', async (_, view, [, current, operate]) => {
      if (view === '隠れている権限がある') {
        server.view = 'CLOSED'
        server.namesHidden = true
        server.stored[2]!.permissions = ['MANAGE_SCHEDULES', 'MANAGE_POSTS']
        server.closedPermissions = ['MANAGE_POSTS']
      }
      if (view === '権限が取れない') server.omitPermissions = true
      const w = await mountMemberDialog([...current])
      await operate(w)
      await settle()
      expect(w.find('[data-testid="pg-content-3"]').exists()).toBe(true)
      expect(w.find('[data-testid="pg-content-unknown-3"]').exists()).toBe(view === '権限が取れない')
      expect(w.find('[data-testid="pg-content-hidden-3"]').exists()).toBe(view === '隠れている権限がある')
      if (view !== '権限が取れない') expect(text(w, 'pg-content-current-3')).toContain(label('MANAGE_SCHEDULES'))
    })

  it('付けても外してもいないグループの内容は出さない', async () => {
    const w = await mountMemberDialog([3])
    expect(w.find('[data-testid="pg-content-1"]').exists()).toBe(false)
  })
})
