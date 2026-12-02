import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import BatchesPage from '~/pages/system-admin/batches.vue'

/**
 * CMP-260922-2045 第2陣 G4 の根治テスト。
 *
 * `pages/system-admin/batches.vue` はバッチ一覧の取得失敗時にトーストは出すものの、
 * `batches` を空配列にリセットするだけで「バッチが登録されていません」の空状態へ
 * 落ちていた。エラー専用状態（DashboardErrorState / batches-error-state）で修正した。
 *
 * 検証観点:
 *   BA-001 取得失敗時に batches-error-state が描画される
 *   BA-002（対照）取得成功・0件時はエラー状態を出さない
 */

const routeState = vi.hoisted(() => ({ query: {} as Record<string, string> }))
// ページ側の middleware（auth / system-admin）が route 指定の遷移でクエリを落とすため、useRoute を差し替えて ?job= を与える
mockNuxtImport('useRoute', () => () => ({ query: routeState.query }))

const listBatches = vi.fn()
const getStatus = vi.fn()
const getHistory = vi.fn()

vi.mock('~/composables/useSystemAdminBatchApi', () => ({
  useSystemAdminBatchApi: () => ({
    listBatches,
    trigger: vi.fn(),
    getStatus,
    getHistory,
  }),
}))

const notificationMock = { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }
vi.mock('~/composables/useNotification', () => ({ useNotification: () => notificationMock }))

beforeAll(async () => {
  listBatches.mockResolvedValue({ data: [] })
  const warmup = await mountSuspended(BatchesPage)
  warmup.unmount()
})

describe('pages/system-admin/batches.vue — 取得失敗時のエラー状態', () => {
  beforeEach(() => {
    listBatches.mockReset()
    notificationMock.error.mockClear()
  })

  it('BA-001: 取得失敗時に batches-error-state が描画される', async () => {
    listBatches.mockRejectedValue(new Error('network error'))
    const wrapper = await mountSuspended(BatchesPage)
    await flushMicrotasks()

    expect(wrapper.find('[data-testid="batches-error-state"]').exists()).toBe(true)
  })

  it('BA-002（対照）: 取得成功・0件時はエラー状態を出さない', async () => {
    listBatches.mockResolvedValue({ data: [] })
    const wrapper = await mountSuspended(BatchesPage)
    await flushMicrotasks()

    expect(wrapper.find('[data-testid="batches-error-state"]').exists()).toBe(false)
  })

  it('BA-003: 再試行は初回と同じ load() を呼ぶ', async () => {
    listBatches.mockRejectedValueOnce(new Error('network error'))
    listBatches.mockResolvedValueOnce({ data: [] })
    const wrapper = await mountSuspended(BatchesPage)
    await flushMicrotasks()

    expect(wrapper.find('[data-testid="batches-error-state"]').exists()).toBe(true)
    await wrapper.find('[data-testid="batches-error-state-retry"]').trigger('click')
    await flushMicrotasks()

    expect(listBatches).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="batches-error-state"]').exists()).toBe(false)
  })
})

describe('pages/system-admin/batches.vue — 通知の遷移先 ?job= と詳細', () => {
  const sample = { name: 'sample', description: 'd', schedulerLockName: null, lastStatus: null, lastStartedAt: null }

  beforeEach(() => {
    routeState.query = {}
    listBatches.mockReset()
    getStatus.mockReset()
    getHistory.mockReset()
    getHistory.mockResolvedValue({ data: [], meta: { total: 0, page: 0, size: 10, totalPages: 0 } })
    vi.spyOn(console, 'error').mockImplementation(() => {})
  })

  it('BA-004: ?job= で来て一覧取得が初回失敗しても、再試行で一覧が戻った時点で対象バッチの詳細が開く', async () => {
    routeState.query = { job: 'sample' }
    listBatches.mockRejectedValueOnce(new Error('network error'))
    listBatches.mockResolvedValueOnce({ data: [sample] })
    getStatus.mockResolvedValue({ data: { name: 'sample', lastJobLog: null } })
    const wrapper = await mountSuspended(BatchesPage)
    await flushMicrotasks()
    expect(getStatus).not.toHaveBeenCalled()

    await wrapper.find('[data-testid="batches-error-state-retry"]').trigger('click')
    await vi.waitFor(() => expect(getStatus).toHaveBeenCalledWith('sample'), { timeout: 5000 })
  })

  it('BA-005: ?job= が未登録のバッチ名なら詳細は開かない', async () => {
    routeState.query = { job: 'nope' }
    listBatches.mockResolvedValue({ data: [sample] })
    await mountSuspended(BatchesPage)
    await flushMicrotasks()

    expect(getStatus).not.toHaveBeenCalled()
  })

  it('BA-006: /status だけ失敗したら、エラーを表示し「実行履歴がありません」とは出さない', async () => {
    routeState.query = { job: 'sample' }
    listBatches.mockResolvedValue({ data: [sample] })
    getStatus.mockRejectedValue(new Error('status down'))
    const wrapper = await mountSuspended(BatchesPage)
    await flushMicrotasks()

    // 詳細ダイアログは teleport されるため、描画の根拠となるページ状態を直接見る
    const state = wrapper.vm as unknown as { detailStatusError: boolean; detailLog: unknown }
    await vi.waitFor(() => expect(state.detailStatusError).toBe(true), { timeout: 5000 })
    expect(getStatus).toHaveBeenCalledWith('sample')
    expect(state.detailLog).toBeNull()
  })
})

async function flushMicrotasks() {
  for (let i = 0; i < 5; i++) {
    await Promise.resolve()
  }
}
