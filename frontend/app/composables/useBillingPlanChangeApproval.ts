import type { BillingPlanChangeExecuteRequest } from '~/composables/useBillingApi'
import type { WebAuthnReauthenticateBeginResponse, WebAuthnReauthenticateCompleteRequest } from '~/types/auth'
import { useApi } from '~/composables/useApi'
import { useBillingApi } from '~/composables/useBillingApi'

export interface BillingPlanChangeApprovalQuote {
  contractId: string
  previewId: string
  version: number
  fromPlan: string
  toPlan: string
  amount: number
  currency: string
  expiresAt: string
}

// BillingPlanApprovalService.Prepared の表示・照合に使う項目。プラン変更向けの生成型は未更新。
interface PreparedPlanChange extends Omit<BillingPlanChangeApprovalQuote, 'version'> {
  transactionId: string
  paymentMethodBrand: string
  paymentMethodLast4: string
  nextAmount: number
  nextAt: string
}

export type ApprovedPlanChangeRequest = BillingPlanChangeExecuteRequest & { transactionId: string }

export function matchesPlanChangeApproval(quote: BillingPlanChangeApprovalQuote, prepared: PreparedPlanChange, now = Date.now()) {
  const quoteExpiry = Date.parse(quote.expiresAt)
  const approvalExpiry = Date.parse(prepared.expiresAt)
  return !!prepared.transactionId
    && prepared.contractId === quote.contractId
    && prepared.previewId === quote.previewId
    && prepared.fromPlan === quote.fromPlan
    && prepared.toPlan === quote.toPlan
    && quote.currency.toUpperCase() === 'JPY'
    && prepared.currency === 'JPY'
    && Number.isSafeInteger(quote.amount) && quote.amount > 0 && prepared.amount === quote.amount
    && Number.isSafeInteger(prepared.nextAmount) && prepared.nextAmount >= 0
    && Number.isFinite(Date.parse(prepared.nextAt))
    && typeof prepared.paymentMethodBrand === 'string' && !!prepared.paymentMethodBrand.trim()
    && typeof prepared.paymentMethodLast4 === 'string' && /^[0-9]{4}$/.test(prepared.paymentMethodLast4)
    && Number.isSafeInteger(quote.version)
    && approvalExpiry > now && quoteExpiry > now && approvalExpiry <= quoteExpiry
}

/** プラン変更の承認IDは同じ契約・見積りの実行本文にだけ渡す。 */
export function useBillingPlanChangeApproval() {
  const api = useApi()
  const billingApi = useBillingApi()
  function post<T>(contractId: string, suffix: string, body: object) {
    return api<{ data: T }>(
      `/api/v1/me/billing/contracts/${encodeURIComponent(contractId)}/changes/approvals/${suffix}`,
      { method: 'POST', body },
    )
  }
  function binding(prepared: PreparedPlanChange) {
    return { previewId: prepared.previewId, transactionId: prepared.transactionId }
  }
  return {
    prepare: (quote: BillingPlanChangeApprovalQuote) =>
      post<PreparedPlanChange>(quote.contractId, 'prepare', { previewId: quote.previewId }),
    begin: (prepared: PreparedPlanChange) =>
      post<WebAuthnReauthenticateBeginResponse>(prepared.contractId, 'passkey/begin', binding(prepared)),
    complete: (prepared: PreparedPlanChange, assertion: WebAuthnReauthenticateCompleteRequest) =>
      post<unknown>(prepared.contractId, 'passkey/complete', { ...binding(prepared), assertion }),
    send: (prepared: PreparedPlanChange) =>
      post<unknown>(prepared.contractId, 'email/send', binding(prepared)),
    verify: (prepared: PreparedPlanChange, code: string) =>
      post<unknown>(prepared.contractId, 'email/verify', { ...binding(prepared), code }),
    execute: (quote: BillingPlanChangeApprovalQuote, prepared: PreparedPlanChange) => {
      if (!matchesPlanChangeApproval(quote, prepared)) throw new Error('plan_change_approval_mismatch')
      const body: ApprovedPlanChangeRequest = { ...binding(prepared), version: quote.version }
      return billingApi.executePlanChange(quote.contractId, body)
    },
  }
}
