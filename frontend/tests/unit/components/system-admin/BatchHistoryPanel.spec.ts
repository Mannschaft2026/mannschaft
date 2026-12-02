import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import BatchHistoryPanel from '~/components/system-admin/BatchHistoryPanel.vue'

/**
 * CMP-260910-1608 AC5: バッチ詳細の実行履歴パネル（成功・失敗を含む履歴のページング）。
 *
 *   BH-001 履歴（成功・失敗）が新しい順にそのまま表示される
 *   BH-002 次ページ・前ページへ遷移する（page は 0 始まりで API へ渡る）
 *   BH-003 0 件は空表示（エラー表示にならない）
 *   BH-004 取得失敗は握りつぶさずエラー表示し、再試行で回復する
 *   BH-005 最初のページでは「前へ」、最後のページでは「次へ」が無効
 */

const getHistory = vi.fn()

vi.mock('~/composables/useSystemAdminBatchApi', () => ({
  useSystemAdminBatchApi: () => ({
    listBatches: vi.fn(),
    trigger: vi.fn(),
    getStatus: vi.fn(),
    getHistory,
  }),
}))

function row(id: number, status: string, errorMessage: string | null = null) {
  return {
    id,
    jobName: 'sample',
    status,
    startedAt: '2026-12-01T03:00:00',
    finishedAt: '2026-12-01T03:00:05',
    processedCount: id,
    errorMessage,
    createdAt: '2026-12-01T03:00:00',
  }
}

function pageOf(rows: ReturnType<typeof row>[], page: number, total: number, totalPages: number) {
  return { data: rows, meta: { total, page, size: 10, totalPages } }
}

async function flush() {
  for (let i = 0; i < 8; i++) {
    await Promise.resolve()
  }
}

beforeAll(async () => {
  getHistory.mockResolvedValue(pageOf([], 0, 0, 0))
  const warmup = await mountSuspended(BatchHistoryPanel, { props: { batchName: 'sample' } })
  warmup.unmount()
})

describe('components/system-admin/BatchHistoryPanel.vue', () => {
  beforeEach(() => {
    getHistory.mockReset()
  })

  it('BH-001: 成功・失敗を含む履歴を表示する（失敗はエラーメッセージも出る）', async () => {
    getHistory.mockResolvedValue(pageOf([row(3, 'SUCCESS'), row(2, 'FAILED', 'boom'), row(1, 'RUNNING')], 0, 3, 1))
    const wrapper = await mountSuspended(BatchHistoryPanel, { props: { batchName: 'sample' } })
    await flush()

    expect(getHistory).toHaveBeenCalledWith('sample', 0, 10)
    const rows = wrapper.findAll('[data-testid="batch-history-row"]')
    expect(rows).toHaveLength(3)
    expect(rows[1]!.text()).toContain('boom')
    expect(wrapper.find('[data-testid="batch-history-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="batch-history-empty"]').exists()).toBe(false)
  })

  it('BH-002: 次ページ・前ページへ遷移できる', async () => {
    getHistory.mockResolvedValueOnce(pageOf([row(20, 'SUCCESS')], 0, 12, 2))
    getHistory.mockResolvedValueOnce(pageOf([row(2, 'FAILED', 'old failure')], 1, 12, 2))
    getHistory.mockResolvedValueOnce(pageOf([row(20, 'SUCCESS')], 0, 12, 2))
    const wrapper = await mountSuspended(BatchHistoryPanel, { props: { batchName: 'sample' } })
    await flush()

    await wrapper.find('[data-testid="batch-history-next"]').trigger('click')
    await flush()
    expect(getHistory).toHaveBeenLastCalledWith('sample', 1, 10)
    expect(wrapper.text()).toContain('old failure')

    await wrapper.find('[data-testid="batch-history-prev"]').trigger('click')
    await flush()
    expect(getHistory).toHaveBeenLastCalledWith('sample', 0, 10)
  })

  it('BH-003: 0 件は空表示でエラーにならない', async () => {
    getHistory.mockResolvedValue(pageOf([], 0, 0, 0))
    const wrapper = await mountSuspended(BatchHistoryPanel, { props: { batchName: 'sample' } })
    await flush()

    expect(wrapper.find('[data-testid="batch-history-empty"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="batch-history-error"]').exists()).toBe(false)
  })

  it('BH-004: 取得失敗はエラー表示（空表示ではない）で、再試行で回復する', async () => {
    const spy = vi.spyOn(console, 'error').mockImplementation(() => {})
    getHistory.mockRejectedValueOnce(new Error('network error'))
    getHistory.mockResolvedValueOnce(pageOf([row(1, 'SUCCESS')], 0, 1, 1))
    const wrapper = await mountSuspended(BatchHistoryPanel, { props: { batchName: 'sample' } })
    await flush()

    expect(wrapper.find('[data-testid="batch-history-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="batch-history-empty"]').exists()).toBe(false)

    await wrapper.find('[data-testid="batch-history-retry"]').trigger('click')
    await flush()
    expect(wrapper.find('[data-testid="batch-history-error"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-testid="batch-history-row"]')).toHaveLength(1)
    spy.mockRestore()
  })

  it('BH-006: 次ページの取得に失敗したら、再試行は失敗したページを取り直す（1ページ目に戻らない）', async () => {
    const spy = vi.spyOn(console, 'error').mockImplementation(() => {})
    getHistory.mockResolvedValueOnce(pageOf([row(20, 'SUCCESS')], 0, 12, 2))
    getHistory.mockRejectedValueOnce(new Error('network error'))
    getHistory.mockResolvedValueOnce(pageOf([row(2, 'FAILED', 'old failure')], 1, 12, 2))
    const wrapper = await mountSuspended(BatchHistoryPanel, { props: { batchName: 'sample' } })
    await flush()

    await wrapper.find('[data-testid="batch-history-next"]').trigger('click')
    await flush()
    expect(wrapper.find('[data-testid="batch-history-error"]').exists()).toBe(true)

    await wrapper.find('[data-testid="batch-history-retry"]').trigger('click')
    await flush()
    expect(getHistory).toHaveBeenLastCalledWith('sample', 1, 10)
    expect(wrapper.text()).toContain('old failure')
    spy.mockRestore()
  })

  it('BH-005: 最初のページでは「前へ」、最後のページでは「次へ」が無効', async () => {
    getHistory.mockResolvedValue(pageOf([row(1, 'SUCCESS')], 0, 1, 1))
    const wrapper = await mountSuspended(BatchHistoryPanel, { props: { batchName: 'sample' } })
    await flush()

    expect(wrapper.find('[data-testid="batch-history-prev"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="batch-history-next"]').attributes('disabled')).toBeDefined()
  })
})
