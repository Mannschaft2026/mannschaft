import { beforeEach, describe, expect, it, vi } from 'vitest'

/** CMP-260909-2152 訂正履歴と「訂正の取消」の API クライアント。 */
const mockFetch = vi.fn()
vi.mock('~/composables/useApi', () => ({ useApi: () => mockFetch }))

const { useShiftBudgetApi } = await import('~/composables/useShiftBudgetApi')

const BASE = '/api/v1/shift-budget/allocations/4/monthly-closes/2026-06/corrections'

describe('useShiftBudgetApi（締め後訂正）', () => {
  beforeEach(() => mockFetch.mockReset())

  it('UI-9: listMonthlyCloseCorrections は page・size を付けて GET し data を返す', async () => {
    mockFetch.mockResolvedValueOnce({ data: { items: [], page: 1, size: 100, total: 101 } })
    const api = useShiftBudgetApi() as unknown as Record<string, (...a: unknown[]) => Promise<unknown>>
    const res = await api.listMonthlyCloseCorrections!(10, 4, '2026-06', 1, 100)
    expect(mockFetch).toHaveBeenCalledWith(`${BASE}?page=1&size=100`, { headers: { 'X-Organization-Id': '10' } })
    expect(res).toEqual({ items: [], page: 1, size: 100, total: 101 })
  })

  it('UI-4: reverseMonthlyCloseCorrection は reversals へ POST する', async () => {
    mockFetch.mockResolvedValueOnce({ data: { id: 'r1', kind: 'REVERSAL' } })
    const api = useShiftBudgetApi() as unknown as Record<string, (...a: unknown[]) => Promise<unknown>>
    const body = { command_id: 'cmd-1', expected_revision: 5, reason: '戻す' }
    const res = await api.reverseMonthlyCloseCorrection!(10, 4, '2026-06', 'corr-9', body)
    expect(mockFetch).toHaveBeenCalledWith(`${BASE}/corr-9/reversals`, {
      method: 'POST', headers: { 'X-Organization-Id': '10' }, body,
    })
    expect(res).toEqual({ id: 'r1', kind: 'REVERSAL' })
  })
})
