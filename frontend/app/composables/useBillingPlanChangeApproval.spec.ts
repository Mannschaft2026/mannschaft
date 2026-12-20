import { afterEach, describe, expect, it, vi } from 'vitest'
import { matchesPlanChangeApproval, useBillingPlanChangeApproval } from './useBillingPlanChangeApproval'

const { post, executePlanChange } = vi.hoisted(() => ({ post: vi.fn(), executePlanChange: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => post }))
vi.mock('~/composables/useBillingApi', () => ({ useBillingApi: () => ({ executePlanChange }) }))

const quote = {
  contractId: 'contract',
  previewId: 'preview',
  version: 7,
  fromPlan: 'starter',
  toPlan: 'plus',
  amount: 1200,
  currency: 'jpy',
  expiresAt: '2026-12-15T03:05:00Z',
}

const approved = {
  contractId: quote.contractId,
  previewId: quote.previewId,
  fromPlan: quote.fromPlan,
  toPlan: quote.toPlan,
  amount: quote.amount,
  currency: 'JPY',
  expiresAt: quote.expiresAt,
  transactionId: 'approval',
  paymentMethodBrand: 'visa',
  paymentMethodLast4: '4242',
  nextAmount: 1800,
  nextAt: '2027-01-01T00:00:00Z',
}

afterEach(() => {
  vi.useRealTimers()
  vi.clearAllMocks()
})

describe('プラン変更の支払い承認', () => {
  it('見積り・金額・カードまたは期限が一致しない承認では実行できない', () => {
    const now = Date.parse('2026-12-15T03:00:00Z')
    expect(matchesPlanChangeApproval(quote, approved, now)).toBe(true)
    for (const different of [
      { previewId: 'another-preview' },
      { contractId: 'another-contract' },
      { toPlan: 'different-plan' },
      { amount: 1201 },
      { currency: 'USD' },
      { paymentMethodLast4: 'unknown' },
      { expiresAt: '2026-12-15T03:00:00Z' },
      { expiresAt: '2026-12-15T03:06:00Z' },
    ]) {
      expect(matchesPlanChangeApproval(quote, { ...approved, ...different }, now)).toBe(false)
    }
  })

  it('本人確認と変更実行には同じ見積りの承認IDを送り、見積りを更新すると旧IDを拒否する', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-12-15T03:00:00Z'))
    post.mockResolvedValue({ data: null })
    executePlanChange.mockResolvedValue({ data: { changeId: 'change' } })
    const api = useBillingPlanChangeApproval()

    await api.verify(approved, '123456')
    expect(post).toHaveBeenCalledWith('/api/v1/me/billing/contracts/contract/changes/approvals/email/verify', {
      method: 'POST',
      body: { previewId: 'preview', transactionId: 'approval', code: '123456' },
    })
    await api.execute(quote, approved)
    expect(executePlanChange).toHaveBeenCalledExactlyOnceWith('contract', {
      previewId: 'preview', version: 7, transactionId: 'approval',
    })
    expect(() => api.execute({ ...quote, previewId: 'new-preview' }, approved)).toThrow()
    expect(executePlanChange).toHaveBeenCalledTimes(1)
    expect(JSON.stringify([...post.mock.calls, ...executePlanChange.mock.calls])).not.toMatch(/clientSecret|client_secret|_secret_/)
  })
})
