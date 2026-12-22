import type {
  NotificationCreditBalance,
  NotificationCreditPackage,
  NotificationCreditPurchase,
  NotificationCreditCheckoutResponse,
  NotificationCreditApprovalTransaction,
  NotificationCreditCardAttestation,
  NotificationCreditCardOwnership,
  NotificationCreditPaymentIntent,
  NotificationCreditSavedCard,
} from '~/types/notification-credit'
import type { WebAuthnReauthenticateBeginResponse, WebAuthnReauthenticateCompleteRequest } from '~/types/auth'

/**
 * F09.13 通知プリペイドクレジット API コンポーザブル。
 */
export function useNotificationCreditApi() {
  const api = useApi()

  /**
   * 組織の通知クレジット残高を取得する（ADMIN以上）。
   */
  async function getBalance(orgId: string) {
    return api<{ data: NotificationCreditBalance }>(
      `/api/v1/organizations/${orgId}/notification-credits/balance`,
    )
  }

  /**
   * 組織の購入履歴一覧を取得する（ADMIN以上）。
   */
  async function listPurchases(orgId: string) {
    return api<{ data: NotificationCreditPurchase[] }>(
      `/api/v1/organizations/${orgId}/notification-credits/purchases`,
    )
  }

  /**
   * 販売中パッケージ一覧を取得する（認証済みユーザー）。
   */
  async function listPackages() {
    return api<{ data: NotificationCreditPackage[] }>('/api/v1/notification-credits/packages')
  }

  /**
   * 通知クレジット購入用 Checkout Session を作成する（ADMINのみ）。
   * レスポンスの checkoutUrl へリダイレクトして Stripe の決済ページを表示する。
   */
  async function createCheckout(orgId: string, packageId: number, transactionId: string) {
    return api<{ data: NotificationCreditCheckoutResponse }>(
      `/api/v1/organizations/${orgId}/notification-credits/checkout`,
      {
        method: 'POST',
        body: { packageId, transactionId },
      },
    )
  }

  type Transaction = NotificationCreditApprovalTransaction
  function approval<T>(orgId: string, path: string, body: object) {
    return api<{ data: T }>(`/api/v1/organizations/${orgId}/notification-credits/approvals/${path}`, { method: 'POST', body })
  }
  function prepare(orgId: string, packageId: number, savedCardId?: string) {
    return approval<{ transactionId: string, organizationId: number | string, packageId: number, amount: number, currency: 'JPY', credits: number, stripePriceId: string | null }>(orgId, 'prepare', savedCardId ? { packageId, savedCardId } : { packageId })
  }
  function passkeyBegin(orgId: string, transaction: Transaction) {
    return approval<WebAuthnReauthenticateBeginResponse>(orgId, 'passkey/begin', transaction)
  }
  function passkeyComplete(orgId: string, transaction: Transaction, assertion: WebAuthnReauthenticateCompleteRequest) {
    return approval<unknown>(orgId, 'passkey/complete', { ...transaction, assertion })
  }
  function emailSend(orgId: string, transaction: Transaction) {
    return approval<unknown>(orgId, 'email/send', transaction)
  }
  function emailVerify(orgId: string, transaction: Transaction, code: string) {
    return approval<unknown>(orgId, 'email/verify', { ...transaction, code })
  }

  function creditPath(orgId: string, path: string) {
    return `/api/v1/organizations/${orgId}/notification-credits/${path}`
  }

  function paymentConfiguration(orgId: string) {
    return api<{ data: { enabled: boolean; savedCardRegistrationEnabled: boolean } }>(creditPath(orgId, 'payment-intents/configuration'))
  }

  function createPaymentIntent(orgId: string, request: Transaction & { paymentMethodId?: string }) {
    return api<{ data: NotificationCreditPaymentIntent }>(
      creditPath(orgId, 'payment-intents'), { method: 'POST', body: request },
    )
  }

  function confirmPaymentIntent(orgId: string, purchaseId: number) {
    return api<{ data: NotificationCreditPaymentIntent }>(
      creditPath(orgId, `payment-intents/${purchaseId}/confirm`), { method: 'POST' },
    )
  }

  function listSavedCards(orgId: string) {
    return api<{ data: NotificationCreditSavedCard[] }>(creditPath(orgId, 'saved-cards'))
  }

  function setupSavedCard(orgId: string, ownership: NotificationCreditCardOwnership) {
    return api<{ data: { setupId: string; clientSecret: string } }>(
      creditPath(orgId, 'saved-cards/setups'), { method: 'POST', body: { ownership, acceptedConsent: true } },
    )
  }

  function completeSavedCard(orgId: string, setupId: string) {
    return api<{ data: NotificationCreditSavedCard }>(
      creditPath(orgId, `saved-cards/setups/${encodeURIComponent(setupId)}/complete`), { method: 'POST' },
    )
  }

  function confirmOrganizationCard(orgId: string, cardId: string, body: NotificationCreditCardAttestation) {
    return api<{ data: NotificationCreditSavedCard }>(
      creditPath(orgId, `saved-cards/${encodeURIComponent(cardId)}/confirm`), { method: 'POST', body },
    )
  }

  function removeSavedCard(orgId: string, cardId: string) {
    return api<undefined>(creditPath(orgId, `saved-cards/${encodeURIComponent(cardId)}`), { method: 'DELETE' })
  }

  return {
    getBalance,
    listPurchases,
    listPackages,
    createCheckout,
    prepare, passkeyBegin, passkeyComplete, emailSend, emailVerify,
    paymentConfiguration, createPaymentIntent, confirmPaymentIntent,
    listSavedCards, setupSavedCard, completeSavedCard, confirmOrganizationCard, removeSavedCard,
  }
}
