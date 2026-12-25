// @vitest-environment nuxt
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useMemberRefundApproval } from '~/composables/useMemberRefundApproval'

const { api } = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => api)

function quote(paymentId: number, transactionId: string) {
  return { data: { paymentId, transactionId, currency: 'JPY', amountMinor: 1000 } }
}

describe('useMemberRefundApproval', () => {
  beforeEach(() => api.mockReset())

  it('遅れて届く旧明細の見積で現在の返金復旧先を上書きしない', async () => {
    const previous = Promise.withResolvers<ReturnType<typeof quote>>()
    api.mockReturnValueOnce(previous.promise).mockResolvedValueOnce(quote(5, 'current'))
    const approval = useMemberRefundApproval()
    const stale = approval.prepare('team', '1', 2, 3)
    approval.clear()
    await approval.prepare('team', '1', 2, 5, true)
    previous.resolve(quote(3, 'stale'))
    await stale
    await approval.execute()

    expect(approval.prepared.value?.transactionId).toBe('current')
    expect(api).toHaveBeenLastCalledWith(
      '/api/v1/teams/1/payment-items/2/payments/5/refund/approvals/recovery/complete',
      { method: 'POST', body: { transactionId: 'current' } },
    )
  })

  it('旧明細のメール認証が後から成功しても新明細を承認済みにしない', async () => {
    const previous = Promise.withResolvers<undefined>()
    api.mockResolvedValueOnce(quote(3, 'stale')).mockReturnValueOnce(previous.promise)
      .mockResolvedValueOnce(quote(5, 'current'))
    const approval = useMemberRefundApproval()
    await approval.prepare('team', '1', 2, 3)
    const stale = approval.authenticateEmail('123456')
    approval.clear()
    await approval.prepare('team', '1', 2, 5, true)
    previous.resolve(undefined)

    await expect(stale).resolves.toBe(false)
  })
})
