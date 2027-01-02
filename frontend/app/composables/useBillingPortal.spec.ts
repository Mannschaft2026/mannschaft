import { describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useBillingPortal } from './useBillingPortal'

const mocks = vi.hoisted(() => ({ api: vi.fn().mockResolvedValue({ data: {} }) }))
mockNuxtImport('useApi', () => () => mocks.api)

describe('Portal の本人確認 API', () => {
  it('scope と承認 ID を全段で送り、金額は送らない', async () => {
    mocks.api.mockClear()
    const api = useBillingPortal()
    const scope = { scopeKind: 'TEAM' as const, scopeId: 42 }
    const tx = { ...scope, transactionId: 'approval' }
    const assertion = { credentialId: 'id', authenticatorData: 'auth', clientDataJson: 'client', signature: 'sig', signCount: 0 }
    await api.prepare(scope)
    await api.begin(tx)
    await api.complete(tx, assertion)
    await api.send(tx)
    await api.verify(tx, '123456')
    await api.open(tx, 'key')
    const base = '/api/v1/me/billing/portal-sessions'
    expect(mocks.api.mock.calls).toEqual([
      [`${base}/approvals/prepare`, { method: 'POST', body: scope }],
      [`${base}/approvals/passkey/begin`, { method: 'POST', body: tx }],
      [`${base}/approvals/passkey/complete`, { method: 'POST', body: { ...tx, assertion } }],
      [`${base}/approvals/email/send`, { method: 'POST', body: tx }],
      [`${base}/approvals/email/verify`, { method: 'POST', body: { ...tx, code: '123456' } }],
      [base, { method: 'POST', body: tx, headers: { 'Idempotency-Key': 'key' } }],
    ])
  })
})
