import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'
import CommitteeDetailPage from '~/pages/committees/[id]/index.vue'

/**
 * CMP-260922-2045 第2陣 G3 の根治テスト。
 *
 * `pages/committees/[id]/index.vue` は委員会詳細取得が失敗すると `committee` が
 * null のまま `v-else-if="committee"` が false になり、何も描画しない空白画面に
 * 落ちていた（権限エラー・通信断が「存在しない」と見分けがつかない）。
 * エラー専用状態（DashboardErrorState / committee-detail-error-state）で修正した。
 *
 * 検証観点:
 *   CDT-001 取得失敗時に committee-detail-error-state が描画される
 *   CDT-002（対照）取得成功時は委員会名が表示され、エラー状態は出ない
 *   CDT-003 再試行は初回と同じ取得処理（loadData: getCommittee + listMembers）を呼ぶ
 *   CDT-004 メンバー欄が BE 契約（displayName / avatarUrl 付き）で TypeError なく描画される（CMP-260930-1534）
 *   CDT-005〜008 403/404 は同じ専用の案内（再試行・トーストなし）、5xx・通信断は汎用エラー＋再試行（CMP-261014-1426）
 */

const getCommittee = vi.fn()
const listMembers = vi.fn()
const listInvitations = vi.fn()
const handleApiError = vi.fn()

mockNuxtImport('useRoute', () => () => ({ params: { id: '1' } }))
mockNuxtImport('useCommitteeApi', () => () => ({
  getCommittee,
  listMembers,
  transitionStatus: vi.fn(),
  removeMember: vi.fn(),
  leaveCommittee: vi.fn(),
}))
mockNuxtImport('useCommitteeInvitationApi', () => () => ({
  listInvitations,
  sendInvitations: vi.fn(),
  cancelInvitation: vi.fn(),
}))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo') }))

const committeeData = {
  id: 1,
  name: 'テスト委員会',
  description: null,
  status: 'ACTIVE',
  purposeTag: null,
  startDate: null,
  endDate: null,
  myRole: 'MEMBER',
}

beforeAll(async () => {
  getCommittee.mockResolvedValue({ data: committeeData })
  listMembers.mockResolvedValue({ data: [] })
  listInvitations.mockResolvedValue({ data: [] })
  const warmup = await mountSuspended(CommitteeDetailPage)
  warmup.unmount()
})

describe('pages/committees/[id]/index.vue — 取得失敗時のエラー状態', () => {
  beforeEach(() => {
    getCommittee.mockReset()
    listMembers.mockReset()
    handleApiError.mockReset()
  })

  it('CDT-001: 取得失敗時に committee-detail-error-state が描画される', async () => {
    getCommittee.mockRejectedValue(new Error('network error'))
    listMembers.mockResolvedValue({ data: [] })
    const wrapper = await mountSuspended(CommitteeDetailPage)
    await flushMicrotasks()

    expect(wrapper.find('[data-testid="committee-detail-error-state"]').exists()).toBe(true)
  })

  it('CDT-002（対照）: 取得成功時は委員会名が表示されエラー状態は出ない', async () => {
    getCommittee.mockResolvedValue({ data: committeeData })
    listMembers.mockResolvedValue({ data: [] })
    const wrapper = await mountSuspended(CommitteeDetailPage)
    await flushMicrotasks()

    expect(wrapper.find('[data-testid="committee-detail-error-state"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('テスト委員会')
  })

  it('CDT-003: 再試行は初回と同じ取得処理（loadData）を呼ぶ', async () => {
    getCommittee.mockRejectedValueOnce(new Error('network error'))
    listMembers.mockResolvedValue({ data: [] })
    const wrapper = await mountSuspended(CommitteeDetailPage)
    await flushMicrotasks()
    expect(wrapper.find('[data-testid="committee-detail-error-state"]').exists()).toBe(true)

    getCommittee.mockResolvedValueOnce({ data: committeeData })
    const callsBefore = listMembers.mock.calls.length
    await wrapper.find('[data-testid="committee-detail-error-state-retry"]').trigger('click')
    await flushMicrotasks()

    expect(listMembers.mock.calls.length).toBe(callsBefore + 1)
    expect(wrapper.find('[data-testid="committee-detail-error-state"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('テスト委員会')
  })

  it('CDT-005: 不存在（404）と権限なし（403）は同じ専用の案内にし、再試行もトーストも出さない', async () => {
    const selector = '[data-testid="committee-detail-error-state"]'
    const notFound = await mountFailing(httpError(404, 'COMMITTEE_001'))
    const forbidden = await mountFailing(httpError(403, 'COMMON_002'))

    expect(notFound.get(selector).html()).toBe(forbidden.get(selector).html())
    expect(notFound.find(`${selector} .pi-search`).exists()).toBe(true)
    expect(notFound.find('[data-testid="committee-detail-error-state-retry"]').exists()).toBe(false)
    expect(handleApiError).not.toHaveBeenCalled()
  })

  it.each([
    ['500', httpError(500), '.pi-exclamation-circle'],
    ['通信断', Object.assign(new Error('Failed to fetch'), { name: 'FetchError' }), '.pi-wifi'],
  ])('CDT-006: %s は再試行つきのエラー表示にする', async (_, error, icon) => {
    const wrapper = await mountFailing(error)

    expect(wrapper.find(`[data-testid="committee-detail-error-state"] ${icon}`).exists()).toBe(true)
    expect(wrapper.find('[data-testid="committee-detail-error-state-retry"]').exists()).toBe(true)
    expect(handleApiError).toHaveBeenCalledTimes(1)
  })

  it('CDT-007: 機能の閉鎖（FEATURE_GATE_001）は閉鎖表示にする', async () => {
    const wrapper = await mountFailing(httpError(403, 'FEATURE_GATE_001'))

    expect(wrapper.find('[data-testid="committee-detail-error-state"] .pi-ban').exists()).toBe(true)
    expect(wrapper.find('[data-testid="committee-detail-error-state-retry"]').exists()).toBe(false)
  })

  it('CDT-004: メンバーの表示名が描画され、アバター未設定でも頭文字フォールバックで落ちない', async () => {
    getCommittee.mockResolvedValue({ data: committeeData })
    listMembers.mockResolvedValue({
      data: [
        { userId: 10, displayName: '山田太郎', avatarUrl: null, role: 'CHAIR', joinedAt: '2026-10-01T00:00:00', leftAt: null, invitedBy: null },
        { userId: 11, displayName: '佐藤花子', avatarUrl: 'https://example.com/a.png', role: 'MEMBER', joinedAt: '2026-10-01T00:00:00', leftAt: null, invitedBy: 10 },
      ],
    })
    const wrapper = await mountSuspended(CommitteeDetailPage)
    await flushMicrotasks()

    expect(wrapper.find('[data-testid="committee-detail-error-state"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('山田太郎')
    expect(wrapper.text()).toContain('佐藤花子')
  })
})

async function mountFailing(error: unknown) {
  getCommittee.mockRejectedValue(error)
  const wrapper = await mountSuspended(CommitteeDetailPage)
  await flushMicrotasks()
  return wrapper
}

const httpError = (statusCode: number, code?: string) =>
  Object.assign(new Error(String(statusCode)), { statusCode, data: { error: { code } } })

async function flushMicrotasks() {
  for (let i = 0; i < 5; i++) {
    await Promise.resolve()
  }
}
