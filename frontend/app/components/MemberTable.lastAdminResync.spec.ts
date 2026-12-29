import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import MemberTable from '~/components/MemberTable.vue'
import { useAuthStore } from '~/stores/useAuthStore'

/**
 * CMP-261004-1940 AC-12: メンバー一覧で除名・ロール変更が 409 ROLE_004（最後の管理者）で断られ、続く一覧の取り直しが失敗しても、
 * 誤ったロール（断られた変更先・除名済みの体裁）を表示しない。行は確定済みのロールのまま残り、古い一覧である旨を出して操作を止める。
 *
 * 理由の表示・取り直し（R-5）は MemberTable.peerAdminOnly.spec.ts（#6396）が固定する。本 spec はその後の「取り直しの失敗」を見る。
 */

const profileMocks = vi.hoisted(() => ({ listPages: vi.fn(), getPage: vi.fn(), getMember: vi.fn(), listMembers: vi.fn() }))
vi.mock('~/composables/useMemberProfileApi', () => ({ useMemberProfileApi: () => profileMocks }))
const apiMock = vi.fn()
vi.mock('~/composables/useApi', () => ({ useApi: () => apiMock }))
const notificationMocks = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => notificationMocks }))
vi.mock('~/composables/returnStayPlan/useReturnStayPlanApi', () => ({
  useReturnStayPlanTeamApi: () => ({ fetchForMembers: vi.fn().mockResolvedValue([]) }),
}))

const SELF_ID = 1
const members = [
  { userId: SELF_ID, displayName: '唯一の管理者', avatarUrl: null, roleName: 'ADMIN', joinedAt: '2026-01-01T00:00:00Z' },
  { userId: 21, displayName: '副管理者', avatarUrl: null, roleName: 'DEPUTY_ADMIN', joinedAt: '2026-01-02T00:00:00Z' },
  { userId: 30, displayName: '一般', avatarUrl: null, roleName: 'MEMBER', joinedAt: '2026-01-03T00:00:00Z' },
]
const page = { data: members, meta: { page: 0, size: 20, total: members.length, totalPages: 1 } }

const lastAdmin = { statusCode: 409, data: { error: { code: 'ROLE_004', message: '最後の管理者を除名・変更できません' } } }
const unavailable = Object.assign(new Error('HTTP 503'), { statusCode: 503, status: 503, response: { status: 503 } })

async function mountTable() {
  const w = await mountSuspended(MemberTable, {
    props: { scopeType: 'team', scopeId: 'team-1', canChangeRole: true, canRemove: true, canManageAssignedMembers: true },
  })
  await flushPromises()
  return w
}
function tOf(w: Awaited<ReturnType<typeof mountTable>>, key: string): string {
  return (w.vm as unknown as { $t: (key: string) => string }).$t(key)
}
/** 書き込みは 409 ROLE_004、その後の一覧の取り直しは 503。 */
function rejectWriteThenFailResync(method: 'DELETE' | 'PATCH') {
  apiMock.mockReset()
  apiMock.mockImplementation(async (_url: string, options?: { method?: string }) => {
    if (options?.method === method) throw lastAdmin
    throw unavailable
  })
}
function rowText(w: Awaited<ReturnType<typeof mountTable>>, name: string): string | undefined {
  return w.findAll('tr').map(row => row.text()).find(text => text.includes(name))
}

describe('MemberTable — 最後の管理者の拒否の後の取り直し失敗（CMP-261004-1940 AC-12）', () => {
  beforeEach(() => {
    Object.values(profileMocks).forEach(mock => mock.mockReset())
    Object.values(notificationMocks).forEach(mock => mock.mockReset())
    apiMock.mockReset()
    apiMock.mockResolvedValue(page)
    useAuthStore().user = { id: SELF_ID, email: 'admin@example.com', fullName: '唯一の管理者', profileImageUrl: null }
  })
  afterEach(() => {
    vi.unstubAllGlobals()
    useAuthStore().user = null
  })

  it('AC-12: 自分（唯一の ADMIN）の除名が 409 ROLE_004 で、取り直しが 503 でも、行は ADMIN のまま残り、古い一覧の旨を出して操作を止める', async () => {
    const w = await mountTable()
    rejectWriteThenFailResync('DELETE')
    vi.stubGlobal('confirm', vi.fn(() => true))
    await w.get(`[data-testid="member-remove-${SELF_ID}"]`).trigger('click')
    await flushPromises()

    expect(notificationMocks.error).toHaveBeenCalledWith(tOf(w, 'teamAffiliations.member_menu.last_admin_forbidden'))
    expect(notificationMocks.success).not.toHaveBeenCalled()
    const row = rowText(w, '唯一の管理者')
    expect(row, '除名されたように行を消さない').toBeDefined()
    expect(row).toContain(tOf(w, 'role.ADMIN'))
    expect(w.get('[data-testid="member-list-load-error"]').text()).toContain(tOf(w, 'member.staleList'))
    expect(w.get(`[data-testid="member-remove-${SELF_ID}"]`).attributes('disabled')).toBeDefined()
  })

  it('AC-12: ロール変更が 409 ROLE_004 で、取り直しが 503 でも、行は確定済みのロールのまま（変更先の MEMBER を出さない）', async () => {
    const w = await mountTable()
    const selected = () => w.get('[data-testid="member-role-select-21"] .p-select-label').text()
    expect(selected()).toBe(tOf(w, 'role.DEPUTY_ADMIN'))

    // PATCH を保留し、実物の Select を操作して MEMBER を選んだ状態を作ってから 409 で断る
    let reject: () => void = () => {}
    apiMock.mockReset()
    apiMock.mockImplementation((_url: string, options?: { method?: string }) => {
      if (options?.method === 'PATCH') return new Promise((_resolve, fail) => { reject = () => fail(lastAdmin) })
      return Promise.reject(unavailable)
    })
    await w.get('[data-testid="member-role-select-21"]').trigger('click')
    await flushPromises()
    const option = [...document.body.querySelectorAll<HTMLElement>('[role="option"]')]
      .find(el => el.textContent?.trim() === tOf(w, 'role.MEMBER'))
    expect(option, 'MEMBER の選択肢').toBeDefined()
    option!.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    option!.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    await flushPromises()
    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-1/members/21/role', { method: 'PATCH', body: { roleId: 4 } })
    expect(selected(), '断られる前は選んだ MEMBER が表示されている').toBe(tOf(w, 'role.MEMBER'))
    reject()
    await flushPromises()

    expect(notificationMocks.error).toHaveBeenCalledWith(tOf(w, 'teamAffiliations.member_menu.last_admin_forbidden'))
    expect(notificationMocks.success).not.toHaveBeenCalled()
    // RoleBadge ではなく Select 自体の選択表示が変更前のロールへ戻る
    expect(selected()).toBe(tOf(w, 'role.DEPUTY_ADMIN'))
    const row = rowText(w, '副管理者')
    expect(row).toBeDefined()
    expect(row).toContain(tOf(w, 'role.DEPUTY_ADMIN'))
    expect(row).not.toContain(tOf(w, 'role.MEMBER'))
    expect(w.get('[data-testid="member-list-load-error"]').text()).toContain(tOf(w, 'member.staleList'))
    // PrimeVue の Select は無効時にルートへ p-disabled を付ける
    expect(w.get('[data-testid="member-role-select-21"]').classes()).toContain('p-disabled')
  })
})
