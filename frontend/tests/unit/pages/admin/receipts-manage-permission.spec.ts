import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useNuxtApp } from '#imports'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { nextTick } from 'vue'
import Page from '~/pages/admin/receipts.vue'
import { resolveReceiptManage } from '~/utils/receiptAccess'

/**
 * CMP-261208-1107: 領収書の管理画面（/admin/receipts）は「ADMIN と、RECEIPT_MANAGE を委譲された DEPUTY_ADMIN」だけが使う。
 *   - 委譲なしの DEPUTY_ADMIN には一覧 API を呼ばず「権限がありません」を出し、自分の領収書の画面へ案内する
 *   - RECEIPT_MANAGE を持つ DEPUTY_ADMIN・ADMIN には従来どおり一覧を出す
 *   - MEMBER は RECEIPT_MANAGE を持っていても管理者にしない（BE は DEPUTY_ADMIN のときだけ効かせる）
 *   - 権限の取得に失敗したら一覧 API を呼ばず、権限なしとも言わない（握りつぶさない）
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
  it('委譲なし DEPUTY_ADMIN には一覧 API を呼ばずに「権限がありません」を出し、自分の領収書の画面へ案内する', async () => {
    setScope(type, 'DEPUTY_ADMIN', ['MANAGE_SHIFTS'])
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.getReceipts).not.toHaveBeenCalled()
    const forbidden = wrapper.get('[data-testid="receipt-forbidden"]')
    const i18n = useNuxtApp().$i18n
    expect(forbidden.text()).toContain(i18n.t('receipt.list.forbidden.title'))
    expect(forbidden.text()).toContain(i18n.t('receipt.list.forbidden.message'))
    expect(forbidden.get('[data-testid="receipt-forbidden-my-receipts"]').attributes('href')).toBe('/me/payments/receipts')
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
  })
})
