import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useCampaignApi } from '~/composables/useCampaignApi'

const request = vi.hoisted(() => vi.fn())
mockNuxtImport('useApi', () => () => request)

describe('割引キャンペーン下書き API', () => {
  beforeEach(() => request.mockReset())
  it('不透明カーソルを符号化し、件数を指定する', async () => {
    request.mockResolvedValue({ data: [], meta: { nextCursor: null, hasNext: false, limit: 20 } })
    const result = await useCampaignApi().getCampaigns('a+/=')
    expect(request).toHaveBeenCalledWith('/api/v1/system-admin/discount-campaigns?limit=20&cursor=a%2B%2F%3D')
    expect(result.meta.hasNext).toBe(false)
  })
  it('作成には再試行で再利用する冪等キーを送る', async () => {
    const body = { name: 'draft', products: [{ productKind: 'PLAN' as const, productKey: 'BASIC' }], scopeKinds: ['ORG' as const], startsAt: '2026-01-01T00:00:00Z', endsAt: '2026-02-01T00:00:00Z', discountBps: 1000, duration: 'FIRST_INVOICE' as const, months: null, usageLimit: null }
    await useCampaignApi().createCampaign(body, 'operation-id')
    expect(request).toHaveBeenCalledWith('/api/v1/system-admin/discount-campaigns', { method: 'POST', body, headers: { 'Idempotency-Key': 'operation-id' } })
  })
  it('公開と停止は同じ操作キーと版を本文で送り、利用履歴はカーソルで取得する', async () => {
    const api = useCampaignApi()
    await api.publish('draft-id', 2, 'operation-id')
    expect(request).toHaveBeenCalledWith('/api/v1/system-admin/discount-campaigns/draft-id/publish', { method: 'POST', body: { expectedVersion: 2, idempotencyKey: 'operation-id' } })
    await api.stop('draft-id', 3, 'stop-id')
    expect(request).toHaveBeenCalledWith('/api/v1/system-admin/discount-campaigns/draft-id/stop', { method: 'POST', body: { expectedVersion: 3, idempotencyKey: 'stop-id' } })
    await api.usages('draft-id', 'next')
    expect(request).toHaveBeenCalledWith('/api/v1/system-admin/discount-campaigns/draft-id/usages?limit=20&cursor=next')
  })
  it('更新は UUID と version を含む契約を送る', async () => {
    const body = { name: 'draft', products: [{ productKind: 'PLAN' as const, productKey: 'BASIC' }], scopeKinds: ['ORG' as const], startsAt: '2026-01-01T00:00:00Z', endsAt: '2026-02-01T00:00:00Z', discountBps: 1000, duration: 'FIRST_INVOICE' as const, months: null, usageLimit: null, expectedVersion: 2 }
    await useCampaignApi().updateCampaign('uuid', body)
    expect(request).toHaveBeenCalledWith('/api/v1/system-admin/discount-campaigns/uuid', { method: 'PUT', body })
  })
})
