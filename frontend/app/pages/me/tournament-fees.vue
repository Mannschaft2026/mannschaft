<script setup lang="ts">
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'
import type { MyTournamentFeeItem } from '~/types/tournament'
import type { WebAuthnReauthenticateBeginResponse } from '~/types/auth'
import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'

/**
 * F08.7.1: 大会参加費 Connect 決済ページ。
 *
 * 自分が対象の大会参加費を一覧表示し、未払い項目を
 * チェックアウト（Connect 決済）できる。
 *
 * フロー:
 *   ① 参加費一覧取得（GET /api/v1/tournament-fees/my）
 *   ② 未払い項目の「今すぐ支払う」ボタンをクリック
 *   ③ チェックアウト実行（POST /api/v1/tournament-fees/{feeId}/checkout）
 *   ④ 結果通知 + 一覧リロード
 */
definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const { run: runStripeOperation } = useStripeOperationNotice()
const { getMyTournamentFees, checkoutFee, prepareApproval, approvalStep } = useTournamentFeeApi()
const paymentApi = usePaymentApi()
const { retrievePaymentIntent } = useStripeSetup()
const route = useRoute()
const router = useRouter()
const notification = useNotification()
const { formatDate, formatDateTime } = useDatetime()

useHead({ title: t('tournamentFee.pageTitle') })

// ── 状態 ──────────────────────────────────────────────────────

const fees = ref<MyTournamentFeeItem[]>([])
const loading = ref(true)
const loadError = ref(false)

/** 処理中の feeId（重複送信防止） */
const processing = ref<string | null>(null)
type Prepared = Awaited<ReturnType<typeof prepareApproval>>['data']
type ActiveAttempt = { feeId: string; approvalId: string; idempotencyKey: string; itemId: number; memberPaymentId?: number }
const prepared = ref<Prepared | null>(null)
const preparedFeeId = ref<string | null>(null)
const active = ref<ActiveAttempt | null>(null)
const clientSecret = ref<string | null>(null)
const STORAGE_KEY = 'cmp261215:tournament-fee:attempt'
const passkeyAvailable = computed(() => import.meta.client === true && !!window.PublicKeyCredential && !!navigator.credentials)
const returnUrl = computed(() => import.meta.client ? new URL(route.path, window.location.origin).toString() : '')

function transaction() {
  if (!prepared.value) throw new Error('approval_not_prepared')
  return { transactionId: prepared.value.payment.transactionId }
}
async function authenticatePasskey() {
  const snapshot = prepared.value
  const feeId = preparedFeeId.value
  if (!snapshot || !feeId) return false
  const begin = (await approvalStep<WebAuthnReauthenticateBeginResponse>(feeId, 'passkey/begin', transaction())).data
  if (prepared.value !== snapshot) return false
  const credential = await navigator.credentials.get({ publicKey: {
    challenge: b64urlToBuf(begin.challenge), rpId: begin.rpId, timeout: begin.timeout,
    userVerification: 'required',
    allowCredentials: begin.allowCredentials.map(id => ({ type: 'public-key' as const, id: b64urlToBuf(id) })),
  } }) as PublicKeyCredential | null
  if (!credential || prepared.value !== snapshot) return false
  const assertion = credential.response as AuthenticatorAssertionResponse
  await approvalStep(feeId, 'passkey/complete', { ...transaction(), assertion: {
    credentialId: bufToB64url(credential.rawId), authenticatorData: bufToB64url(assertion.authenticatorData),
    clientDataJson: bufToB64url(assertion.clientDataJSON), signature: bufToB64url(assertion.signature),
    signCount: new DataView(assertion.authenticatorData).getUint32(33, false),
  } })
  return prepared.value === snapshot
}
async function sendEmailCode() {
  if (!preparedFeeId.value) throw new Error('approval_not_prepared')
  await approvalStep(preparedFeeId.value, 'email/send', transaction())
}
async function authenticateEmail(code: string) {
  const snapshot = prepared.value
  if (!snapshot || !preparedFeeId.value) return false
  await approvalStep(preparedFeeId.value, 'email/verify', { ...transaction(), code })
  return prepared.value === snapshot
}


// ── データ取得 ─────────────────────────────────────────────────

async function loadFees() {
  loading.value = true
  loadError.value = false
  try {
    const res = await getMyTournamentFees()
    fees.value = res.data.fees
  } catch {
    loadError.value = true
    notification.error(t('tournament.fees.error_load'))
  } finally {
    loading.value = false
  }
}

// ── チェックアウト ────────────────────────────────────────────

async function handleCheckout(fee: MyTournamentFeeItem) {
  if (processing.value || active.value) return
  processing.value = fee.feeId
  try {
    const result = await prepareApproval(fee.feeId)
    preparedFeeId.value = fee.feeId
    prepared.value = result.data
  } catch {
    notification.error(t('tournamentFee.checkoutError'))
  } finally {
    processing.value = null
  }
}
async function finishApproval() {
  const p = prepared.value
  const feeId = preparedFeeId.value
  if (!p || !feeId) return
  const key = crypto.randomUUID()
  active.value = { feeId, approvalId: p.payment.transactionId, idempotencyKey: key, itemId: p.payment.itemId }
  sessionStorage.setItem(STORAGE_KEY, JSON.stringify(active.value))
  prepared.value = null
  await resumeAttempt()
}
async function resumeAttempt() {
  const attempt = active.value
  if (!attempt || processing.value) return
  processing.value = attempt.feeId
  try {
    const result = await runStripeOperation(() => checkoutFee(attempt.feeId, { approvalId: attempt.approvalId, idempotencyKey: attempt.idempotencyKey }))
    if (!result.data.clientSecret) throw new Error('missing_client_secret')
    attempt.memberPaymentId = result.data.memberPaymentId
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify(attempt))
    clientSecret.value = result.data.clientSecret
  } catch {
    notification.error(t('tournamentFee.checkoutError'))
  } finally {
    processing.value = null
  }
}
async function checkPayment() {
  const attempt = active.value
  if (!attempt?.memberPaymentId) return
  processing.value = attempt.feeId
  try {
    const deadline = Date.now() + 10_000
    while (Date.now() < deadline) {
      const result = await paymentApi.getConnectCheckoutStatus(attempt.itemId, attempt.memberPaymentId)
      if (result.data.status === 'PAID') {
        active.value = null
        clientSecret.value = null
        sessionStorage.removeItem(STORAGE_KEY)
        notification.success(t('tournamentFee.checkoutSuccess'))
        await loadFees()
        return
      }
      await new Promise(resolve => setTimeout(resolve, 500))
    }
    clientSecret.value = null
    notification.info(t('payment.guardianBulkPayment.webhookPending'))
  } catch {
    clientSecret.value = null
    notification.error(t('tournamentFee.checkoutError'))
  } finally {
    processing.value = null
  }
}
async function onPaymentError() {
  clientSecret.value = null
  notification.error(t('tournamentFee.checkoutError'))
}

onMounted(async () => {
  await loadFees()
  try {
    const saved = JSON.parse(sessionStorage.getItem(STORAGE_KEY) ?? 'null') as ActiveAttempt | null
    if (saved?.feeId && saved.approvalId && saved.idempotencyKey && saved.itemId) active.value = saved
  } catch { sessionStorage.removeItem(STORAGE_KEY) }
  const redirectSecret = typeof route.query.payment_intent_client_secret === 'string'
    ? route.query.payment_intent_client_secret : null
  if (redirectSecret && active.value?.memberPaymentId) {
    const result = await retrievePaymentIntent(redirectSecret)
    await router.replace({ path: route.path })
    if (result.status !== 'error' && (result.paymentIntent.status === 'succeeded' || result.paymentIntent.status === 'processing')) {
      await checkPayment()
    } else notification.error(t('tournamentFee.checkoutError'))
  } else if (active.value) {
    if (active.value.memberPaymentId) await checkPayment()
    if (active.value) await resumeAttempt()
  }
})
</script>

<template>
  <div class="max-w-2xl mx-auto py-8 px-4">
    <h1 class="text-2xl font-bold mb-6">{{ t('tournamentFee.pageTitle') }}</h1>

    <!-- ローディング -->
    <div v-if="loading" class="flex justify-center py-12">
      <ProgressSpinner />
    </div>

    <!-- エラー -->
    <div
      v-else-if="loadError"
      class="rounded-lg bg-red-50 border border-red-200 px-6 py-6 text-center text-red-600"
    >
      {{ t('tournament.fees.error_load') }}
    </div>

    <!-- 参加費なし -->
    <div
      v-else-if="fees.length === 0"
      class="rounded-lg bg-surface-50 border border-surface-200 px-6 py-10 text-center text-surface-500"
    >
      {{ t('tournamentFee.noFees') }}
    </div>

    <!-- 参加費一覧 -->
    <div v-else class="flex flex-col gap-4">
      <div
        v-for="fee in fees"
        :key="fee.feeId"
        class="rounded-xl border border-surface-200 bg-surface-0 px-4 py-4 shadow-sm"
      >
        <div class="flex items-start justify-between gap-4">
          <!-- 参加費情報 -->
          <div class="flex-1 min-w-0">
            <p class="font-semibold text-surface-800 truncate">{{ fee.tournamentName }}</p>
            <p v-if="fee.divisionName" class="text-sm text-surface-500">{{ fee.divisionName }}</p>
            <p class="text-surface-700 mt-1">{{ fee.title }}</p>
            <div class="mt-2 flex flex-wrap gap-x-4 gap-y-1 text-sm text-surface-500">
              <span>
                {{ t('tournamentFee.faceAmount') }}: ¥{{ fee.faceAmount.toLocaleString() }}
              </span>
              <span class="font-medium text-surface-700">
                {{ t('tournamentFee.totalCharge') }}: ¥{{ fee.totalCharge.toLocaleString() }}
              </span>
              <span v-if="fee.dueDate">
                {{ t('tournamentFee.dueDate') }}: {{ formatDate(fee.dueDate) }}
              </span>
              <span v-if="fee.alreadyPaid && fee.paidAt">
                {{ t('tournamentFee.paidAt') }}: {{ formatDateTime(fee.paidAt) }}
              </span>
            </div>
          </div>

          <!-- 支払い状態 / ボタン -->
          <div class="flex-shrink-0">
            <Tag
              v-if="fee.alreadyPaid"
              :value="t('tournamentFee.paid')"
              severity="success"
            />
            <Button
              v-else
              :label="t('tournamentFee.payNow')"
              :loading="processing === fee.feeId"
              :disabled="processing !== null"
              size="small"
              @click="handleCheckout(fee)"
            />
          </div>
        </div>
      </div>
    </div>
    <PurchaseReauthDialog
      stripe-notice
      :open="Boolean(prepared)"
      :organization="prepared?.payment.recipient ?? ''"
      :item="prepared ? `${prepared.tournamentName} — ${prepared.feeTitle} — ${prepared.payment.beneficiaryName}` : ''"
      :amount="prepared ? `${prepared.payment.amount.toLocaleString()} ${prepared.payment.currency}` : ''"
      :passkey-available="passkeyAvailable" :email-available="true"
      :authenticate-passkey="authenticatePasskey" :send-email-code="sendEmailCode" :authenticate-email="authenticateEmail"
      @cancel="prepared = null" @authenticated="finishApproval"
    />
    <Dialog :visible="Boolean(clientSecret)" modal :closable="false" :header="t('tournamentFee.payNow')">
      <StripePaymentForm v-if="clientSecret" :client-secret="clientSecret" mode="payment" :return-url="returnUrl"
        @success="checkPayment" @error="onPaymentError" />
    </Dialog>
    <Button v-if="active && !clientSecret" :label="t('payment.membership.subscribe.retry')" @click="resumeAttempt" />
  </div>
</template>
