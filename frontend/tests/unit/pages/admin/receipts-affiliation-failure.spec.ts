import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { nextTick } from 'vue'
import Page from '~/pages/admin/receipts.vue'

/**
 * CMP-261208-1107（受け入れ条件⑥の実機E2Eで見つかった欠陥）:
 * ADMIN が /admin/receipts を開いたとき、所属一覧（/api/v1/me/teams・/api/v1/me/organizations）の取得が失敗しても、
 * 入口ガード（実物の useAdminScopeGuard）が「権限なし」と断定して /dashboard へ追い出さないこと。
 * 画面には権限を確認できなかった旨のエラーが残り、一覧 API は呼ばない。
 * 対照: 取得に成功して所属が無い（他テナント）なら従来どおり追い出す。
 */
vi.setConfig({ testTimeout: 30000 })

const mocks = vi.hoisted(() => ({
  getReceipts: vi.fn(),
  api: vi.fn(),
  navigateTo: vi.fn(),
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
mockNuxtImport('navigateTo', () => mocks.navigateTo)
mockNuxtImport('useErrorHandler', () => () => ({
  handleApiError: mocks.handleApiError,
  handleError: vi.fn(),
  resolveMessage: vi.fn(),
  getFieldErrors: vi.fn(() => ({})),
}))

async function flush() {
  for (let round = 0; round < 3; round++) {
    for (let i = 0; i < 10; i++) await Promise.resolve()
    await new Promise(resolve => setTimeout(resolve, 0))
    await nextTick()
  }
}

beforeEach(() => {
  mocks.getReceipts.mockReset().mockResolvedValue({ data: [], meta: { total: 0 } })
  mocks.api.mockReset()
  mocks.navigateTo.mockReset()
  mocks.handleApiError.mockReset()
})

describe.each(['team', 'organization'] as const)('pages/admin/receipts.vue [%s] — 所属一覧の取得失敗', (type) => {
  function prepare(outcome: 'fail' | 'not-member') {
    useScopeStore().current = { type, id: '5', name: 'スコープA' }
    const teamStore = useTeamStore()
    const organizationStore = useOrganizationStore()
    teamStore.myTeams = []
    organizationStore.myOrganizations = []
    const other = { id: 99, slug: 'other', name: '他', nickname1: null, iconUrl: null, role: 'ADMIN', memberCount: 1 }
    const result = async () => {
      if (outcome === 'fail') return { ok: false as const, error: new Error('503') }
      teamStore.myTeams = type === 'team' ? [{ ...other, template: 'DEFAULT' }] : []
      organizationStore.myOrganizations = type === 'organization' ? [{ ...other, orgType: 'COMMUNITY' }] : []
      return { ok: true as const }
    }
    const teamFetch = vi.spyOn(teamStore, 'fetchMyTeamsShared').mockImplementation(result)
    const orgFetch = vi.spyOn(organizationStore, 'fetchMyOrganizationsWithResult').mockImplementation(result)
    mocks.api.mockImplementation((url: string) => Promise.reject(new Error(`unexpected ${url}`)))
    return () => {
      teamFetch.mockRestore()
      orgFetch.mockRestore()
    }
  }

  it('取得に失敗しても /dashboard へ追い出さず、権限を確認できなかったエラーを出したままにする', async () => {
    const restore = prepare('fail')
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.navigateTo).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="receipt-permission-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="receipt-forbidden"]').exists()).toBe(false)
    expect(mocks.getReceipts).not.toHaveBeenCalled()
    // 少し待ってもエラー表示のまま（後から追い出されない）
    await new Promise(resolve => setTimeout(resolve, 50))
    await flush()
    expect(mocks.navigateTo).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="receipt-permission-error"]').exists()).toBe(true)
    restore()
  })

  it('対照: 取得に成功して所属が無ければ従来どおり /dashboard へ戻す', async () => {
    const restore = prepare('not-member')
    await mountSuspended(Page)
    await flush()
    expect(mocks.navigateTo).toHaveBeenCalledWith('/dashboard')
    expect(mocks.getReceipts).not.toHaveBeenCalled()
    restore()
  })
})
