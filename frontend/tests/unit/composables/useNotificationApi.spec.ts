import { describe, it, expect, beforeEach, vi } from 'vitest'

/**
 * useNotificationApi ユニットテスト。
 *
 * 検証観点:
 *   （NOTIF-API-001 は欠番。スヌーズは useInboxApi に一本化した。CMP-261231-2120）
 *   NOTIF-API-002: getNotifications → GET /api/v1/notifications?{qs}
 *   NOTIF-API-003: getUnreadCount → GET /api/v1/notifications/unread-count
 *   NOTIF-API-004: markAsRead → POST /api/v1/notifications/{id}/read
 *   NOTIF-API-005: markAllAsRead → POST /api/v1/notifications/read-all
 */

const mockFetch = vi.fn()

vi.mock('~/composables/useApi', () => ({
  useApi: () => mockFetch,
}))

const { useNotificationApi } = await import('~/composables/useNotificationApi')

describe('useNotificationApi', () => {
  beforeEach(() => {
    mockFetch.mockReset()
  })

  // ──────────────────────────────────────────────
  // NOTIF-API-002: getNotifications
  // ──────────────────────────────────────────────

  describe('NOTIF-API-002: getNotifications', () => {
    it('GET /api/v1/notifications?{qs} を呼ぶ', async () => {
      mockFetch.mockResolvedValueOnce({ data: [], meta: {} })
      const api = useNotificationApi()
      await api.getNotifications({ page: 2, size: 20, isRead: false })

      const calledUrl = mockFetch.mock.calls[0]![0] as string
      expect(calledUrl).toMatch(/^\/api\/v1\/notifications\?/)
      expect(calledUrl).toContain('page=2')
      expect(calledUrl).toContain('size=20')
      expect(calledUrl).toContain('is_read=false')
    })

    it('引数なしでも呼べる', async () => {
      mockFetch.mockResolvedValueOnce({ data: [], meta: {} })
      const api = useNotificationApi()
      await api.getNotifications()

      expect(mockFetch).toHaveBeenCalledTimes(1)
    })
  })

  // ──────────────────────────────────────────────
  // NOTIF-API-003: getUnreadCount
  // ──────────────────────────────────────────────

  describe('NOTIF-API-003: getUnreadCount', () => {
    it('GET /api/v1/notifications/unread-count を呼ぶ', async () => {
      mockFetch.mockResolvedValueOnce({ data: { count: 5 } })
      const api = useNotificationApi()
      await api.getUnreadCount()

      expect(mockFetch).toHaveBeenCalledWith('/api/v1/notifications/unread-count')
    })
  })

  // ──────────────────────────────────────────────
  // NOTIF-API-004: markAsRead
  // ──────────────────────────────────────────────

  describe('NOTIF-API-004: markAsRead', () => {
    it('POST /api/v1/notifications/{id}/read を呼ぶ', async () => {
      mockFetch.mockResolvedValueOnce(undefined)
      const api = useNotificationApi()
      await api.markAsRead(42)

      expect(mockFetch).toHaveBeenCalledWith('/api/v1/notifications/42/read', {
        method: 'POST',
      })
    })
  })

  // ──────────────────────────────────────────────
  // NOTIF-API-005: markAllAsRead
  // ──────────────────────────────────────────────

  describe('NOTIF-API-005: markAllAsRead', () => {
    it('POST /api/v1/notifications/read-all を呼ぶ', async () => {
      mockFetch.mockResolvedValueOnce(undefined)
      const api = useNotificationApi()
      await api.markAllAsRead()

      expect(mockFetch).toHaveBeenCalledWith('/api/v1/notifications/read-all', {
        method: 'POST',
      })
    })
  })
})
