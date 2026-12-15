import { describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useNotificationCreditApi } from './useNotificationCreditApi'

const mocks = vi.hoisted(() => ({ api: vi.fn().mockResolvedValue({ data: {} }) }))
mockNuxtImport('useApi', () => () => mocks.api)

describe('通知クレジット購入承認 API', () => {
  it('各操作が同じ組織と取引を送る', async () => {
    const api = useNotificationCreditApi()
    const tx = { packageId: 7, transactionId: 'transaction' }
    const assertion = { credentialId: 'id', authenticatorData: 'auth', clientDataJson: 'client', signature: 'sig', signCount: 0 }
    await api.prepare('42', 7)
    await api.passkeyBegin('42', tx)
    await api.passkeyComplete('42', tx, assertion)
    await api.emailSend('42', tx)
    await api.emailVerify('42', tx, '123456')
    await api.createCheckout('42', 7, 'transaction')
    const base = '/api/v1/organizations/42/notification-credits'
    expect(mocks.api.mock.calls).toEqual([
      [`${base}/approvals/prepare`, { method: 'POST', body: { packageId: 7 } }],
      [`${base}/approvals/passkey/begin`, { method: 'POST', body: tx }],
      [`${base}/approvals/passkey/complete`, { method: 'POST', body: { ...tx, assertion } }],
      [`${base}/approvals/email/send`, { method: 'POST', body: tx }],
      [`${base}/approvals/email/verify`, { method: 'POST', body: { ...tx, code: '123456' } }],
      [`${base}/checkout`, { method: 'POST', body: tx }],
    ])
  })
})
