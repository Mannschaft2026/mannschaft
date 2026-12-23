import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useNuxtApp } from '#imports'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { nextTick } from 'vue'
import Page from '~/pages/admin/receipts.vue'
import { resolveReceiptManage } from '~/utils/receiptAccess'

/**
 * CMP-261208-1107: 領収書の管理画面（/admin/receipts）は「ADMIN と、RECEIPT_MANAGE を委譲された DEPUTY_ADMIN」だけが使う。
 *   - 委譲なしの DEPUTY_ADMIN には一覧 API を呼ばず「権限がありません」だけを出す（案内先は置かない。マスター裁定 2026-12-11）
 *   - RECEIPT_MANAGE を持つ DEPUTY_ADMIN・ADMIN には従来どおり一覧を出す
 *   - MEMBER は RECEIPT_MANAGE を持っていても管理者にしない（BE は DEPUTY_ADMIN のときだけ効かせる）
 *   - 権限・所属一覧の取得に失敗したら一覧 API を呼ばず、権限なしとも言わない（握りつぶさない）
 *   - 読み込み済みの所属一覧に現在スコープが無ければ取り直す（古い一覧で権限なしと誤判定しない）
 */
vi.setConfig({ testTimeout: 30000 })

const mocks = vi.hoisted(() => ({
  getReceipts: vi.fn(),
  api: vi.fn(),
  handleApiError: vi.fn(),
}))

mockNuxtImport('useReceiptApi', () => () => ({
  getReceipts: mocks.getReceipts,
  issueReceipt: vi.fn(),
  approveReceipt: vi.fn(),
  voidReceipt: vi.fn(),
  reissueReceipt: vi.fn(),
  downloadPdf: vi.fn(),
  sendReceiptEmail: vi.fn(),
}))
mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useAdminScopeGuard', () => () => ({ ready: ref(true) }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({
  handleApiError: mocks.handleApiError,
  handleError: vi.fn(),
  resolveMessage: vi.fn(),
  getFieldErrors: vi.fn(() => ({})),
}))

async function flush() {
  for (let i = 0; i < 10; i++) await Promise.resolve()
  await new Promise(resolve => setTimeout(resolve, 0))
  await nextTick()
}

type Role = 'ADMIN' | 'DEPUTY_ADMIN' | 'MEMBER' | 'SYSTEM_ADMIN'

function setScope(type: 'team' | 'organization', role: Role, permissions: string[], scopeAdmin = role === 'ADMIN') {
  useScopeStore().current = { type, id: '5', name: 'スコープA' }
  const base = { id: 5, slug: 'scope-a', name: 'スコープA', nickname1: null, iconUrl: null, role, memberCount: 3 }
  useTeamStore().myTeams = type === 'team' ? [{ ...base, template: 'DEFAULT' }] : []
  useOrganizationStore().myOrganizations = type === 'organization' ? [{ ...base, orgType: 'COMMUNITY' }] : []
  mocks.api.mockImplementation((url: string) => {
    if (url === `/api/v1/${type === 'team' ? 'teams' : 'organizations'}/scope-a/me/permissions`) {
      return Promise.resolve({ data: { roleName: role, permissions, scopeAdmin } })
    }
    return Promise.reject(new Error(`unexpected ${url}`))
  })
}

beforeEach(async () => {
  mocks.getReceipts.mockReset().mockResolvedValue({ data: [], meta: { total: 0 } })
  mocks.api.mockReset()
  mocks.handleApiError.mockReset()
  await useNuxtApp().$i18n.setLocale('ja')
})

describe('resolveReceiptManage（管理者判定の純関数）', () => {
  it('ADMIN は管理者', () => {
    expect(resolveReceiptManage({ isScopeAdmin: true, roleName: 'ADMIN', permissions: [] })).toBe(true)
  })
  it('RECEIPT_MANAGE を持つ DEPUTY_ADMIN は管理者、持たなければ管理者でない', () => {
    expect(resolveReceiptManage({ isScopeAdmin: false, roleName: 'DEPUTY_ADMIN', permissions: ['RECEIPT_MANAGE'] })).toBe(true)
    expect(resolveReceiptManage({ isScopeAdmin: false, roleName: 'DEPUTY_ADMIN', permissions: ['MANAGE_SHIFTS'] })).toBe(false)
  })
  it('MEMBER は RECEIPT_MANAGE を持っていても管理者でない', () => {
    expect(resolveReceiptManage({ isScopeAdmin: false, roleName: 'MEMBER', permissions: ['RECEIPT_MANAGE'] })).toBe(false)
  })
  it('スコープの管理者でない SYSTEM_ADMIN は管理者でない', () => {
    expect(resolveReceiptManage({ isScopeAdmin: false, roleName: 'SYSTEM_ADMIN', permissions: [] })).toBe(false)
  })
})

describe.each(['team', 'organization'] as const)('pages/admin/receipts.vue [%s] — RECEIPT_MANAGE（CMP-261208-1107）', (type) => {
  it('検索条件を適用し、上限超過後も修正・解除できる', async () => {
    setScope(type, 'ADMIN', [])
    const wrapper = await mountSuspended(Page)
    await flush()
    await wrapper.get('[name="recipient_name"]').setValue('架空')
    await wrapper.get('[name="amount_min"]').setValue('0')
    await wrapper.get('[name="is_voided"]').setValue('false')
    expect(mocks.getReceipts).toHaveBeenCalledTimes(1)
    mocks.getReceipts.mockRejectedValueOnce({ data: { error: { code: 'RECEIPT_035' } } })
    await wrapper.get('[data-testid="receipt-search"]').trigger('submit')
    await flush()
    expect(mocks.getReceipts).toHaveBeenLastCalledWith(type === 'team' ? 'TEAM' : 'ORGANIZATION', 5, { page: 0, size: 20, recipient_name: '架空', amount_min: 0, is_voided: false })
    expect(wrapper.find('[data-testid="receipt-search-limit"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="receipt-list-error"]').exists()).toBe(false)
    await wrapper.get('[name="issued_from"]').setValue('2026-01-01')
    await wrapper.get('[data-testid="receipt-search"]').trigger('submit')
    await flush()
    expect(mocks.getReceipts).toHaveBeenLastCalledWith(type === 'team' ? 'TEAM' : 'ORGANIZATION', 5, { page: 0, size: 20, recipient_name: '架空', issued_from: '2026-01-01', amount_min: 0, is_voided: false })
    expect(wrapper.text()).toContain('条件に一致する領収書はありません')
    await wrapper.get('[name="recipient_name"]').setValue('未適用')
    wrapper.findComponent({ name: 'DataTable' }).vm.$emit('page', { page: 1, rows: 20 })
    await flush()
    expect(mocks.getReceipts).toHaveBeenLastCalledWith(type === 'team' ? 'TEAM' : 'ORGANIZATION', 5, { page: 1, size: 20, recipient_name: '架空', issued_from: '2026-01-01', amount_min: 0, is_voided: false })
    await wrapper.findAll('[data-testid="receipt-search"] button')[1]!.trigger('click')
    await flush()
    expect(mocks.getReceipts).toHaveBeenLastCalledWith(type === 'team' ? 'TEAM' : 'ORGANIZATION', 5, { page: 0, size: 20 })
    wrapper.unmount()
  })

  it('委譲なし DEPUTY_ADMIN には一覧 API を呼ばずに「権限がありません」だけを出す（案内先のリンクは置かない）', async () => {
    setScope(type, 'DEPUTY_ADMIN', ['MANAGE_SHIFTS'])
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.getReceipts).not.toHaveBeenCalled()
    const forbidden = wrapper.get('[data-testid="receipt-forbidden"]')
    const i18n = useNuxtApp().$i18n
    expect(forbidden.text().trim()).toBe(i18n.t('receipt.list.forbidden.title'))
    expect(forbidden.find('a').exists()).toBe(false)
    expect(forbidden.html()).not.toContain('/me/payments/receipts')
    // 押せば 403 になる発行ボタンも出さない
    expect(wrapper.find('[data-testid="receipt-issue-button"]').exists()).toBe(false)
  })

  it('RECEIPT_MANAGE を持つ DEPUTY_ADMIN には一覧を出す（API を呼ぶ）', async () => {
    setScope(type, 'DEPUTY_ADMIN', ['RECEIPT_MANAGE'])
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.getReceipts).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="receipt-forbidden"]').exists()).toBe(false)
  })

  it('ADMIN には一覧を出す（API を呼ぶ）', async () => {
    setScope(type, 'ADMIN', [])
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.getReceipts).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="receipt-forbidden"]').exists()).toBe(false)
  })

  it('MEMBER は RECEIPT_MANAGE を持っていても一覧 API を呼ばない', async () => {
    setScope(type, 'MEMBER', ['RECEIPT_MANAGE'])
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.getReceipts).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="receipt-forbidden"]').exists()).toBe(true)
  })

  it('権限の取得に失敗したら一覧 API を呼ばず、権限なしとも表示しない（エラーとして扱う）', async () => {
    setScope(type, 'ADMIN', [])
    mocks.api.mockReset().mockRejectedValue(new Error('500'))
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.getReceipts).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="receipt-forbidden"]').exists()).toBe(false)
    expect(mocks.handleApiError).toHaveBeenCalled()
    expect(wrapper.find('[data-testid="receipt-permission-error"]').exists()).toBe(true)
  })

  it('所属一覧の取得に失敗したら権限なしに倒さず、読み込みエラーを出す（一覧 API も権限 API も呼ばない）', async () => {
    setScope(type, 'ADMIN', [])
    useTeamStore().myTeams = []
    useOrganizationStore().myOrganizations = []
    const failure = { ok: false as const, error: new Error('503') }
    const teamFetch = vi.spyOn(useTeamStore(), 'fetchMyTeamsShared').mockResolvedValue(failure)
    const orgFetch = vi.spyOn(useOrganizationStore(), 'fetchMyOrganizationsWithResult').mockResolvedValue(failure)
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(type === 'team' ? teamFetch : orgFetch).toHaveBeenCalled()
    expect(mocks.getReceipts).not.toHaveBeenCalled()
    expect(mocks.api).not.toHaveBeenCalledWith(expect.stringContaining('/me/permissions'))
    expect(wrapper.find('[data-testid="receipt-forbidden"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="receipt-permission-error"]').exists()).toBe(true)
    expect(mocks.handleApiError).toHaveBeenCalledWith(failure.error, 'receipts.permission')
    teamFetch.mockRestore()
    orgFetch.mockRestore()
  })

  it('自分の所属一覧の取得が後発の取得（入口ガード等）に追い越されても、後発の完了を待って判定する（権限なしに倒さない）', async () => {
    setScope(type, 'ADMIN', [])
    const fresh = { id: 5, slug: 'scope-a', name: 'スコープA', nickname1: null, iconUrl: null, role: 'ADMIN', memberCount: 3 }
    const teamStore = useTeamStore()
    const organizationStore = useOrganizationStore()
    teamStore.myTeams = []
    organizationStore.myOrganizations = []
    // 自分の取得は成功するが、その間に後発の取得が始まり（通し番号が進み）一覧へは後発の結果が後から入る。
    const teamFetch = vi.spyOn(teamStore, 'fetchMyTeamsShared').mockImplementation(async () => {
      teamStore.fetchRequestId += 1
      await Promise.resolve()
      teamStore.fetchRequestId += 1
      teamStore.loading = true
      setTimeout(() => {
        teamStore.myTeams = [{ ...fresh, template: 'DEFAULT' }]
        teamStore.loading = false
      }, 0)
      return { ok: true }
    })
    const orgFetch = vi.spyOn(organizationStore, 'fetchMyOrganizationsWithResult').mockImplementation(async () => {
      organizationStore.fetchRequestId += 1
      await Promise.resolve()
      organizationStore.fetchRequestId += 1
      organizationStore.loading = true
      setTimeout(() => {
        organizationStore.myOrganizations = [{ ...fresh, orgType: 'COMMUNITY' }]
        organizationStore.loading = false
      }, 0)
      return { ok: true }
    })
    const wrapper = await mountSuspended(Page)
    await flush()
    await flush()
    expect(type === 'team' ? teamFetch : orgFetch).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="receipt-forbidden"]').exists()).toBe(false)
    expect(mocks.getReceipts).toHaveBeenCalledTimes(1)
    teamFetch.mockRestore()
    orgFetch.mockRestore()
  })

  it('読み込み済みの所属一覧に現在スコープが無ければ取り直して判定する', async () => {
    setScope(type, 'ADMIN', [])
    const stale = { id: 99, slug: 'other', name: '別', nickname1: null, iconUrl: null, role: 'MEMBER', memberCount: 1 }
    const fresh = { id: 5, slug: 'scope-a', name: 'スコープA', nickname1: null, iconUrl: null, role: 'ADMIN', memberCount: 3 }
    const teamStore = useTeamStore()
    const organizationStore = useOrganizationStore()
    teamStore.myTeams = type === 'team' ? [{ ...stale, template: 'DEFAULT' }] : []
    organizationStore.myOrganizations = type === 'organization' ? [{ ...stale, orgType: 'COMMUNITY' }] : []
    const teamFetch = vi.spyOn(teamStore, 'fetchMyTeamsShared').mockImplementation(async () => {
      teamStore.myTeams = [{ ...fresh, template: 'DEFAULT' }]
      return { ok: true }
    })
    const orgFetch = vi.spyOn(organizationStore, 'fetchMyOrganizationsWithResult').mockImplementation(async () => {
      organizationStore.myOrganizations = [{ ...fresh, orgType: 'COMMUNITY' }]
      return { ok: true }
    })
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(type === 'team' ? teamFetch : orgFetch).toHaveBeenCalledTimes(1)
    expect(mocks.getReceipts).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="receipt-forbidden"]').exists()).toBe(false)
    teamFetch.mockRestore()
    orgFetch.mockRestore()
  })
})

describe('pages/admin/receipts.vue — 取得失敗の再試行と権限確認の追い越し（PR #3605 5回目検分）', () => {
  it('一覧 API が 403 で失敗しても再試行ボタンを出し、押すと権限確認から一覧を取り直す', async () => {
    setScope('team', 'ADMIN', [])
    mocks.getReceipts.mockReset()
      .mockRejectedValueOnce(Object.assign(new Error('403'), { statusCode: 403 }))
      .mockResolvedValue({ data: [], meta: { total: 0 } })
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(wrapper.find('[data-testid="receipt-list-error"]').exists()).toBe(true)
    const retry = wrapper.find('[data-testid="receipt-list-error-retry"]')
    expect(retry.exists()).toBe(true)
    await retry.trigger('click')
    await flush()
    expect(mocks.getReceipts).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="receipt-list-error"]').exists()).toBe(false)
  })

  it('A の権限確認中に B へ切り替え、B の一覧表示後に A の確認が終わっても B の一覧を取り直さない', async () => {
    const scopeStore = useScopeStore()
    scopeStore.current = { type: 'team', id: '5', name: 'スコープA' }
    const member = { nickname1: null, iconUrl: null, role: 'ADMIN', memberCount: 3, template: 'DEFAULT' }
    useTeamStore().myTeams = [
      { ...member, id: 5, slug: 'scope-a', name: 'スコープA' },
      { ...member, id: 6, slug: 'scope-b', name: 'スコープB' },
    ]
    useOrganizationStore().myOrganizations = []
    let resolveA: (value: unknown) => void = () => {}
    mocks.api.mockImplementation((url: string) => {
      if (url === '/api/v1/teams/scope-a/me/permissions') {
        return new Promise((resolve) => { resolveA = resolve })
      }
      if (url === '/api/v1/teams/scope-b/me/permissions') {
        return Promise.resolve({ data: { roleName: 'ADMIN', permissions: [], scopeAdmin: true } })
      }
      return Promise.reject(new Error(`unexpected ${url}`))
    })
    const row = { id: 61, receiptNumber: 'R-0061', recipientName: 'B の受領者', amount: 1000, isVoided: false, issuedAt: null }
    mocks.getReceipts.mockReset().mockResolvedValue({ data: [row], meta: { total: 1 } })
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.getReceipts).not.toHaveBeenCalled()

    scopeStore.current = { type: 'team', id: '6', name: 'スコープB' }
    await flush()
    expect(mocks.getReceipts).toHaveBeenCalledTimes(1)
    expect(mocks.getReceipts.mock.calls[0]?.[1]).toBe(6)
    expect(wrapper.text()).toContain('B の受領者')

    // A の確認が後から終わる。古い refresh は B の一覧を取り直さず、表示済みの行も消さない。
    mocks.getReceipts.mockRejectedValue(Object.assign(new Error('500'), { statusCode: 500 }))
    resolveA({ data: { roleName: 'ADMIN', permissions: [], scopeAdmin: true } })
    await flush()
    expect(mocks.getReceipts).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="receipt-list-error"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('B の受領者')
  })
})
