// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useEscrowRefundApproval } from './useEscrowRefundApproval'

const { api } = vi.hoisted(() => ({ api: vi.fn() }))
vi.mock('./useApi', () => ({ useApi: () => api }))
const path = '/api/v1/payment/escrow/escrow-a/refund/approvals/recovery'
const quote = {
  transactionId: 'approval-a',
  escrowId: 'escrow-a',
  currency: 'JPY',
  feeBearer: 'PAYER',
  settlementAmount: 1000,
  stripeRefundAmount: 1000,
}

beforeEach(() => api.mockReset())

describe('escrow refund recovery approval', () => {
  it.each(['REFUND_CONTINUE', 'REFUND_RECOVERY'])('uses the approved %s snapshot without a client-supplied amount', async (operation) => {
    api.mockResolvedValueOnce({ data: { ...quote, operation } }).mockResolvedValue({ data: {} })
    const approval = useEscrowRefundApproval()
    await approval.prepareRecovery('escrow-a')
    expect(approval.prepared.value?.stripeRefundAmount).toBe(1000)
    expect(api).toHaveBeenCalledExactlyOnceWith(`${path}/prepare`, { method: 'POST' })
    await approval.sendEmailCode()
    await expect(approval.authenticateEmail('123456')).resolves.toBe(true)
    await approval.execute()
    expect(api).toHaveBeenNthCalledWith(2, `${path}/email/send`, { method: 'POST', body: { transactionId: 'approval-a' } })
    expect(api).toHaveBeenNthCalledWith(3, `${path}/email/verify`, { method: 'POST', body: { transactionId: 'approval-a', code: '123456' } })
    expect(api).toHaveBeenNthCalledWith(4, `${path}/complete`, { method: 'POST', body: { transactionId: 'approval-a' } })
  })

  it.each([
    ['unknown dispatch', { operation: 'REFUND' }],
    ['wrong escrow', { escrowId: 'escrow-other' }],
    ['missing amount', { stripeRefundAmount: null }],
  ])('cannot send a recovery for an unconfirmed snapshot (%s)', async (_, invalid) => {
    api.mockResolvedValueOnce({ data: { ...quote, operation: 'REFUND_CONTINUE', ...invalid } })
    const approval = useEscrowRefundApproval()
    await expect(approval.prepareRecovery('escrow-a')).rejects.toThrow('invalid_refund_snapshot')
    await expect(approval.execute()).rejects.toThrow('refund_not_prepared')
    expect(api.mock.calls.map(([url]) => url)).toEqual([`${path}/prepare`])
  })

  it('drops the quote if the user leaves the target during preparation', async () => {
    let finish!: (response: unknown) => void
    api.mockImplementationOnce(() => new Promise((resolve) => { finish = resolve }))
    const approval = useEscrowRefundApproval()
    const pending = approval.prepareRecovery('escrow-a')
    approval.clear()
    finish({ data: { ...quote, operation: 'REFUND_CONTINUE' } })
    await pending
    await expect(approval.execute()).rejects.toThrow('refund_not_prepared')
    expect(api).toHaveBeenCalledTimes(1)
  })
})
