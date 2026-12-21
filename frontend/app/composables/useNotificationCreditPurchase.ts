import { useStripeOperationNotice } from './useStripeOperationNotice'
import type {
  NotificationCreditApprovalTransaction, NotificationCreditPackage,
  NotificationCreditPaymentIntent, NotificationCreditSavedCard,
} from '~/types/notification-credit'
import type NotificationCreditCardElement from '~/components/payment/NotificationCreditCardElement.vue'
import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'
import { parseApiError } from '~/utils/apiError'

type PaymentMode = 'hosted' | 'embedded' | 'unavailable'

export function useNotificationCreditPurchase(options: {
  orgId: Ref<string>
  paymentMode: Ref<PaymentMode>
  savedCards: Ref<NotificationCreditSavedCard[]>
  packages: Ref<NotificationCreditPackage[]>
  reload: () => Promise<void>
}) {
  const { orgId, paymentMode, savedCards, packages, reload } = options
  const { t } = useI18n()
  const { run: runStripeOperation } = useStripeOperationNotice()
  const toast = useToast()
  const creditApi = useNotificationCreditApi()
  const { confirmPaymentAction } = useStripeSetup()
  const purchasingId = ref<number | null>(null)

  type Prepared = Awaited<ReturnType<typeof creditApi.prepare>>['data']
  const prepared = ref<Prepared | null>(null)
  const cardElement = ref<InstanceType<typeof NotificationCreditCardElement> | null>(null)
  const cardReady = ref(false)
  const selectedCardId = ref<string>()
  const checkingPurchaseId = ref<number | null>(null)
  const finishingPayment = ref(false)
  const paymentNeedsRetry = ref(false)
  let retryPaymentRequest: (NotificationCreditApprovalTransaction & { paymentMethodId?: string }) | null = null
  const confirmedCards = computed(() => savedCards.value.filter(card => card.state === 'CONFIRMED' && card.available))
  const payingPackage = computed(() => packages.value.find(pkg => pkg.id === purchasingId.value))
  const selectedPaymentMethod = computed(() => {
    if (paymentMode.value !== 'embedded') return undefined
    const card = confirmedCards.value.find(card => card.id === selectedCardId.value)
    return card ? t('notificationCredit.maskedCard', { brand: card.brand ?? '', last4: card.last4 ?? '' }) : t('notificationCredit.oneTimeCard')
  })
  watch(selectedCardId, () => { cardReady.value = false }, { flush: 'sync' })
  let generation = 0
  const checkoutStarted = ref(false)
  const passkeyAvailable = computed(() => import.meta.client === true && !!window.PublicKeyCredential && !!navigator.credentials)
  const selectedPackage = computed(() => packages.value.find(pkg => pkg.id === prepared.value?.packageId))
  function invalidatePurchase() {
    generation++
    prepared.value = null
    purchasingId.value = null
    checkoutStarted.value = false
    selectedCardId.value = undefined
    cardReady.value = false
    checkingPurchaseId.value = null
    paymentNeedsRetry.value = false
    retryPaymentRequest = null
  }
  onBeforeUnmount(invalidatePurchase)
  function transaction() {
    const p = prepared.value
    if (!p) throw new Error('purchase_not_prepared')
    return selectedCardId.value
      ? { packageId: p.packageId, transactionId: p.transactionId, savedCardId: selectedCardId.value }
      : { packageId: p.packageId, transactionId: p.transactionId }
  }
  function purchaseErrorMessage(error: unknown): string {
    const apiError = parseApiError(error)
    return apiError.code === 'PAYMENT_APPROVAL_001' && apiError.message
      ? apiError.message
      : t('notificationCredit.checkoutFailed')
  }
  function handlePurchase(packageId: number) {
    if (purchasingId.value !== null || checkingPurchaseId.value !== null
      || !orgId.value || paymentMode.value === 'unavailable') return
    purchasingId.value = packageId
    if (paymentMode.value === 'hosted') void preparePurchase(packageId)
  }

  const preparingPurchase = ref(false)
  async function preparePurchase(packageId: number) {
    if (preparingPurchase.value) return
    preparingPurchase.value = true
    const current = ++generation
    const id = orgId.value
    try {
      const savedCard = selectedCardId.value
      if (paymentMode.value === 'embedded' && !savedCard && !await cardElement.value?.validate()) return
      if (current !== generation || id !== orgId.value) return
      const res = savedCard ? await creditApi.prepare(id, packageId, savedCard) : await creditApi.prepare(id, packageId)
      if (current !== generation || id !== orgId.value || savedCard !== selectedCardId.value) return
      const p = res.data
      if (String(p.organizationId) !== id || p.packageId !== packageId || p.currency !== 'JPY' || !Number.isSafeInteger(p.amount) || p.amount < 0 || !p.transactionId) throw new Error('invalid_purchase_snapshot')
      if (paymentMode.value === 'embedded' && p.amount !== payingPackage.value?.priceJpy) {
        throw new Error('purchase_amount_changed')
      }
      prepared.value = p
    } catch (e) {
      if (current !== generation) return
      console.error('購入準備失敗', e)
      toast.add({ severity: 'error', summary: purchaseErrorMessage(e), life: 3000 })
      invalidatePurchase()
    } finally {
      preparingPurchase.value = false
    }
  }
  async function authenticatePasskey(): Promise<boolean> {
    const current = generation
    const id = orgId.value
    const tx = transaction()
    const begin = (await creditApi.passkeyBegin(id, tx)).data
    if (current !== generation) return false
    const credential = await navigator.credentials.get({ publicKey: {
      challenge: b64urlToBuf(begin.challenge), rpId: begin.rpId, timeout: begin.timeout,
      userVerification: 'required',
      allowCredentials: begin.allowCredentials.map(id => ({ type: 'public-key' as const, id: b64urlToBuf(id) })),
    } }) as PublicKeyCredential | null
    if (!credential || current !== generation) return false
    const assertion = credential.response as AuthenticatorAssertionResponse
    await creditApi.passkeyComplete(id, tx, {
      credentialId: bufToB64url(credential.rawId), authenticatorData: bufToB64url(assertion.authenticatorData),
      clientDataJson: bufToB64url(assertion.clientDataJSON), signature: bufToB64url(assertion.signature),
      signCount: new DataView(assertion.authenticatorData).getUint32(33, false),
    })
    return current === generation
  }
  async function sendEmailCode() { await creditApi.emailSend(orgId.value, transaction()) }
  async function authenticateEmail(code: string) {
    const current = generation
    await creditApi.emailVerify(orgId.value, transaction(), code)
    return current === generation
  }
  async function finishPurchase() {
    if (!prepared.value || checkoutStarted.value) return
    checkoutStarted.value = true
    if (paymentMode.value === 'embedded') {
      await finishEmbeddedPurchase()
      return
    }
    await retryHostedPurchase()
  }

  function needsPaymentRetry(error: unknown): boolean {
    const { code, status } = parseApiError(error)
    if (code === 'PAYMENT_006' || code === 'NC_004') return true
    if (code === 'PAYMENT_APPROVAL_001') return false
    return status === undefined || status >= 500 || status === 408 || status === 429
  }

  async function retryHostedPurchase() {
    if (finishingPayment.value || !prepared.value) return
    const current = generation
    const id = orgId.value
    const tx = transaction()
    finishingPayment.value = true
    paymentNeedsRetry.value = false
    try {
      const res = await runStripeOperation(() => creditApi.createCheckout(id, tx.packageId, tx.transactionId))
      if (current === generation && id === orgId.value) window.location.href = res.data.checkoutUrl
    } catch (error) {
      if (current !== generation || id !== orgId.value) return
      if (needsPaymentRetry(error)) paymentNeedsRetry.value = true
      else invalidatePurchase()
      toast.add({ severity: 'error', summary: purchaseErrorMessage(error), life: 3000 })
    } finally {
      finishingPayment.value = false
    }
  }

  async function finishEmbeddedPurchase() {
    const current = generation
    const id = orgId.value
    const tx = transaction()
    finishingPayment.value = true
    try {
      if (tx.savedCardId) {
        retryPaymentRequest = tx
      } else {
        // Stripe.js がカードを参照化するのも、Mannschaft の本人確認が済んでから。
        const paymentMethodId = await cardElement.value?.createPaymentMethod()
        if (current !== generation || id !== orgId.value) return
        if (!paymentMethodId) {
          prepared.value = null
          checkoutStarted.value = false
          return
        }
        retryPaymentRequest = { ...tx, paymentMethodId }
      }
    } catch {
      if (current !== generation) return
      toast.add({ severity: 'error', summary: t('notificationCredit.cardFormFailed'), life: 3000 })
      prepared.value = null
      checkoutStarted.value = false
      return
    } finally {
      finishingPayment.value = false
    }
    await retryConfirmation()
  }

  async function showPaymentResult(result: NotificationCreditPaymentIntent, id: string, current: number) {
    if (current !== generation || id !== orgId.value) return
    checkingPurchaseId.value = result.purchaseId
    if (result.status === 'requires_action') {
      const action = await confirmPaymentAction({ clientSecret: result.clientSecret, returnUrl: window.location.href })
      if (current !== generation || id !== orgId.value) return
      if (action.status === 'error') {
        toast.add({ severity: 'error', summary: action.message, life: 3000 })
        paymentNeedsRetry.value = true
        return
      }
      const confirmation = (await runStripeOperation(() => creditApi.confirmPaymentIntent(id, result.purchaseId))).data
      if (current !== generation || id !== orgId.value) return
      if (confirmation.status === 'requires_action') {
        paymentNeedsRetry.value = true
        return
      }
      result = confirmation
    }
    if (result.status === 'requires_payment_method' || result.status === 'canceled') {
      toast.add({ severity: 'error', summary: t('notificationCredit.paymentDeclined'), life: 3000 })
    } else {
      toast.add({ severity: 'info', summary: t('notificationCredit.paymentAccepted'), life: 3000 })
    }
    invalidatePurchase()
    await reload()
  }

  async function retryConfirmation() {
    if (finishingPayment.value) return
    const id = orgId.value
    const purchaseId = checkingPurchaseId.value
    const request = retryPaymentRequest
    if (!id || (!purchaseId && !request)) return
    const current = generation
    finishingPayment.value = true
    paymentNeedsRetry.value = false
    try {
      const res = purchaseId
        ? await runStripeOperation(() => creditApi.confirmPaymentIntent(id, purchaseId))
        : request && await runStripeOperation(() => creditApi.createPaymentIntent(id, request))
      if (res) await showPaymentResult(res.data, id, current)
    } catch (error) {
      if (current !== generation || id !== orgId.value) return
      // 応答が途切れた場合や確認が一時閉鎖中の場合は、同じ取引を再送する。
      const temporarilyClosed = purchaseId !== null && parseApiError(error).code === 'FEATURE_GATE_001'
      if (needsPaymentRetry(error) || temporarilyClosed) paymentNeedsRetry.value = true
      else invalidatePurchase()
      toast.add({ severity: 'error', summary: purchaseErrorMessage(error), life: 3000 })
    } finally {
      finishingPayment.value = false
    }
  }

  function retryPayment() {
    return paymentMode.value === 'hosted' ? retryHostedPurchase() : retryConfirmation()
  }

  function resumePurchase(id: number) {
    checkingPurchaseId.value = id
    if (!orgId.value) {
      paymentNeedsRetry.value = true
      return
    }
    return retryConfirmation()
  }

  return {
    prepared, purchasingId, cardElement, cardReady, selectedCardId, checkingPurchaseId,
    finishingPayment, paymentNeedsRetry, preparingPurchase, confirmedCards,
    payingPackage, selectedPaymentMethod, passkeyAvailable, selectedPackage,
    invalidatePurchase, handlePurchase, preparePurchase, authenticatePasskey,
    sendEmailCode, authenticateEmail, finishPurchase, retryPayment, resumePurchase, checkoutStarted,
  }
}
