import type { BillingScopeKind } from './useBillingApi'

export interface BillingContractCard {
  brand: string
  last4: string
}

export interface BillingContractSavedCard extends BillingContractCard {
  id: string
}

export interface BillingContractPaymentMethod {
  contractId: string
  scopeKind: BillingScopeKind
  scopeId: number
  productName: string
  status: 'READY' | 'NO_SAVED_CARD' | 'ALREADY_APPLIED' | 'UNAVAILABLE'
  currentCard: BillingContractCard | null
  replacementCard: BillingContractCard | null
  availableCards: BillingContractSavedCard[]
  canRegisterCard?: boolean
}

interface PreparedCardChange {
  transactionId: string
  approvalContext: string
  preview: BillingContractPaymentMethod
}

export interface BillingContractCardApproval {
  cardId: string
  transactionId: string
  approvalContext: string
}

export function useBillingContractPaymentMethod(
  contractId: () => string,
  approval: () => BillingContractCardApproval | null,
) {
  const api = useApi()
  const path = () => `/api/v1/me/billing/contracts/${encodeURIComponent(contractId())}/payment-method`
  const challenges = usePaymentApprovalChallenges(
    () => `${path()}/approvals`,
    () => {
      const prepared = approval()
      if (!prepared) throw new Error('billing_contract_payment_method_approval_missing')
      return { cardId: prepared.cardId, approvalContext: prepared.approvalContext }
    },
    'transactionId',
  )

  function get() {
    return api<{ data: BillingContractPaymentMethod }>(path())
  }

  function prepare(cardId: string) {
    return api<{ data: PreparedCardChange }>(`${path()}/approvals/prepare`, { method: 'POST', body: { cardId } })
  }

  function apply(body: BillingContractCardApproval) {
    return api<{ data: BillingContractPaymentMethod }>(path(), { method: 'POST', body })
  }

  function createSetup(registrationId: string) {
    return api<{ data: { setupIntentId: string, clientSecret: string, status: string } }>(`${path()}/setup-intents`, {
      method: 'POST', body: { registrationId },
    })
  }

  function confirmSetup(registrationId: string, setupIntentId: string) {
    return api<{ data: BillingContractSavedCard }>(`${path()}/setup-intents/confirm`, {
      method: 'POST', body: { registrationId, setupIntentId },
    })
  }

  return { get, prepare, apply, createSetup, confirmSetup, challenges }
}
