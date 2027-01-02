// @vitest-environment nuxt
/**
 * 試練: 受信者本人の確認通知の画面 `pages/confirmations/[id].vue`（CMP-261002-1602 PR2）。
 *
 * API: GET /api/v1/me/confirmable-notifications/{id}（MyConfirmableNotificationResponse・camelCase）
 *      POST /api/v1/me/confirmable-notifications/{id}/confirm（既存。confirmPersonalNotification）
 *
 * - AC1-1/1-2: チーム・組織の確認通知が 404 にならずに表示される（題名・本文・締切・スコープ・状態）
 * - AC1-3: 「確認する」で 204 → 確認済みの表示に変わる
 * - AC1-4: ログイン必須（既存の auth middleware）。受信者本人なら表示される
 * - AC1-5: 403/404/不正 ID は同じ表示（権限の有無・存在の有無を区別しない）。トーストも出さない
 * - AC1-6: CANCELLED/EXPIRED は表示し、確認ボタンは出さない
 * - AC1-7: actionUrl があれば関連ページへのリンクを出す
 * - AC1-11: 脱退などで confirm が 404 を返したら、同じ「見つかりません」表示にする
 * - 確認に成功したらベルのバッジ（useState('badge:notifCount')）を BE の未読件数に合わせる
 * - COMPLETED は締め切り済みの表示にし、route.params.id が変わったら取り直す
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { nextTick } from 'vue'
import ConfirmationPage from '~/pages/confirmations/[id].vue'
import type { MyConfirmableNotification } from '~/types/confirmable'

const mocks = await vi.hoisted(async () => {
  const { reactive } = await import('vue')
  return {
    getMyNotification: vi.fn(),
    confirmPersonalNotification: vi.fn(),
    getUnreadCount: vi.fn(),
    fetchInboxSummary: vi.fn(),
    captureQuiet: vi.fn(),
    handleApiError: vi.fn(),
    success: vi.fn(),
    error: vi.fn(),
    // route.params.id の変化（同じページコンポーネントのまま別の通知へ移る）を watch できるようリアクティブにする。
    route: reactive({ params: { id: '42' } as Record<string, string>, query: {}, path: '/confirmations/42', fullPath: '/confirmations/42' }),
  }
})

// auth middleware（未ログインなら /login）は AC1-4 の静的検査で確かめる。ここではログイン済みの画面として route だけ差し替える。
mockNuxtImport('useRoute', () => () => mocks.route)

mockNuxtImport('useConfirmableNotificationApi', () => () => ({
  getMyNotification: mocks.getMyNotification,
  confirmPersonalNotification: mocks.confirmPersonalNotification,
}))
mockNuxtImport('useNotificationApi', () => () => ({ getUnreadCount: mocks.getUnreadCount }))
mockNuxtImport('useInboxStore', () => () => ({ fetchSummary: mocks.fetchInboxSummary }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: mocks.captureQuiet }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError, handleError: mocks.handleApiError }))
mockNuxtImport('useNotification', () => () => ({ success: mocks.success, error: mocks.error }))

const httpError = (status: number) => Object.assign(new Error(`HTTP ${status}`), { statusCode: status, status })

function detail(overrides: Partial<MyConfirmableNotification> = {}): MyConfirmableNotification {
  return {
    id: 42,
    title: '避難訓練のお知らせ',
    body: '12/10 に避難訓練を行います。',
    priority: 'HIGH',
    status: 'ACTIVE',
    scopeType: 'TEAM',
    scopeId: 7,
    scopeName: 'チームA',
    deadlineAt: '2026-12-10T09:00:00+09:00',
    actionUrl: undefined,
    isConfirmed: false,
    confirmedAt: undefined,
    createdAt: '2026-12-01T09:00:00+09:00',
    ...overrides,
  }
}

const wrappers: VueWrapper[] = []
async function mountPage(id: string | number = 42) {
  mocks.route.params = { id: String(id) }
  mocks.route.path = `/confirmations/${id}`
  mocks.route.fullPath = mocks.route.path
  const wrapper = await mountSuspended(ConfirmationPage)
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  mocks.getMyNotification.mockReset().mockResolvedValue({ data: detail() })
  mocks.confirmPersonalNotification.mockReset().mockResolvedValue(undefined)
  mocks.getUnreadCount.mockReset().mockResolvedValue({ data: { unreadCount: 0 } })
  mocks.fetchInboxSummary.mockReset().mockResolvedValue(undefined)
  mocks.captureQuiet.mockReset()
  mocks.handleApiError.mockReset()
  mocks.success.mockReset()
  mocks.error.mockReset()
})
afterEach(async () => {
  for (const w of wrappers.splice(0)) w.unmount()
  await flushPromises()
})

describe('確認通知の画面（受信者）', () => {
  it('AC1-4: ログイン必須の既存 middleware（auth）を使い、PageHeader を使う', () => {
    const source = readFileSync(resolve(__dirname, '../../../../app/pages/confirmations/[id].vue'), 'utf-8')
    expect(source).toMatch(/middleware:\s*'auth'/)
    expect(source).toContain('<PageHeader')
  })

  it.each(['TEAM', 'ORGANIZATION'] as const)('AC1-1/1-2: %s の確認通知の題名・本文・締切・スコープ・状態を表示する', async (scopeType) => {
    mocks.getMyNotification.mockResolvedValueOnce({ data: detail({ scopeType, scopeName: scopeType === 'TEAM' ? 'チームA' : '組織B' }) })
    const wrapper = await mountPage()
    expect(mocks.getMyNotification).toHaveBeenCalledWith(42)
    expect(wrapper.get('[data-testid="confirmation-title"]').text()).toContain('避難訓練のお知らせ')
    expect(wrapper.get('[data-testid="confirmation-body"]').text()).toContain('12/10 に避難訓練を行います。')
    expect(wrapper.get('[data-testid="confirmation-deadline"]').text()).toMatch(/2026/)
    expect(wrapper.get('[data-testid="confirmation-scope"]').text()).toContain(scopeType === 'TEAM' ? 'チームA' : '組織B')
    expect(wrapper.find('[data-testid="confirmation-status"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="confirmation-confirm-button"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="confirmation-not-found"]').exists()).toBe(false)
  })

  it('スコープ名が無いときもスコープの種類は出し、締切が無いときは締切なしと出す', async () => {
    mocks.getMyNotification.mockResolvedValueOnce({ data: detail({ scopeName: undefined, deadlineAt: undefined }) })
    const wrapper = await mountPage()
    expect(wrapper.get('[data-testid="confirmation-scope"]').text().trim()).not.toBe('')
    expect(wrapper.find('[data-testid="confirmation-deadline"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="confirmation-deadline-none"]').exists()).toBe(true)
  })

  it('AC1-3: 「確認する」を押すと confirm を呼び、確認済みの表示に変わる', async () => {
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="confirmation-confirm-button"]').trigger('click')
    await flushPromises()
    expect(mocks.confirmPersonalNotification).toHaveBeenCalledWith(42)
    expect(wrapper.find('[data-testid="confirmation-confirm-button"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="confirmation-confirmed"]').exists()).toBe(true)
    expect(mocks.success).toHaveBeenCalledTimes(1)
  })

  it('確認済みなら確認ボタンを出さず、確認済みの表示を出す', async () => {
    mocks.getMyNotification.mockResolvedValueOnce({ data: detail({ isConfirmed: true, confirmedAt: '2026-12-02T10:00:00+09:00' }) })
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="confirmation-confirm-button"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="confirmation-confirmed"]').text()).toMatch(/2026/)
  })

  it.each([
    ['CANCELLED', 'confirmation-cancelled'],
    ['EXPIRED', 'confirmation-expired'],
  ] as const)('AC1-6: %s は内容を表示し、確認ボタンは出さない', async (status, testid) => {
    mocks.getMyNotification.mockResolvedValueOnce({ data: detail({ status }) })
    const wrapper = await mountPage()
    expect(wrapper.get('[data-testid="confirmation-title"]').text()).toContain('避難訓練のお知らせ')
    expect(wrapper.find(`[data-testid="${testid}"]`).exists()).toBe(true)
    expect(wrapper.find('[data-testid="confirmation-confirm-button"]').exists()).toBe(false)
  })

  it('AC1-5: 403 と 404 は同じ「見つかりません」表示で、トーストを出さず内容も出さない', async () => {
    mocks.getMyNotification.mockRejectedValueOnce(httpError(404))
    const notFound = await mountPage()
    const notFoundText = notFound.get('[data-testid="confirmation-not-found"]').text()
    mocks.getMyNotification.mockRejectedValueOnce(httpError(403))
    const forbidden = await mountPage()
    expect(forbidden.get('[data-testid="confirmation-not-found"]').text()).toBe(notFoundText)
    expect(notFoundText).not.toBe('')
    expect(forbidden.find('[data-testid="confirmation-title"]').exists()).toBe(false)
    expect(mocks.handleApiError).not.toHaveBeenCalled()
    expect(mocks.error).not.toHaveBeenCalled()
  })

  it.each(['abc', '0', '-3', '1.5'])('AC1-5: 不正な ID %s は API を呼ばず 404 と同じ表示にする', async (id) => {
    mocks.getMyNotification.mockRejectedValueOnce(httpError(404))
    const absent = (await mountPage(999)).get('[data-testid="confirmation-not-found"]').text()
    mocks.getMyNotification.mockClear()
    const wrapper = await mountPage(id)
    expect(mocks.getMyNotification).not.toHaveBeenCalled()
    expect(wrapper.get('[data-testid="confirmation-not-found"]').text()).toBe(absent)
  })

  it('5xx・通信断は「見つかりません」にせず再試行できるエラー表示にし、再試行で同じ取得を呼ぶ', async () => {
    mocks.getMyNotification.mockRejectedValueOnce(httpError(503))
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="confirmation-not-found"]').exists()).toBe(false)
    const errorState = wrapper.get('[data-testid="confirmation-load-error"]')
    await errorState.get('button').trigger('click')
    await flushPromises()
    expect(mocks.getMyNotification).toHaveBeenCalledTimes(2)
    expect(wrapper.get('[data-testid="confirmation-title"]').text()).toContain('避難訓練のお知らせ')
  })

  it('AC1-11: confirm が 404（脱退など）なら、トーストを出さず「見つかりません」表示にする', async () => {
    mocks.confirmPersonalNotification.mockRejectedValueOnce(httpError(404))
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="confirmation-confirm-button"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="confirmation-not-found"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="confirmation-title"]').exists()).toBe(false)
    expect(mocks.handleApiError).not.toHaveBeenCalled()
  })

  it('confirm がそれ以外で失敗したらエラーを知らせ、最新の状態を取り直す（期限切れになっていれば期限切れ表示）', async () => {
    mocks.confirmPersonalNotification.mockRejectedValueOnce(httpError(409))
    mocks.getMyNotification
      .mockResolvedValueOnce({ data: detail() })
      .mockResolvedValueOnce({ data: detail({ status: 'EXPIRED' }) })
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="confirmation-confirm-button"]').trigger('click')
    await flushPromises()
    expect(mocks.handleApiError).toHaveBeenCalledTimes(1)
    expect(mocks.getMyNotification).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="confirmation-expired"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="confirmation-confirm-button"]').exists()).toBe(false)
  })

  it('AC1-7: actionUrl がアプリ内パスなら関連ページへのリンクを出す', async () => {
    mocks.getMyNotification.mockResolvedValueOnce({ data: detail({ actionUrl: '/teams/team-a/circulation' }) })
    const wrapper = await mountPage()
    const link = wrapper.get('[data-testid="confirmation-related-link"]')
    expect(link.attributes('href')).toBe('/teams/team-a/circulation')
    expect(link.attributes('target')).toBeUndefined()
  })

  it('AC1-7: actionUrl が外部 URL なら別タブで開くリンクにする', async () => {
    mocks.getMyNotification.mockResolvedValueOnce({ data: detail({ actionUrl: 'https://example.com/doc' }) })
    const wrapper = await mountPage()
    const link = wrapper.get('[data-testid="confirmation-related-link"]')
    expect(link.attributes('href')).toBe('https://example.com/doc')
    expect(link.attributes('target')).toBe('_blank')
    expect(link.attributes('rel')).toContain('noopener')
  })

  it.each([undefined, 'javascript:alert(1)'])('actionUrl が無い・安全でない（%s）ときはリンクを出さない', async (actionUrl) => {
    mocks.getMyNotification.mockResolvedValueOnce({ data: detail({ actionUrl }) })
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="confirmation-related-link"]').exists()).toBe(false)
  })

  it('COMPLETED は締め切り済みの表示にし、確認ボタンは出さない', async () => {
    mocks.getMyNotification.mockResolvedValueOnce({ data: detail({ status: 'COMPLETED' }) })
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="confirmation-completed"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="confirmation-confirm-button"]').exists()).toBe(false)
  })

  it('route.params.id が変わったら、新しい ID で取り直して表示を入れ替える', async () => {
    const wrapper = await mountPage(42)
    expect(wrapper.get('[data-testid="confirmation-title"]').text()).toContain('避難訓練のお知らせ')
    mocks.getMyNotification.mockResolvedValueOnce({ data: detail({ id: 43, title: '別の確認通知' }) })
    mocks.route.params = { id: '43' }
    await nextTick()
    await flushPromises()
    expect(mocks.getMyNotification).toHaveBeenLastCalledWith(43)
    expect(wrapper.get('[data-testid="confirmation-title"]').text()).toContain('別の確認通知')
  })

  it('確認に成功したら、ベルのバッジを BE の未読件数に合わせる', async () => {
    const badge = useState<number>('badge:notifCount', () => 0)
    badge.value = 5
    mocks.getUnreadCount.mockResolvedValueOnce({ data: { unreadCount: 4 } })
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="confirmation-confirm-button"]').trigger('click')
    await flushPromises()
    expect(mocks.getUnreadCount).toHaveBeenCalledTimes(1)
    expect(badge.value).toBe(4)
    // 受信箱の未読数も減るので、受信箱のバッジの件数も取り直す（CMP-270101-0902）
    expect(mocks.fetchInboxSummary).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="confirmation-confirmed"]').exists()).toBe(true)
  })

  it('確認に失敗したときはベルのバッジに触れない', async () => {
    const badge = useState<number>('badge:notifCount', () => 0)
    badge.value = 5
    mocks.confirmPersonalNotification.mockRejectedValueOnce(httpError(404))
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="confirmation-confirm-button"]').trigger('click')
    await flushPromises()
    expect(mocks.getUnreadCount).not.toHaveBeenCalled()
    expect(mocks.fetchInboxSummary).not.toHaveBeenCalled()
    expect(badge.value).toBe(5)
  })

  it('取り直しの途中でログアウトしたら、後から届いた前の利用者の件数をベルへ書き戻さない（CMP-270101-0902）', async () => {
    const badge = useState<number>('badge:notifCount', () => 0)
    const authStore = useAuthStore()
    authStore.user = { id: 1, email: '', fullName: 'A', profileImageUrl: null }
    let complete!: (value: unknown) => void
    mocks.getUnreadCount.mockReturnValueOnce(new Promise((resolve) => { complete = resolve }))
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="confirmation-confirm-button"]').trigger('click')
    await flushPromises()
    expect(mocks.getUnreadCount).toHaveBeenCalledTimes(1)
    authStore.user = null
    badge.value = 0
    complete({ data: { unreadCount: 7 } })
    await flushPromises()
    expect(badge.value).toBe(0)
  })

  it('バッジの取り直しに失敗しても、確認済みの表示は崩さず、静かに記録する', async () => {
    mocks.getUnreadCount.mockRejectedValueOnce(httpError(503))
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="confirmation-confirm-button"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="confirmation-confirmed"]').exists()).toBe(true)
    expect(mocks.captureQuiet).toHaveBeenCalledTimes(1)
    expect(mocks.handleApiError).not.toHaveBeenCalled()
  })

  it.each(['confirmation-title', 'confirmation-scope', 'confirmation-body'])(
    '利用者入力の長い文字列（%s）は PageHeader と同じ折り返し（overflow-wrap と hyphens:auto）を持つ',
    async (testid) => {
      const wrapper = await mountPage()
      const cls = wrapper.get(`[data-testid="${testid}"]`).classes()
      expect(cls).toContain('[overflow-wrap:break-word]')
      expect(cls).toContain('[hyphens:auto]')
    },
  )
})
