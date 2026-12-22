import { beforeEach, describe, expect, it, vi } from 'vitest'

const mockFetch = vi.fn()

vi.mock('~/composables/useApi', () => ({
  useApi: () => mockFetch,
}))

const { useDailyRollCallApi } = await import('~/composables/useDailyRollCallApi')

describe('useDailyRollCallApi#submitRollCall', () => {
  beforeEach(() => {
    mockFetch.mockReset()
  })

  it('実サーバーの集計形を UI の出席・部分出席内訳へ適合する', async () => {
    mockFetch.mockResolvedValue({
      data: {
        attendanceDate: '2026-12-21',
        teamId: 42,
        totalCount: 4,
        presentCount: 3,
        absentCount: 1,
        undecidedCount: 0,
        recordedAt: '2026-12-21T09:00:00',
      },
    })

    const summary = await useDailyRollCallApi().submitRollCall('42', {
      attendanceDate: '2026-12-21',
      entries: [
        { studentUserId: 1, status: 'ATTENDING' },
        { studentUserId: 2, status: 'PARTIAL' },
        { studentUserId: 3, status: 'ATTENDING' },
        { studentUserId: 4, status: 'ABSENT' },
      ],
    })

    expect(summary).toEqual({
      date: '2026-12-21',
      teamId: 42,
      total: 4,
      attending: 2,
      partial: 1,
      absent: 1,
      undecided: 0,
    })
    expect(mockFetch).toHaveBeenCalledWith(
      '/api/v1/teams/42/attendance/daily/roll-call',
      expect.objectContaining({ method: 'POST' }),
    )
  })

  it('部分出席・欠席・未定が0件の実サーバー集計を返す', async () => {
    mockFetch.mockResolvedValue({
      data: {
        attendanceDate: '2026-12-21', teamId: 42, totalCount: 1,
        presentCount: 1, absentCount: 0, undecidedCount: 0,
      },
    })

    await expect(useDailyRollCallApi().submitRollCall('42', {
      attendanceDate: '2026-12-21', entries: [{ studentUserId: 1, status: 'ATTENDING' }],
    })).resolves.toEqual({
      date: '2026-12-21', teamId: 42, total: 1, attending: 1, partial: 0, absent: 0, undecided: 0,
    })
  })

  it('サーバーの拒否は変換せず呼び出し元へ伝播する', async () => {
    const rejection = { statusCode: 403 }
    mockFetch.mockRejectedValue(rejection)

    await expect(useDailyRollCallApi().submitRollCall('42', {
      attendanceDate: '2026-12-21', entries: [{ studentUserId: 1, status: 'ATTENDING' }],
    })).rejects.toBe(rejection)
  })
})
