// @vitest-environment node
import { beforeEach, describe, expect, it, vi } from 'vitest'

/**
 * CMP-261204-1816 AC-6・AC-7: useChartApi が BE の受け口どおりに送る。
 *   - ピンは PinChartRequest（{ isPinned }・@NotNull）を必ず本文に入れる（旧実装は本文なしで 400）
 *   - 写真は multipart の `photo_type`（BE の @RequestParam 名）で送る（旧実装は photoType で 400）
 *   - 共有は ShareChartRequest（{ isSharedToCustomer }）
 *   - 一覧のクエリ名は BE（customerUserId / staffUserId / visitDateFrom / visitDateTo / keyword）に合わせる
 */
const mockApi = vi.fn()
vi.mock('~/composables/useApi', () => ({ useApi: () => mockApi }))
const { useChartApi } = await import('~/composables/useChartApi')

describe('useChartApi — BE の受け口との一致', () => {
  beforeEach(() => {
    mockApi.mockReset()
    mockApi.mockResolvedValue({ data: {} })
  })

  it('CMP-261207-0105: 担当者候補は GET /api/v1/teams/{teamId}/charts/staff-candidates', async () => {
    await useChartApi().listStaffCandidates('team-a')
    expect(mockApi).toHaveBeenCalledWith('/api/v1/teams/team-a/charts/staff-candidates')
  })

  it('AC-6: ピン留めは { isPinned } を本文に入れて PATCH する', async () => {
    await useChartApi().togglePin('team-a', 7, true)
    expect(mockApi).toHaveBeenCalledWith('/api/v1/teams/team-a/charts/7/pin', {
      method: 'PATCH',
      body: { isPinned: true },
    })
    await useChartApi().togglePin('team-a', 7, false)
    expect(mockApi).toHaveBeenLastCalledWith('/api/v1/teams/team-a/charts/7/pin', {
      method: 'PATCH',
      body: { isPinned: false },
    })
  })

  it('AC-7: 写真は multipart の photo_type で送る（photoType は送らない）', async () => {
    const file = new File(['x'], 'a.png', { type: 'image/png' })
    await useChartApi().uploadPhoto('team-a', 7, file, 'BEFORE')
    const [url, options] = mockApi.mock.calls[0]!
    expect(url).toBe('/api/v1/teams/team-a/charts/7/photos')
    expect(options.method).toBe('POST')
    const form = options.body as FormData
    expect(form.get('photo_type')).toBe('BEFORE')
    expect(form.has('photoType')).toBe(false)
    expect(form.get('file')).toBeInstanceOf(File)
  })

  it('AC-5b: 共有は { isSharedToCustomer } を本文に入れて PATCH する', async () => {
    await useChartApi().share('team-a', 7, true)
    expect(mockApi).toHaveBeenCalledWith('/api/v1/teams/team-a/charts/7/share', {
      method: 'PATCH',
      body: { isSharedToCustomer: true },
    })
  })

  it('一覧のクエリ名は BE に合わせる（旧名 staffId / clientName / dateFrom / dateTo を送らない）', async () => {
    await useChartApi().list('team-a', {
      page: 1,
      size: 20,
      customerUserId: 10,
      staffUserId: 2,
      visitDateFrom: '2026-08-01',
      visitDateTo: '2026-08-31',
      isSharedToCustomer: true,
      keyword: 'k',
    })
    const url = String(mockApi.mock.calls[0]![0])
    const query = new URLSearchParams(url.split('?')[1])
    expect(url.startsWith('/api/v1/teams/team-a/charts?')).toBe(true)
    expect(Object.fromEntries(query)).toEqual({
      page: '1',
      size: '20',
      customerUserId: '10',
      staffUserId: '2',
      visitDateFrom: '2026-08-01',
      visitDateTo: '2026-08-31',
      isSharedToCustomer: 'true',
      keyword: 'k',
    })
  })

  it('作成は POST、更新は PUT で本文をそのまま送る', async () => {
    const createBody = { customerUserId: 10, visitDate: '2026-08-20' }
    await useChartApi().create('team-a', createBody)
    expect(mockApi).toHaveBeenCalledWith('/api/v1/teams/team-a/charts', { method: 'POST', body: createBody })

    const updateBody = { visitDate: '2026-08-20', version: 3, staffUserId: 2 }
    await useChartApi().update('team-a', 7, updateBody)
    expect(mockApi).toHaveBeenLastCalledWith('/api/v1/teams/team-a/charts/7', { method: 'PUT', body: updateBody })
  })

  it('CMP-261205-2113 AC-15: マイカルテ詳細は本人向けの /api/v1/charts/me/{id} を GET する（チームの詳細 API は使わない）', async () => {
    await useChartApi().getMyChart(7)
    expect(mockApi).toHaveBeenCalledTimes(1)
    expect(mockApi).toHaveBeenCalledWith('/api/v1/charts/me/7')
  })
})
