/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 非同期応答から得た識別子・状態は、取得を始めたときのスコープが今も同じときだけ反映する。
 */
import { effectScope, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import MemberTable from '~/components/MemberTable.vue'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'
import { isMemberRowWriting, memberRowsWrittenSince, registerMemberList, type MemberRow } from '~/composables/useMemberRowWrites'
import { primeStubs } from '../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn(), find: vi.fn(), returnStay: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useMyAffiliationLookup', () => () => ({ findMyAffiliation: boundary.find }))
mockNuxtImport('useReturnStayPlanTeamApi', () => () => ({ fetchForMembers: boundary.returnStay }))
vi.mock('~/composables/useMemberProfileApi', () => ({
  useMemberProfileApi: () => ({ listPages: vi.fn().mockResolvedValue({ data: [], meta: { totalPages: 0 } }) }),
}))
vi.mock('~/composables/useAdminScopeGuard', async (importOriginal) => {
  const actual = await importOriginal<typeof import('~/composables/useAdminScopeGuard')>()
  return { ...actual, useAdminScopeGuard: () => ({ ready: ref(true) }) }
})

const stubs = { ...primeStubs, NuxtLink: true, PageHeader: true }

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
  boundary.find.mockReset()
  boundary.returnStay.mockReset().mockResolvedValue([])
  useFeatureFlagStore().closureState = 'unknown'
  useScopeStore().setTeamScope(7, 'チームA')
})

describe('管理画面: 所属の確認の古い応答', () => {
  it('切替前のチームの slug を、切替先のメンバーの行に混ぜない', async () => {
    let answerA!: () => void
    boundary.find.mockImplementation((_type: string, id: string) => id === '7'
      ? new Promise((resolve) => { answerA = () => resolve({ slug: 'team-a', role: 'ADMIN' }) })
      : Promise.resolve({ slug: 'team-b', role: 'ADMIN' }))
    const w = await mountSuspended(AdminPermissionGroupsPage, { global: { stubs } })
    await settle()
    useScopeStore().setTeamScope(8, 'チームB')
    await settle()
    answerA()
    await settle()

    const vm = w.vm as unknown as { openAssign: (g: { id: number }) => void, assignUserId: number | null }
    vm.openAssign({ id: 3 })
    vm.assignUserId = 42
    await settle()
    // 印は、それを待つ一覧がある間だけ残る。
    const list = effectScope()
    list.run(() => registerMemberList(() => ({ scopeType: 'team', scopeIds: ['team-a', 'team-b'] }), () => 0))
    let release!: () => void
    server.holdWrite = new Promise<void>((resolve) => { release = resolve })
    await w.find('#admin-pg-assign-submit').trigger('click')
    await settle()

    const row = (id: string): MemberRow => ({ scopeType: 'team', scopeIds: [id], userId: 42 })
    expect(isMemberRowWriting(row('team-b'))).toBe(true)
    expect(isMemberRowWriting(row('team-a'))).toBe(false)

    release()
    await settle()
    expect([...memberRowsWrittenSince('team', ['team-b'], 0).userIds]).toEqual([42])
    expect([...memberRowsWrittenSince('team', ['team-a'], 0).userIds]).toEqual([])
    list.stop()
  })
})

describe('メンバー一覧: 切替前のスコープの取得の応答', () => {
  it('切替先の slug と切替前の利用者を組み合わせて、付随の取得をしない', async () => {
    server.assignments = { 42: [] }
    let release!: () => void
    server.holdMembers = new Promise<void>((resolve) => { release = resolve })
    const w = await mountSuspended(MemberTable, { props: { scopeType: 'team', scopeId: 'team-a', canChangeRole: false, canRemove: false }, global: { stubs } })
    await useFeatureFlagStore().refreshClosureState()
    await settle()
    // 切替先の取得は別の利用者を返す。
    server.assignments = { 43: [] }
    await w.setProps({ scopeId: 'team-b' })
    release()
    await settle()
    expect(boundary.returnStay).not.toHaveBeenCalledWith('team-b', [42])
  })
})
