// @vitest-environment nuxt
/**
 * 試練: チーム／組織の「要対応」集計の確認通知区分を受け取る（CMP-261002-1602 PR2・AC2-1/2-2/2-7/2-9）。
 *
 * BE の ActionRequiredSummaryResponse は snake_case（confirmable.unconfirmed_count / items[].deadline_at など）。
 * FE は camelCase の ActionRequiredSummary.confirmable に写す。古い BE や縮退で confirmable が無い応答でも、
 * 既存3種類は従来どおり受け取る（0件扱い・AC2-7/2-8）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useScopeTabApi } from '~/composables/useScopeTabApi'

const { api } = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => api)

const base = {
  circulation: { unconfirmed_count: 1, items: [{ id: 'c-1', title: '回覧', circulated_at: '2026-12-01T00:00:00', deadline: null }] },
  survey: { unanswered_count: 0, items: [] },
  attendance: { unanswered_count: 0, items: [] },
}

describe('useScopeTabApi.getActionRequired 確認通知の区分', () => {
  beforeEach(() => api.mockReset())

  it('AC2-1/2-9: confirmable を camelCase に写す', async () => {
    api.mockResolvedValueOnce({
      data: {
        ...base,
        confirmable: {
          unconfirmed_count: 2,
          items: [
            { id: 55, title: '確認A', priority: 'URGENT', deadline_at: '2026-12-10T09:00:00+09:00', created_at: '2026-12-01T09:00:00+09:00' },
            { id: 56, title: '確認B', priority: 'NORMAL', deadline_at: null, created_at: '2026-12-01T10:00:00+09:00' },
          ],
        },
        total_action_count: 3,
      },
    })
    const summary = await useScopeTabApi().getActionRequired('ORGANIZATION', 'org-a')
    expect(api).toHaveBeenCalledWith('/api/v1/dashboard/organization/org-a/action-required')
    expect(summary.confirmable).toEqual({
      unconfirmedCount: 2,
      items: [
        { id: 55, title: '確認A', priority: 'URGENT', deadlineAt: '2026-12-10T09:00:00+09:00', createdAt: '2026-12-01T09:00:00+09:00' },
        { id: 56, title: '確認B', priority: 'NORMAL', deadlineAt: null, createdAt: '2026-12-01T10:00:00+09:00' },
      ],
    })
    expect(summary.totalActionCount).toBe(3)
    expect(summary.circulation.unconfirmedCount).toBe(1)
  })

  it('AC2-7/2-8: confirmable が無い応答でも既存3種類を受け取り、確認通知は0件にする', async () => {
    api.mockResolvedValueOnce({ data: { ...base, total_action_count: 1 } })
    const summary = await useScopeTabApi().getActionRequired('TEAM', 'team-a')
    expect(summary.confirmable).toEqual({ unconfirmedCount: 0, items: [] })
    expect(summary.circulation.items).toHaveLength(1)
  })
})
