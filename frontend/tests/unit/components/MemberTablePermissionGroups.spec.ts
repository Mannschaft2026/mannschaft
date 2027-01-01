import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import MemberTable from '~/components/MemberTable.vue'

/**
 * F01.2.1 8-D — メンバー一覧の操作メニュー「権限グループ」（§3.2・§13）。
 *
 *   MTP-01 canAssignPermissionGroups のとき、各メンバーに「権限グループ」ボタンが出る
 *   MTP-02 押すと assignPermissionGroups を、現在の割当（permissionGroups）つきのそのメンバーで発火する
 *   MTP-03 既定（false）では出さない（組織側・権限のない者の既存表示を壊さない）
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

const members = [
  { userId: 11, displayName: '田中', avatarUrl: null, roleName: 'MEMBER', joinedAt: '2026-01-01T00:00:00Z' },
  {
    userId: 12,
    displayName: '佐藤',
    avatarUrl: null,
    roleName: 'DEPUTY_ADMIN',
    joinedAt: '2026-01-02T00:00:00Z',
    permissionGroups: [{ id: 5, name: '加盟担当' }],
  },
]

async function mountTable(extra: Record<string, unknown> = {}) {
  const w = await mountSuspended(MemberTable, {
    props: { scopeType: 'team', scopeId: 'team-1', canChangeRole: true, canRemove: true, ...extra },
  })
  await flushPromises()
  return w
}

describe('MemberTable — 権限グループ', () => {
  beforeEach(() => {
    Object.values(profileMocks).forEach(mock => mock.mockReset())
    apiMock.mockReset()
    apiMock.mockResolvedValue({ data: members, meta: { page: 0, size: 20, total: 2, totalPages: 1 } })
  })

  it('公開中のメイン紹介に本人IDで一致する行だけ詳細を開ける', async () => {
    const main = { id: 5, teamId: 1, organizationId: null, pageType: 'MAIN', status: 'PUBLISHED' }
    profileMocks.listPages.mockResolvedValue({ data: [main], meta: { totalPages: 1 } })
    profileMocks.getPage.mockResolvedValue(main)
    profileMocks.listMembers.mockResolvedValue({ data: [
      { id: 91, teamPageId: 5, userId: 11, displayName: '同姓', isVisible: true, bio: '紹介本文' },
      { id: 92, teamPageId: 5, userId: 12, displayName: '佐藤', isVisible: false },
      { id: 93, teamPageId: 5, userId: null, displayName: '佐藤', isVisible: true },
    ], meta: { totalPages: 1 } })
    profileMocks.getMember.mockResolvedValue({ id: 91, teamPageId: 5, userId: 11, displayName: '同姓', isVisible: true, bio: '紹介本文' })
    const w = await mountTable({ profileScopeId: 1 })
    expect(w.find('[data-testid="member-profile-open-11"]').exists()).toBe(true)
    expect(w.find('[data-testid="member-profile-open-12"]').exists()).toBe(false)
    await w.get('[data-testid="member-profile-open-11"]').trigger('click')
    await flushPromises()
    expect(document.body.textContent).toContain('紹介本文')
  })

  it('下書き・別スコープ・年度ページを名簿の紹介として使わない', async () => {
    const base = { id: 5, teamId: 1, organizationId: null, pageType: 'MAIN', status: 'DRAFT' }
    profileMocks.listPages.mockResolvedValue({ data: [base, { ...base, id: 6, status: 'PUBLISHED', teamId: 2 }, { ...base, id: 7, status: 'PUBLISHED', pageType: 'YEARLY' }], meta: { totalPages: 1 } })
    const w = await mountTable({ profileScopeId: 1 })
    expect(w.find('[data-testid="member-profile-open-11"]').exists()).toBe(false)
    expect(profileMocks.getPage).not.toHaveBeenCalled()
  })

  it('メインとプロフィールの後続ページも検索し、詳細を開く前に公開状態を再確認する', async () => {
    const main = { id: 5, teamId: 1, organizationId: null, pageType: 'MAIN', status: 'PUBLISHED' }
    profileMocks.listPages.mockImplementation(async ({ page }: { page: number }) => page === 0
      ? { data: [], meta: { totalPages: 2 } } : { data: [main], meta: { totalPages: 2 } })
    profileMocks.getPage.mockResolvedValueOnce(main).mockResolvedValueOnce({ ...main, status: 'DRAFT' })
    profileMocks.listMembers.mockImplementation(async (_id: number, page: number) => page === 0
      ? { data: [], meta: { totalPages: 2 } }
      : { data: [{ id: 91, teamPageId: 5, userId: 11, displayName: '田中', isVisible: true }], meta: { totalPages: 2 } })
    profileMocks.getMember.mockResolvedValue({ id: 91, teamPageId: 5, userId: 11, isVisible: true })
    const w = await mountTable({ profileScopeId: 1 })
    expect(w.find('[data-testid="member-profile-open-11"]').exists()).toBe(true)
    await w.get('[data-testid="member-profile-open-11"]').trigger('click')
    await flushPromises()
    expect(document.body.querySelector('[data-testid="member-profile-detail"]')).toBeNull()
  })

  it('後から選択した本人を優先し、古い詳細応答で上書きしない', async () => {
    const main = { id: 5, teamId: 1, organizationId: null, pageType: 'MAIN', status: 'PUBLISHED' }
    const first = { id: 91, teamPageId: 5, userId: 11, displayName: '一人目', isVisible: true }
    const second = { id: 92, teamPageId: 5, userId: 12, displayName: '二人目', isVisible: true }
    profileMocks.listPages.mockResolvedValue({ data: [main], meta: { totalPages: 1 } })
    profileMocks.getPage.mockResolvedValue(main)
    profileMocks.listMembers.mockResolvedValue({ data: [first, second], meta: { totalPages: 1 } })
    let finishFirst!: (value: typeof first) => void
    profileMocks.getMember.mockImplementation((id: number) => id === 91
      ? new Promise(resolve => { finishFirst = resolve }) : Promise.resolve(second))
    const w = await mountTable({ profileScopeId: 1 })
    await w.get('[data-testid="member-profile-open-11"]').trigger('click')
    await flushPromises()
    await w.get('[data-testid="member-profile-open-12"]').trigger('click')
    await flushPromises()
    expect(document.body.querySelector('[data-testid="member-profile-detail"]')?.textContent).toContain('二人目')
    finishFirst(first)
    await flushPromises()
    expect(document.body.querySelector('[data-testid="member-profile-detail"]')?.textContent).toContain('二人目')
  })

  it.each([403, 500])('紹介APIの %i は権限拒否と障害を区別する', async (status) => {
    profileMocks.listPages.mockRejectedValue({ statusCode: status })
    const w = await mountTable({ profileScopeId: 1 })
    expect(w.find('[data-testid="member-profile-open-11"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-profile-load-error"]').exists()).toBe(status === 500)
  })

  it('詳細を閉じた後は、保留中の別の詳細応答で再表示しない', async () => {
    const main = { id: 5, teamId: 1, organizationId: null, pageType: 'MAIN', status: 'PUBLISHED' }
    const first = { id: 91, teamPageId: 5, userId: 11, displayName: '一人目', isVisible: true }
    const second = { id: 92, teamPageId: 5, userId: 12, displayName: '二人目', isVisible: true }
    profileMocks.listPages.mockResolvedValue({ data: [main], meta: { totalPages: 1 } })
    profileMocks.getPage.mockResolvedValue(main)
    profileMocks.listMembers.mockResolvedValue({ data: [first, second], meta: { totalPages: 1 } })
    let finishSecond!: (value: typeof second) => void
    profileMocks.getMember.mockImplementation((id: number) => id === 92
      ? new Promise(resolve => { finishSecond = resolve }) : Promise.resolve(first))
    const w = await mountTable({ profileScopeId: 1 })
    await w.get('[data-testid="member-profile-open-11"]').trigger('click')
    await flushPromises()
    await w.get('[data-testid="member-profile-open-12"]').trigger('click')
    await flushPromises()
    const dialog = w.findComponent({ name: 'MemberProfileDetailDialog' })
    dialog.vm.$emit('update:visible', false)
    await flushPromises()
    finishSecond(second)
    await flushPromises()
    expect(dialog.props('visible')).toBe(false)
  })

  it('MTP-01/02: ボタンが出て、押すと現在の割当つきで発火', async () => {
    const w = await mountTable({ canAssignPermissionGroups: true })
    expect(w.find('[data-testid="member-permission-groups-11"]').exists()).toBe(true)
    await w.find('[data-testid="member-permission-groups-12"]').trigger('click')
    expect(w.emitted('assignPermissionGroups')?.[0]).toEqual([
      expect.objectContaining({
        userId: 12,
        displayName: '佐藤',
        roleName: 'DEPUTY_ADMIN',
        permissionGroups: [{ id: 5, name: '加盟担当' }],
        // 割当の取り直しで同じページだけを取るための、行を取ったページ。
        listPage: { page: 0, size: 20 },
      }),
    ])
  })

  it('MTP-03: 既定では出さない', async () => {
    const w = await mountTable()
    expect(w.find('[data-testid="member-permission-groups-11"]').exists()).toBe(false)
  })

  it('MTP-04（CMP-261211-1354 裁定 2026-12-15）: 割当を持つメンバーの除名・ロール変更は、権限グループを操作できない管理者（副管理者）には出さず理由を出す', async () => {
    const w = await mountTable({ canManageAssignedMembers: false })
    // 割当なしの行（11）は従来どおり操作できる
    expect(w.find('[data-testid="member-remove-11"]').exists()).toBe(true)
    expect(w.find('[data-testid="member-role-select-11"]').exists()).toBe(true)
    // 割当ありの行（12）は除名・ロール変更を出さず、ADMIN だけが操作できる理由を出す
    expect(w.find('[data-testid="member-remove-12"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-role-select-12"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-assigned-admin-only-12"]').exists()).toBe(true)
  })

  it('MTP-05: 権限グループを操作できる管理者（ADMIN 本人）には割当ありの行も操作を出す', async () => {
    const w = await mountTable({ canManageAssignedMembers: true })
    expect(w.find('[data-testid="member-remove-12"]').exists()).toBe(true)
    expect(w.find('[data-testid="member-role-select-12"]').exists()).toBe(true)
    expect(w.find('[data-testid="member-assigned-admin-only-12"]').exists()).toBe(false)
  })

  it('MTP-06: 除名・ロール変更が 403 ROLE_021（割当起因）で拒否されたら、一般エラーではなく理由（割当があるメンバーは ADMIN だけ）を i18n で出す', async () => {
    const w = await mountTable({ canManageAssignedMembers: true })
    apiMock.mockReset()
    apiMock.mockRejectedValueOnce({ statusCode: 403, data: { error: { code: 'ROLE_021' } } })
    apiMock.mockResolvedValue({ data: members, meta: { page: 0, size: 20, total: 2, totalPages: 1 } })
    vi.stubGlobal('confirm', vi.fn(() => true))
    await w.get('[data-testid="member-remove-12"]').trigger('click')
    await flushPromises()
    const reason = (w.vm as unknown as { $t: (key: string) => string }).$t('teamAffiliations.member_menu.assigned_admin_only_forbidden')
    expect(reason).not.toBe('teamAffiliations.member_menu.assigned_admin_only_forbidden')
    expect(notificationMocks.error).toHaveBeenCalledWith(reason)
    vi.unstubAllGlobals()
  })

  it('MTP-07: 割当と無関係の 403（ROLE_021 以外。例: COMMON_002）では割当の理由を出さず汎用の失敗文言を出す', async () => {
    const w = await mountTable({ canManageAssignedMembers: true })
    apiMock.mockReset()
    apiMock.mockRejectedValueOnce({ statusCode: 403, data: { error: { code: 'COMMON_002' } } })
    apiMock.mockResolvedValue({ data: members, meta: { page: 0, size: 20, total: 2, totalPages: 1 } })
    vi.stubGlobal('confirm', vi.fn(() => true))
    notificationMocks.error.mockClear()
    await w.get('[data-testid="member-remove-12"]').trigger('click')
    await flushPromises()
    const reason = (w.vm as unknown as { $t: (key: string) => string }).$t('teamAffiliations.member_menu.assigned_admin_only_forbidden')
    expect(notificationMocks.error).toHaveBeenCalledTimes(1)
    expect(notificationMocks.error).not.toHaveBeenCalledWith(reason)
    vi.unstubAllGlobals()
  })
  /** 表示中は割当の無かった 11 に、別の管理者が割当を付けたあとの一覧。 */
  const membersAfterAssign = [{ ...members[0], permissionGroups: [{ id: 7, name: '会計' }] }, members[1]]
  function staleThenAssigned(method: 'DELETE' | 'PATCH') {
    apiMock.mockReset()
    apiMock.mockImplementation(async (_url: string, options?: { method?: string }) => {
      if (options?.method === method) throw { statusCode: 403, data: { error: { code: 'ROLE_021' } } }
      return { data: membersAfterAssign, meta: { page: 0, size: 20, total: 2, totalPages: 1 } }
    })
  }

  it('MTP-08: DEPUTY の除名が 403 ROLE_021（表示後に割当が付いた）なら一覧を取り直し、その行の除名・ロール変更を消して理由を出す', async () => {
    const w = await mountTable({ canManageAssignedMembers: false })
    expect(w.find('[data-testid="member-remove-11"]').exists()).toBe(true)
    staleThenAssigned('DELETE')
    vi.stubGlobal('confirm', vi.fn(() => true))
    await w.get('[data-testid="member-remove-11"]').trigger('click')
    await flushPromises()
    expect(apiMock.mock.calls.some(([, options]) => !options?.method || options.method === 'GET')).toBe(true)
    expect(w.find('[data-testid="member-remove-11"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-role-select-11"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-assigned-admin-only-11"]').exists()).toBe(true)
    vi.unstubAllGlobals()
  })

  it('MTP-09: DEPUTY のロール変更が 403 ROLE_021 なら一覧を取り直し、その行の操作を消す', async () => {
    const w = await mountTable({ canManageAssignedMembers: false })
    expect(w.find('[data-testid="member-role-select-11"]').exists()).toBe(true)
    staleThenAssigned('PATCH')
    await (w.vm as unknown as { changeRole: (userId: number, roleId: number) => Promise<void> }).changeRole(11, 3)
    await flushPromises()
    expect(w.find('[data-testid="member-role-select-11"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-remove-11"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-assigned-admin-only-11"]').exists()).toBe(true)
  })

  it('MTP-10: 狭い画面でも読めるよう、行には短い表示だけを出し、理由の全文は表の上に 1 回だけ出す', async () => {
    const w = await mountTable({ canManageAssignedMembers: false })
    const vm = w.vm as unknown as { $t: (key: string) => string }
    const shortLabel = vm.$t('teamAffiliations.member_menu.assigned_admin_only_short')
    const full = vm.$t('teamAffiliations.member_menu.assigned_admin_only')
    expect(shortLabel).not.toBe('teamAffiliations.member_menu.assigned_admin_only_short')
    expect(w.get('[data-testid="member-assigned-admin-only-12"]').text()).toBe(shortLabel)
    expect(w.get('[data-testid="member-assigned-admin-only-notice"]').text()).toBe(full)
    expect(w.findAll('[data-testid="member-assigned-admin-only-notice"]')).toHaveLength(1)
  })

  it('MTP-11: 割当で操作が止まる行が無ければ、表の上の注記は出さない', async () => {
    const w = await mountTable({ canManageAssignedMembers: true })
    expect(w.find('[data-testid="member-assigned-admin-only-notice"]').exists()).toBe(false)
  })
})

