import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import MemberTable from '~/components/MemberTable.vue'
import { useAuthStore } from '~/stores/useAuthStore'

/**
 * CMP-261225-1332 PR2 — 副管理者は管理者と別の副管理者を除名・降格できない（BE: 403 ROLE_022）ことを画面に反映する。
 *
 *   MTPEER-01 副管理者の画面: 管理者・別の副管理者の行にはごみ箱とロールの選択を出さない
 *   MTPEER-02 副管理者の画面: 一般メンバーの行と自分の行は今のまま出す
 *   MTPEER-03 管理者の画面: 管理者・副管理者の行にも今までどおり出す
 *   MTPEER-04 ROLE_022・ROLE_004・ROLE_005 で拒否されたら理由の文を出し、一覧を取り直す
 *   MTPEER-05 副管理者の画面には一覧の上に注記を出し、管理者の画面には出さない
 *   MTPEER-06 注記と理由の文は 6 言語にあり、ja 以外に日本語を残さない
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

const SELF_ID = 20
const members = [
  { userId: 1, displayName: '管理者', avatarUrl: null, roleName: 'ADMIN', joinedAt: '2026-01-01T00:00:00Z' },
  { userId: 2, displayName: '別の管理者', avatarUrl: null, roleName: 'ADMIN', joinedAt: '2026-01-01T00:00:00Z' },
  { userId: SELF_ID, displayName: '自分', avatarUrl: null, roleName: 'DEPUTY_ADMIN', joinedAt: '2026-01-02T00:00:00Z' },
  { userId: 21, displayName: '別の副管理者', avatarUrl: null, roleName: 'DEPUTY_ADMIN', joinedAt: '2026-01-02T00:00:00Z' },
  { userId: 30, displayName: '一般', avatarUrl: null, roleName: 'MEMBER', joinedAt: '2026-01-03T00:00:00Z' },
]
const page = { data: members, meta: { page: 0, size: 20, total: members.length, totalPages: 1 } }

async function mountTable(extra: Record<string, unknown> = {}) {
  const w = await mountSuspended(MemberTable, {
    props: { scopeType: 'team', scopeId: 'team-1', canChangeRole: true, canRemove: true, ...extra },
  })
  await flushPromises()
  return w
}
const deputyView = { canManageAssignedMembers: false }
const adminView = { canManageAssignedMembers: true }

function tOf(w: Awaited<ReturnType<typeof mountTable>>, key: string): string {
  return (w.vm as unknown as { $t: (key: string) => string }).$t(key)
}

describe('MemberTable — 管理者・副管理者の除名・降格は管理者だけ（CMP-261225-1332）', () => {
  beforeEach(() => {
    Object.values(profileMocks).forEach(mock => mock.mockReset())
    Object.values(notificationMocks).forEach(mock => mock.mockReset())
    apiMock.mockReset()
    apiMock.mockResolvedValue(page)
    useAuthStore().user = { id: SELF_ID, email: 'deputy@example.com', fullName: '自分', profileImageUrl: null }
  })
  afterEach(() => {
    vi.unstubAllGlobals()
    useAuthStore().user = null
  })

  it('MTPEER-01: 副管理者の画面では、管理者と別の副管理者の行にごみ箱とロールの選択を出さない', async () => {
    const w = await mountTable(deputyView)
    for (const id of [1, 2, 21]) {
      expect(w.find(`[data-testid="member-remove-${id}"]`).exists()).toBe(false)
      expect(w.find(`[data-testid="member-role-select-${id}"]`).exists()).toBe(false)
    }
  })

  it('MTPEER-02: 副管理者の画面でも、一般メンバーの行と自分の行は今のまま操作を出す', async () => {
    const w = await mountTable(deputyView)
    for (const id of [SELF_ID, 30]) {
      expect(w.find(`[data-testid="member-remove-${id}"]`).exists()).toBe(true)
      expect(w.find(`[data-testid="member-role-select-${id}"]`).exists()).toBe(true)
    }
  })

  it('MTPEER-03: 管理者の画面では、管理者の行のごみ箱と副管理者の行の操作を今までどおり出す', async () => {
    const w = await mountTable(adminView)
    expect(w.find('[data-testid="member-remove-2"]').exists()).toBe(true)
    for (const id of [SELF_ID, 21, 30]) {
      expect(w.find(`[data-testid="member-remove-${id}"]`).exists()).toBe(true)
      expect(w.find(`[data-testid="member-role-select-${id}"]`).exists()).toBe(true)
    }
  })

  it('MTPEER-03b: 操作者の区別を渡さない呼び出し元（未指定）は、行ごとの出し分けをしない', async () => {
    const w = await mountTable()
    expect(w.find('[data-testid="member-remove-1"]').exists()).toBe(true)
    expect(w.find('[data-testid="member-role-select-21"]').exists()).toBe(true)
  })

  const refusals = [
    { code: 'ROLE_022', status: 403, key: 'teamAffiliations.member_menu.peer_admin_only_forbidden' },
    { code: 'ROLE_004', status: 409, key: 'teamAffiliations.member_menu.last_admin_forbidden' },
    { code: 'ROLE_005', status: 403, key: 'teamAffiliations.member_menu.higher_role_forbidden' },
  ]

  it.each(refusals)('MTPEER-04: 除名が $status $code で拒否されたら理由を出し、一覧を取り直す', async ({ code, status, key }) => {
    const w = await mountTable(adminView)
    apiMock.mockReset()
    apiMock.mockImplementation(async (_url: string, options?: { method?: string }) => {
      if (options?.method === 'DELETE') throw { statusCode: status, data: { error: { code } } }
      return page
    })
    vi.stubGlobal('confirm', vi.fn(() => true))
    await w.get('[data-testid="member-remove-2"]').trigger('click')
    await flushPromises()
    const reason = tOf(w, key)
    expect(reason).not.toBe(key)
    expect(notificationMocks.error).toHaveBeenCalledWith(reason)
    expect(apiMock.mock.calls.some(([, options]) => !options?.method || options.method === 'GET')).toBe(true)
  })

  it.each(refusals)('MTPEER-04: ロール変更が $status $code で拒否されたら理由を出し、一覧を取り直す', async ({ code, status, key }) => {
    const w = await mountTable(adminView)
    apiMock.mockReset()
    apiMock.mockImplementation(async (_url: string, options?: { method?: string }) => {
      if (options?.method === 'PATCH') throw { statusCode: status, data: { error: { code } } }
      return page
    })
    await (w.vm as unknown as { changeRole: (userId: number, roleId: number) => Promise<void> }).changeRole(21, 4)
    await flushPromises()
    expect(notificationMocks.error).toHaveBeenCalledWith(tOf(w, key))
    expect(apiMock.mock.calls.some(([, options]) => !options?.method || options.method === 'GET')).toBe(true)
  })

  it('MTPEER-04b: コードとステータスが合わない応答（403 の ROLE_004）は理由を出さず、汎用の失敗文言のまま', async () => {
    const w = await mountTable(adminView)
    apiMock.mockReset()
    apiMock.mockImplementation(async (_url: string, options?: { method?: string }) => {
      if (options?.method === 'DELETE') throw { statusCode: 403, data: { error: { code: 'ROLE_004' } } }
      return page
    })
    vi.stubGlobal('confirm', vi.fn(() => true))
    await w.get('[data-testid="member-remove-2"]').trigger('click')
    await flushPromises()
    expect(notificationMocks.error).toHaveBeenCalledWith(tOf(w, 'member.removeFailed'))
  })

  it('MTPEER-05: 副管理者の画面には一覧の上に注記を 1 回だけ出す', async () => {
    const w = await mountTable(deputyView)
    const notice = w.findAll('[data-testid="member-peer-admin-only-notice"]')
    expect(notice).toHaveLength(1)
    const text = tOf(w, 'teamAffiliations.member_menu.peer_admin_only')
    expect(text).not.toBe('teamAffiliations.member_menu.peer_admin_only')
    expect(notice[0]!.text()).toBe(text)
  })

  it('MTPEER-05: 管理者の画面・操作できない人の画面には注記を出さない', async () => {
    expect((await mountTable(adminView)).find('[data-testid="member-peer-admin-only-notice"]').exists()).toBe(false)
    expect((await mountTable({ ...deputyView, canChangeRole: false, canRemove: false })).find('[data-testid="member-peer-admin-only-notice"]').exists()).toBe(false)
  })
})

describe('MemberTable — 注記と理由の文の 6 言語（CMP-261225-1332）', () => {
  const keys = ['peer_admin_only', 'peer_admin_only_forbidden', 'last_admin_forbidden', 'higher_role_forbidden']
  const japanese = /[\u3040-\u30ff\u3400-\u9fff]/
  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'])('MTPEER-06: %s にキーがあり、ja 以外は日本語の仮名を含まない', (locale) => {
    const raw = JSON.parse(readFileSync(resolve(`app/locales/${locale}/team_affiliations.json`), 'utf-8')) as {
      teamAffiliations: { member_menu: Record<string, string> }
    }
    for (const key of keys) {
      const value = raw.teamAffiliations.member_menu[key]
      expect(typeof value, `${locale}.${key}`).toBe('string')
      expect(value!.length).toBeGreaterThan(0)
      if (locale === 'ja') expect(value).toMatch(japanese)
      else if (locale !== 'zh') expect(value, `${locale}.${key}`).not.toMatch(japanese)
      else expect(value, `${locale}.${key}`).not.toMatch(/[\u3040-\u30ff]/)
    }
    const blockReason = (JSON.parse(readFileSync(resolve(`app/locales/${locale}/admin_console.json`), 'utf-8')) as {
      adminConsole: { personReports: Record<string, string> }
    }).adminConsole.personReports.blockHigherRole
    expect(typeof blockReason, `${locale}.blockHigherRole`).toBe('string')
    if (locale !== 'ja') expect(blockReason).not.toMatch(locale === 'zh' ? /[\u3040-\u30ff]/ : japanese)
    if (locale === 'ja') expect(raw.teamAffiliations.member_menu.peer_admin_only).toBe('管理者・副管理者の除名・ロール変更は、管理者だけができます')
  })
})
