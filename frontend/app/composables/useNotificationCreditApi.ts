import type {
  NotificationCreditBalance,
  NotificationCreditPackage,
  NotificationCreditPurchase,
  NotificationCreditCheckoutResponse,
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

  type Transaction = { packageId: number, transactionId: string }
  function approval<T>(orgId: string, path: string, body: object) {
    return api<{ data: T }>(`/api/v1/organizations/${orgId}/notification-credits/approvals/${path}`, { method: 'POST', body })
  }
  function prepare(orgId: string, packageId: number) {
    return approval<{ transactionId: string, organizationId: number | string, packageId: number, amount: number, currency: 'JPY', credits: number, stripePriceId: string | null }>(orgId, 'prepare', { packageId })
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

  return {
    getBalance,
    listPurchases,
    listPackages,
    createCheckout,
    prepare, passkeyBegin, passkeyComplete, emailSend, emailVerify,
  }
}
