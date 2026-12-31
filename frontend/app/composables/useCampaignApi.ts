import type { CampaignDraft, CampaignUsage, DiscountCampaignResponse } from '~/types/campaign'

const BASE = '/api/v1/system-admin/discount-campaigns'

export function useCampaignApi() {
  const api = useApi()
  return {
    getCampaigns: (cursor?: string) => {
      const query = new URLSearchParams({ limit: '20' })
      if (cursor) query.set('cursor', cursor)
      return api<{ data: DiscountCampaignResponse[]; meta: { nextCursor: string | null; hasNext: boolean; limit: number } }>(`${BASE}${query.size ? `?${query}` : ''}`)
    },
    getCampaign: (id: string) => api<{ data: DiscountCampaignResponse }>(`${BASE}/${encodeURIComponent(id)}`),
    createCampaign: (body: CampaignDraft, key: string) => api<{ data: DiscountCampaignResponse }>(BASE, { method: 'POST', body, headers: { 'Idempotency-Key': key } }),
    publish: (id: string, expectedVersion: number, idempotencyKey: string) =>
      api<{ data: { revisionId: string; maskedCode: string; code: string | null } }>(`${BASE}/${encodeURIComponent(id)}/publish`, { method: 'POST', body: { expectedVersion, idempotencyKey } }),
    stop: (id: string, expectedVersion: number, idempotencyKey: string) =>
      api<{ data: { status: 'STOPPED' } }>(`${BASE}/${encodeURIComponent(id)}/stop`, { method: 'POST', body: { expectedVersion, idempotencyKey } }),
    usages: (id: string, cursor?: string) => {
      const query = new URLSearchParams({ limit: '20' })
      if (cursor) query.set('cursor', cursor)
      return api<{ data: CampaignUsage[]; meta: { nextCursor: string | null; hasNext: boolean; limit: number } }>(`${BASE}/${encodeURIComponent(id)}/usages?${query}`)
    },
    updateCampaign: (id: string, body: CampaignDraft & { expectedVersion: number }) =>
      api<{ data: DiscountCampaignResponse }>(`${BASE}/${encodeURIComponent(id)}`, { method: 'PUT', body }),
  }
}
