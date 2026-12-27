/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 失効した要求は、新しい通信を始めない。`await` の後で次の GET を始める前に、
 * 世代・要求番号を確かめる（`composables/useGenerationActivity` の `liveRequest`）。
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { defineComponent, h, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamMemberPermissionGroupsDialog from '~/components/team/TeamMemberPermissionGroupsDialog.vue'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import {
  groupListScopes,
  resetViewWriteLocks,
  useViewWriteOperations,
  viewTargetKeys,
} from '~/composables/useViewWriteOperations'
import { primeStubs } from '../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn(), affiliation: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useMyAffiliationLookup', () => () => ({ findMyAffiliation: boundary.affiliation }))
vi.mock('~/composables/useAdminScopeGuard', async (importOriginal) => {
  const actual = await importOriginal<typeof import('~/composables/useAdminScopeGuard')>()
  return { ...actual, useAdminScopeGuard: () => ({ ready: ref(true) }) }
})

async function settle() {
  for (let i = 0; i < 6; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
function deferred() {
  let release!: () => void
  const promise = new Promise<void>((resolve) => { release = resolve })
  return { promise, release }
}
const urls = () => boundary.api.mock.calls
  .filter(call => ((call[1] as { method?: string } | undefined)?.method ?? 'GET') === 'GET')
  .map(call => call[0] as string)

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  server.assignments = { 42: [] }
  resetViewWriteLocks()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  boundary.affiliation.mockReset().mockImplementation(async () => ({ slug: 'team-a', role: 'ADMIN' }))
  useFeatureFlagStore().closureState = 'unknown'
  useScopeStore().setTeamScope(7, 'チームA')
})

/** 失効のさせ方。 */
const LEAVE = ['閉じる', '別の相手', '別のスコープ', '破棄'] as const

describe('割当ダイアログ: 失効した読み込みは、旧対象への GET を始めない', () => {
  const member = { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [] }
  async function leave(w: Awaited<ReturnType<typeof mountDialog>>, how: typeof LEAVE[number]) {
    if (how === '閉じる') await w.setProps({ visible: false })
    else if (how === '別の相手') await w.setProps({ member: { ...member, userId: 43, roleName: 'DEPUTY_ADMIN' } })
    else if (how === '別のスコープ') await w.setProps({ teamSlug: 'team-2', scopeId: 8 })
    else w.unmount()
    await settle()
  }
  function mountDialog() {
    return mountSuspended(TeamMemberPermissionGroupsDialog, {
      // 親の行のロールが一覧と違うので、読み込みは対象の行（メンバー一覧）まで取る。
      props: { visible: true, scopeType: 'team' as const, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member: { ...member, roleName: 'DEPUTY_ADMIN' } },
      global: { stubs: primeStubs },
    })
  }
  const oldTarget = () => urls().filter(url => url.includes('/teams/team-1/'))

  it.each(LEAVE)('同じスコープの書き込みの完了待ち → %s', async (how) => {
    const write = deferred()
    let writes!: ReturnType<typeof useViewWriteOperations>
    await mountSuspended(defineComponent({
      setup() {
        writes = useViewWriteOperations({
          reloading: () => false,
          reloadSince: async () => 'applied',
          scope: () => ({ type: 'team', id: 7 }),
          reloadOnSuccess: true,
          listScopes: () => groupListScopes('team', 7, 'team-1'),
        })
        return () => h('div')
      },
    }))
    void writes.run({
      target: viewTargetKeys.groupCreate({ type: 'team', id: 7 }),
      hold: 'write',
      effect: { kind: 'groupCreate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } },
      sendable: () => 'create',
      write: () => write.promise,
      onSuccess: () => {},
      onFailure: () => {},
    })
    const w = await mountDialog()
    await settle()
    expect(oldTarget()).toEqual([])
    await leave(w, how)
    boundary.api.mockClear()
    write.release()
    await settle()
    // 別の相手は、同じスコープの今の読み込みが一覧とメンバーを 1 回ずつ取る。
    if (how === '別の相手') {
      expect(oldTarget().filter(url => url.endsWith('/permission-groups'))).toHaveLength(1)
      expect(oldTarget().filter(url => url.includes('/members'))).toHaveLength(1)
    }
    else expect(oldTarget()).toEqual([])
  })

  it.each(LEAVE)('グループ一覧の応答待ち → %s', async (how) => {
    const list = deferred()
    server.holdGroups = list.promise
    const w = await mountDialog()
    await settle()
    await leave(w, how)
    boundary.api.mockClear()
    list.release()
    await settle()
    expect(oldTarget()).toEqual([])
  })
})

describe('管理画面: 所属の応答待ちで切り替えたら、旧スコープの操作可否を取らない', () => {
  it.each(['別のスコープ', '破棄'] as const)('%s', async (how) => {
    const affiliation = deferred()
    boundary.affiliation.mockImplementationOnce(async () => {
      await affiliation.promise
      return { slug: 'team-old', role: 'ADMIN' }
    })
    const w = await mountSuspended(AdminPermissionGroupsPage, { global: { stubs: { ...primeStubs, NuxtLink: true, PageHeader: true } } })
    await settle()
    if (how === '別のスコープ') useScopeStore().setTeamScope(8, 'チームB')
    else w.unmount()
    await settle()
    affiliation.release()
    await settle()
    expect(urls().filter(url => url.includes('/team-old/'))).toEqual([])
  })
})

describe('送る前の照合: 始まる前に失効したら、照合の通信を始めない', () => {
  it('run の直後に invalidate したら verify を呼ばない', async () => {
    let writes!: ReturnType<typeof useViewWriteOperations>
    await mountSuspended(defineComponent({
      setup() {
        writes = useViewWriteOperations({ reloading: () => false, reloadSince: async () => 'applied', scope: () => ({ type: 'team', id: 7 }), reloadOnSuccess: true })
        return () => h('div')
      },
    }))
    const verify = vi.fn(async () => {})
    const done = writes.run({
      target: viewTargetKeys.group({ type: 'team', id: 7 }, 1),
      hold: 'refetch',
      effect: { kind: 'groupCreate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } },
      sendable: () => 'target',
      verify,
      write: async () => {},
      onSuccess: () => {},
      onFailure: () => {},
    })
    writes.invalidate()
    await done
    await settle()
    expect(verify).not.toHaveBeenCalled()
  })
})

/*
 * 静的検査: 権限グループの画面で 2 回以上 `await` する関数は、すべての `await` を失効確認付き（`live(`）にするか、
 * 下の一覧に理由を書く。足した連鎖の確認漏れはここで落ちる。
 */
/** ファイル → 関数名 → `live` を使わなくてよい理由。 */
const FILES: Record<string, Record<string, string>> = {
  'app/components/team/TeamMemberPermissionGroupsDialog.vue': {
    fetchGroups: '取得は fetchConsistent・fetchLatest が失効を確かめ、読み直しの前に要求番号を確かめる',
    applyGroupList: '先の await は通信せず読み込みの完了を待つ。失効した読み込みは applied を返さない',
    save: '書き込みは run、照合の取得は並列で連鎖しない',
  },
  'app/components/team/TeamPermissionGroupFormDialog.vue': {
    init: 'await のたびに要求番号を確かめる',
    save: '書き込みは run、照合の取得は 1 本',
  },
  'app/pages/admin/permission-groups.vue': {
    syncAssignGroup: '取得は fetchLatest に失効の条件を渡す 1 本',
    resolveGroup: '取得は fetchLatest に失効の条件を渡す 1 本',
    withResolvedGroup: '取り直しが失効（LAPSED）なら操作へ進まない',
  },
  'app/composables/usePermissionGroupList.ts': {
    fetchGroupsWithGrant: '一覧と操作可否は並列で連鎖しない',
  },
}

describe('静的検査: 失効確認のない連鎖', () => {
  it.each(Object.keys(FILES))('%s', (file) => {
    const lines = readFileSync(resolve(process.cwd(), file), 'utf8').split('\n')
    const unchecked: string[] = []
    lines.forEach((line, start) => {
      const found = line.match(/^(\s*)(?:export )?async function (\w+)/)
      if (!found) return
      const [, indent, fn] = found
      const end = lines.findIndex((other, at) => at > start && other === `${indent}}`)
      expect(end, fn).toBeGreaterThan(start)
      const awaits = lines.slice(start + 1, end)
        .filter(body => !/^\s*(\/\/|\/?\*)/.test(body))
        .flatMap(body => body.match(/\bawait\s+[\w.]+/g) ?? [])
      if (awaits.length < 2 || fn! in FILES[file]!) return
      if (awaits.some(a => !/^await\s+live$/.test(a))) unchecked.push(fn!)
    })
    expect(unchecked).toEqual([])
  })
})
