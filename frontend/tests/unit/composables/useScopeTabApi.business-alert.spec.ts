/**
 * 先行リリース（戦役 CMP-261201-2347 陣 A3-3）: 業務アラートの new_reservations は、範囲外（予約）が閉じている間 BE が
 * 省略する。API 境界の変換で 0 に埋めず、省略のまま（undefined）画面へ渡す。
 */
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'

const api = vi.hoisted(() => vi.fn())
mockNuxtImport('useApi', () => () => api)

const { useScopeTabApi } = await import('~/composables/useScopeTabApi')

beforeEach(() => {
  api.mockReset()
})

describe('useScopeTabApi.getAdminBusinessAlert', () => {
  it('new_reservations が省略されたら newReservations は undefined（0 で埋めない）', async () => {
    api.mockResolvedValue({ data: { unread_inquiries: 4 } })
    const res = await useScopeTabApi().getAdminBusinessAlert('TEAM', 'team-a')
    expect(api).toHaveBeenCalledWith('/api/v1/dashboard/team/team-a/admin-business-alert')
    expect(res).toEqual({ newReservations: undefined, unreadInquiries: 4 })
    expect('newReservations' in res && res.newReservations !== undefined).toBe(false)
  })

  it('new_reservations があればそのまま渡す', async () => {
    api.mockResolvedValue({ data: { new_reservations: 3, unread_inquiries: 1 } })
    const res = await useScopeTabApi().getAdminBusinessAlert('ORGANIZATION', 'org-a')
    expect(api).toHaveBeenCalledWith('/api/v1/dashboard/organization/org-a/admin-business-alert')
    expect(res).toEqual({ newReservations: 3, unreadInquiries: 1 })
  })
})
