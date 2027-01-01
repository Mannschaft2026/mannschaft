import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { RECRUITMENT_MANAGE_PERSONAS } from '../../../tests/fixtures/recruitmentManagePersonas'
import ListingDetailPage from './[id].vue'

/**
 * 募集詳細の管理操作（取り下げ・参加者管理）の出し分け（CMP-261217-1436 FE）。
 *
 * チーム・組織の募集は、作成者かどうかではなく、BE の募集管理の門を通る人だけに管理操作を出す。
 * 詳細画面はスコープの slug を持たないため、門と同じ判定の管理 API（配信対象の取得）の成否で判定する:
 * 門を通る人は 200、在籍者で権限なし・公開中の募集の部外者は 403、非公開の募集の部外者は 404（F03.11 §9.1）。
 * 個人札（PERSONAL）は従来どおり作成者本人だけに出す。
 */
const ME = 42
const { getListing, getDistributionTargets, listListingParticipants } = vi.hoisted(() => ({
  getListing: vi.fn(),
  getDistributionTargets: vi.fn(),
  listListingParticipants: vi.fn(),
}))
mockNuxtImport('useRecruitmentApi', () => () => ({
  getListing,
  getDistributionTargets,
  listListingParticipants,
  listMyActiveParticipations: vi.fn().mockResolvedValue({ data: [] }),
}))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { id: '1' }, path: '/recruitment-listings/1', query: {} }))
mockNuxtImport('useAuthStore', () => () => ({ user: { id: ME }, currentUser: { id: ME }, isAuthenticated: true }))

function httpError(statusCode: number, code?: string) {
  return Object.assign(new Error(`HTTP ${statusCode}`), {
    name: 'FetchError', statusCode, data: code ? { error: { code } } : undefined,
  })
}

function listing(overrides: Record<string, unknown>) {
  return {
    id: 1, title: 'ttl', description: null, status: 'OPEN', participationType: 'INDIVIDUAL',
    scopeType: 'TEAM', scopeId: '3',
    startAt: '2027-02-01T10:00:00Z', endAt: '2027-02-01T12:00:00Z', applicationDeadline: '2027-01-31T10:00:00Z',
    capacity: 5, confirmedCount: 0, waitlistCount: 0, location: null, paymentEnabled: false, price: null,
    visibility: 'PUBLIC', createdBy: 999, ...overrides,
  }
}

const CANCEL = '[data-testid="recruitment-listing-cancel"]'
const stubs = {
  RecruitmentParticipantManager: { template: '<div data-testid="participant-manager" />' },
  RecruitmentApplicationButton: true,
}

async function mountPage() {
  const w = await mountSuspended(ListingDetailPage, { global: { stubs } })
  await flushPromises()
  return w
}

beforeEach(() => {
  getListing.mockReset()
  getDistributionTargets.mockReset()
  listListingParticipants.mockReset().mockResolvedValue({ data: [] })
})

describe.each(RECRUITMENT_MANAGE_PERSONAS)('募集詳細の管理操作: $label', (persona) => {
  function gateResponse() {
    if (persona.manage) getDistributionTargets.mockResolvedValue({ data: [] })
    else getDistributionTargets.mockRejectedValue(httpError(403, 'COMMON_002'))
  }

  it.each(['TEAM', 'ORGANIZATION'] as const)('%s の公開中の募集（作成者ではない）: 取り下げと参加者管理は管理できる人だけに出す', async (scopeType) => {
    getListing.mockResolvedValue({ data: listing({ scopeType, createdBy: 999 }) })
    gateResponse()
    const w = await mountPage()
    expect(w.find(CANCEL).exists()).toBe(persona.manage)
    expect(w.find('[data-testid="participant-manager"]').exists()).toBe(persona.manage)
    w.unmount()
  })

  it.each(['TEAM', 'ORGANIZATION'] as const)('%s の公開中の募集（自分が作成者）: 権限を失った作成者には管理操作を出さない', async (scopeType) => {
    getListing.mockResolvedValue({ data: listing({ scopeType, createdBy: ME }) })
    gateResponse()
    const w = await mountPage()
    expect(w.find(CANCEL).exists()).toBe(persona.manage)
    expect(w.find('[data-testid="participant-manager"]').exists()).toBe(persona.manage)
    w.unmount()
  })
})

describe('募集詳細の管理操作: 判定の取得失敗と個人札', () => {
  it('非公開の募集の部外者（404）には管理操作を出さず、エラーも出さない', async () => {
    getListing.mockResolvedValue({ data: listing({ visibility: 'FRIEND_TEAMS_ONLY' }) })
    getDistributionTargets.mockRejectedValue(httpError(404, 'RECRUITMENT_001'))
    const w = await mountPage()
    expect(w.find(CANCEL).exists()).toBe(false)
    expect(w.find('[data-testid="participant-manager"]').exists()).toBe(false)
    expect(w.find('[data-testid="recruitment-manage-access-error"]').exists()).toBe(false)
    w.unmount()
  })

  it('判定の取得が 500 で失敗したら、管理操作を出さずに再読み込みを出し、再読み込みで取れたら出す', async () => {
    getListing.mockResolvedValue({ data: listing({}) })
    getDistributionTargets.mockRejectedValueOnce(httpError(500)).mockResolvedValue({ data: [] })
    const w = await mountPage()
    expect(w.find(CANCEL).exists()).toBe(false)
    const state = w.find('[data-testid="recruitment-manage-access-error"]')
    expect(state.exists()).toBe(true)
    await w.find('[data-testid="recruitment-manage-access-error-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="recruitment-manage-access-error"]').exists()).toBe(false)
    expect(w.find(CANCEL).exists()).toBe(true)
    w.unmount()
  })

  it('個人札は従来どおり作成者本人だけに取り下げと参加者管理を出す（管理 API は呼ばない）', async () => {
    getListing.mockResolvedValue({ data: listing({ scopeType: 'PERSONAL', scopeId: String(ME), createdBy: ME }) })
    const w = await mountPage()
    expect(w.find(CANCEL).exists()).toBe(true)
    expect(w.find('[data-testid="participant-manager"]').exists()).toBe(true)
    expect(getDistributionTargets).not.toHaveBeenCalled()
    w.unmount()
  })

  it('個人札で作成者ではない人には出さない', async () => {
    getListing.mockResolvedValue({ data: listing({ scopeType: 'PERSONAL', scopeId: '7', createdBy: 7 }) })
    const w = await mountPage()
    expect(w.find(CANCEL).exists()).toBe(false)
    expect(w.find('[data-testid="participant-manager"]').exists()).toBe(false)
    w.unmount()
  })
})
