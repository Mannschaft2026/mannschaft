import { useStripeOperationNotice } from './useStripeOperationNotice'
import { loadStripe } from '@stripe/stripe-js'
import type {
  Stripe,
  StripeElements,
  StripePaymentElement,
  SetupIntent,
  PaymentIntent,
  StripeError,
} from '@stripe/stripe-js'

/**
 * F08.9 P5 継続課金: Stripe.js のクライアント統合ヘルパー。
 *
 * 会費加入フロー（設計書 04_ui_i18n.md §2.2 / 02_api_design.md §4.1）:
 *   1. BE: POST /api/v1/me/payment-methods/setup-intent → clientSecret 取得
 *   2. 本 composable: PaymentElement をマウントしカード情報を収集
 *   3. confirmSetup（redirect:'if_required'）で SetupIntent を確定し PaymentMethod を得る
 *      - 3DS が必要なカードはブラウザリダイレクトで認証ページへ遷移する
 *   4. BE: POST /confirm（PaymentMethod を Customer へ attach＋既定設定）
 *   5. BE: POST /payment-items/{itemId}/subscribe
 *
 * 設計原則:
 *   - any 禁止（@stripe/stripe-js の公式型のみ使用）。
 *   - エラーは握り潰さず型付き結果（StripeSetupResult）で返す（根治治療原則）。
 *   - publishableKey 未設定は明示エラー（症状を隠さない）。
 *   - client_secret は localStorage/sessionStorage に保存しない・ログに出さない。
 */

/** confirmSetup の戻り値。成功・エラー・リダイレクト（戻り値なし）の 3 分岐を型で表現する。 */
export type StripeSetupResult =
  | { status: 'succeeded'; paymentMethodId: string }
  | { status: 'error'; message: string }

/** retrieveSetupIntent の戻り値（3DS 復帰時に状態を確認する）。 */
export type RetrieveSetupIntentResult =
  | { status: 'ok'; setupIntent: SetupIntent }
  | { status: 'error'; message: string }

/** retrievePaymentIntent の戻り値（3DS 復帰時に状態を確認する）。 */
export type RetrievePaymentIntentResult =
  | { status: 'ok'; paymentIntent: PaymentIntent }
  | { status: 'error'; message: string }

/**
 * confirmPayment の戻り値（F22.1 謝礼エスクローの manual-capture PaymentIntent 用）。
 *   - succeeded: 与信（amount_capturable）確定。manual capture では PaymentIntent.status は
 *     'requires_capture' になる（capture は BE が webhook 後に行う）。
 *   - error: Stripe の error.message を含む（握り潰さない）。
 *   - リダイレクト（3DS）発生時は本関数が解決せずブラウザが returnUrl へ遷移する。
 */
export type StripePaymentResult =
  | { status: 'succeeded'; paymentIntentStatus: PaymentIntent['status'] }
  | { status: 'error'; message: string }

/**
 * Billing Center PR6b-1 AC-73: `confirmPaymentAction` の戻り値。
 * `confirmPayment`（{@link StripePaymentResult}）と同じ 2 分岐（succeeded / error）だが、
 * `handleNextAction` はマウント済み `elements` を要求しないため専用の関数として分離する。
 */
export type StripePaymentActionResult =
  | { status: 'succeeded'; paymentIntentStatus: PaymentIntent['status'] }
  | { status: 'error'; message: string }

export function useStripeSetup() {
  const config = useRuntimeConfig()
  const { t } = useI18n()
  const { run: runStripeOperation } = useStripeOperationNotice()

  // loadStripe の遅延シングルトン。複数回マウントしても Stripe.js は 1 度だけロードする。
  let stripePromise: Promise<Stripe | null> | null = null

  /**
   * Stripe インスタンスを取得する（遅延シングルトン）。
   * publishableKey 未設定の場合は明示的に例外を投げる（症状を隠さない）。
   */
  async function getStripe(): Promise<Stripe> {
    const publishableKey = config.public.stripePublishableKey
    if (!publishableKey) {
      throw new Error(t('payment.membership.subscribe.keyMissing'))
    }
    if (!stripePromise) {
      stripePromise = loadStripe(publishableKey)
    }
    const stripe = await stripePromise
    if (!stripe) {
      // loadStripe が null を返す = スクリプトロード失敗。再試行できるよう singleton を破棄する。
      stripePromise = null
      throw new Error(t('payment.membership.subscribe.loadFailed'))
    }
    return stripe
  }

  /**
   * clientSecret から Elements を生成し、指定 DOM へ PaymentElement をマウントする。
   * 呼び出し側は戻り値の elements を confirmSetup に渡し、unmount で破棄すること。
   */
  async function mountPaymentElement(
    clientSecret: string,
    domId: string,
  ): Promise<{
    stripe: Stripe
    elements: StripeElements
    paymentElement: StripePaymentElement
    unmount: () => void
  }> {
    const stripe = await getStripe()
    const elements = stripe.elements({ clientSecret })
    const paymentElement = elements.create('payment')
    paymentElement.mount(`#${domId}`)
    const unmount = () => {
      // unmount → destroy の順で DOM とリスナを完全に解放する。
      paymentElement.unmount()
      paymentElement.destroy()
    }
    return { stripe, elements, paymentElement, unmount }
  }

  /**
   * SetupIntent を確定する（redirect:'if_required'）。
   *   - 成功（非リダイレクト）: { status:'succeeded', paymentMethodId } を返す。
   *   - 3DS 等のリダイレクト発生時: ブラウザが returnUrl へ遷移し本関数は解決しない（戻り値なし）。
   *   - エラー: Stripe の error.message を含む { status:'error' } を返す（握り潰さない）。
   */
  async function confirmSetup(params: {
    stripe: Stripe
    elements: StripeElements
    returnUrl: string
  }): Promise<StripeSetupResult> {
    const { stripe, elements, returnUrl } = params
    const result = await runStripeOperation(() => stripe.confirmSetup({
      elements,
      confirmParams: { return_url: returnUrl },
      redirect: 'if_required',
    }))

    if (result.error) {
      return {
        status: 'error',
        message: result.error.message ?? t('payment.membership.subscribe.genericError'),
      }
    }

    const paymentMethodId = extractPaymentMethodId(result.setupIntent?.payment_method)
    if (!paymentMethodId) {
      // 成功なのに PaymentMethod が取れない = 想定外の状態。隠さず明示エラーにする。
      return { status: 'error', message: t('payment.membership.subscribe.noPaymentMethod') }
    }
    return { status: 'succeeded', paymentMethodId }
  }

  /**
   * 3DS リダイレクト復帰用に SetupIntent を取得する。
   * returnUrl に付与された setup_intent_client_secret から状態を確認する。
   */
  async function retrieveSetupIntent(clientSecret: string): Promise<RetrieveSetupIntentResult> {
    const stripe = await getStripe()
    const result = await stripe.retrieveSetupIntent(clientSecret)
    if (result.error) {
      return {
        status: 'error',
        message: result.error.message ?? t('payment.membership.subscribe.genericError'),
      }
    }
    if (!result.setupIntent) {
      return { status: 'error', message: t('payment.membership.subscribe.genericError') }
    }
    return { status: 'ok', setupIntent: result.setupIntent }
  }

  /** 3DS リダイレクト復帰用に PaymentIntent を取得する。 */
  async function retrievePaymentIntent(clientSecret: string): Promise<RetrievePaymentIntentResult> {
    const stripe = await getStripe()
    const result = await stripe.retrievePaymentIntent(clientSecret)
    if (result.error) {
      return {
        status: 'error',
        message: result.error.message ?? t('payment.membership.subscribe.genericError'),
      }
    }
    if (!result.paymentIntent) {
      return { status: 'error', message: t('payment.membership.subscribe.genericError') }
    }
    return { status: 'ok', paymentIntent: result.paymentIntent }
  }

  /**
   * PaymentIntent を確定する（F22.1 謝礼エスクローの manual-capture・redirect:'if_required'）。
   *   - 成功（非リダイレクト）: { status:'succeeded', paymentIntentStatus } を返す。
   *     manual capture では通常 'requires_capture'（与信のみ・資金未移動）。
   *   - 3DS 等のリダイレクト発生時: ブラウザが returnUrl へ遷移し本関数は解決しない（戻り値なし）。
   *   - エラー: Stripe の error.message を含む { status:'error' } を返す（握り潰さない）。
   */
  async function confirmPayment(params: {
    stripe: Stripe
    elements: StripeElements
    returnUrl: string
  }): Promise<StripePaymentResult> {
    const { stripe, elements, returnUrl } = params
    const result = await runStripeOperation(() => stripe.confirmPayment({
      elements,
      confirmParams: { return_url: returnUrl },
      redirect: 'if_required',
    }))

    if (result.error) {
      return {
        status: 'error',
        message: result.error.message ?? t('payment.membership.subscribe.genericError'),
      }
    }

    if (!result.paymentIntent) {
      // 成功なのに PaymentIntent が取れない = 想定外の状態。隠さず明示エラーにする。
      return { status: 'error', message: t('payment.membership.subscribe.genericError') }
    }
    return { status: 'succeeded', paymentIntentStatus: result.paymentIntent.status }
  }

  /**
   * Billing Center PR6b-1 AC-73: プラン変更の 3DS を **clientSecret だけ**で発火する。
   *
   * <p>既存 {@link confirmPayment} はマウント済み `elements`（PaymentElement を出す画面）を
   * 要求するため、プラン変更ダイアログのように PaymentElement を表示しない画面では使えない。
   * `stripe.handleNextAction({ clientSecret })` は Stripe が自前で 3DS のモーダル/リダイレクトを
   * 処理するため、呼び出し側は clientSecret を渡すだけでよい。</p>
   *
   * <p>`returnUrl` は現状 `handleNextAction` には渡さない（AC-72: in-page 解決が主系であり
   * リダイレクトを要しない）。将来リダイレクト系の 3DS 経路が必要になった場合の呼び出し規約を
   * 固定するためシグネチャに残す。</p>
   *
   * <p>AC-59: clientSecret を localStorage/sessionStorage へ書かない（Stripe.js に一度渡すだけで
   * 本 composable 側では一切保持しない）。</p>
   */
  async function confirmPaymentAction(params: {
    clientSecret: string
    returnUrl: string
  }): Promise<StripePaymentActionResult> {
    const stripe = await getStripe()
    const result = await runStripeOperation(() => stripe.handleNextAction({ clientSecret: params.clientSecret }))

    if (result.error) {
      return {
        status: 'error',
        message: result.error.message ?? t('payment.membership.subscribe.genericError'),
      }
    }

    if (!result.paymentIntent) {
      return { status: 'error', message: t('payment.membership.subscribe.genericError') }
    }
    return { status: 'succeeded', paymentIntentStatus: result.paymentIntent.status }
  }

  return {
    getStripe,
    mountPaymentElement,
    confirmSetup,
    confirmPayment,
    confirmPaymentAction,
    retrieveSetupIntent,
    retrievePaymentIntent,
  }
}

/**
 * SetupIntent.payment_method（string | null | PaymentMethod オブジェクト）から ID 文字列を抽出する。
 * confirm 後は通常 string で返るが、expand 時はオブジェクトのため両対応する。
 */
function extractPaymentMethodId(
  paymentMethod: SetupIntent['payment_method'] | undefined,
): string | null {
  if (!paymentMethod) {
    return null
  }
  if (typeof paymentMethod === 'string') {
    return paymentMethod
  }
  return paymentMethod.id ?? null
}

// StripeError 型を re-export し、呼び出し側がエラー型を参照できるようにする。
export type { StripeError }
