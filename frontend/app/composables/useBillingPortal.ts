import type { BillingScopeKind } from '~/composables/useBillingApi'
import type { WebAuthnReauthenticateBeginResponse, WebAuthnReauthenticateCompleteRequest } from '~/types/auth'

/** Portal の確認は個別取引ではなく scope と Customer の管理を対象にする。 */
export function useBillingPortal() {
  const api = useApi()
  const path = '/api/v1/me/billing/portal-sessions'
  type Scope = { scopeKind: BillingScopeKind, scopeId: number }
  type Transaction = Scope & { transactionId: string }
  function approval<T>(suffix: string, body: object) {
    return api<{ data: T }>(`${path}/approvals/${suffix}`, { method: 'POST', body })
  }
  return {
    prepare: (scope: Scope) => approval<Transaction & { customerId: string }>('prepare', scope),
    begin: (transaction: Transaction) => approval<WebAuthnReauthenticateBeginResponse>('passkey/begin', transaction),
    complete: (transaction: Transaction, assertion: WebAuthnReauthenticateCompleteRequest) => approval<unknown>('passkey/complete', { ...transaction, assertion }),
    send: (transaction: Transaction) => approval<unknown>('email/send', transaction),
    verify: (transaction: Transaction, code: string) => approval<unknown>('email/verify', { ...transaction, code }),
    open: (transaction: Transaction, key: string) => api<{ data: { url: string } }>(path, {
      method: 'POST', body: transaction, headers: { 'Idempotency-Key': key },
    }),
  }
}
