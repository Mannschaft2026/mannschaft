/**
 * CMP-261225-0240 検分指摘 4: 予約を管理できない人には BE が pending_count / today_count を省略する。
 * API 境界の変換で 0 に埋めず、省略のまま（undefined）画面へ渡す（業務アラートの new_reservations と同じ扱い）。
 */
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'

const api = vi.hoisted(() => vi.fn())
mockNuxtImport('useApi', () => () => api)

const { useScopeTabApi } = await import('~/composables/useScopeTabApi')

beforeEach(() => {
  api.mockReset()
})

describe('useScopeTabApi.getAdminReservationSummary', () => {
  it('件数が省略されたら undefined のまま渡す（0 で埋めない）', async () => {
    api.mockResolvedValue({ data: {} })
    const res = await useScopeTabApi().getAdminReservationSummary('team-a')
    expect(api).toHaveBeenCalledWith('/api/v1/dashboard/team/team-a/admin-reservation-summary')
    expect(res).toEqual({ pendingCount: undefined, todayCount: undefined })
  })

  it('件数があればそのまま渡す（0 も 0 のまま）', async () => {
    api.mockResolvedValue({ data: { pending_count: 0, today_count: 5 } })
    const res = await useScopeTabApi().getAdminReservationSummary('team-a')
    expect(res).toEqual({ pendingCount: 0, todayCount: 5 })
  })
})
