<script setup lang="ts">
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'
import type { components } from '~/types/generated/index'
import type { WebAuthnReauthenticateBeginResponse } from '~/types/auth'
import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'

type TournamentFeeResponse = components['schemas']['TournamentFeeResponse']
type CheckoutResponse = components['schemas']['CheckoutResponse']

definePageMeta({ layout: 'team', middleware: 'auth' })

const { t } = useI18n()
const { run: runStripeOperation } = useStripeOperationNotice()
const route = useRoute()
const teamSlug = String(route.params.slug)
const tId = Number(route.params.tId)
// orgId はクエリパラメータ経由で受け取る（大会は組織に属するため）
const orgId = String(route.query.orgId ?? '')

const { listFees, checkout, checkoutStatus, prepareApproval, approvalStep } = useTournamentFee(orgId, tId)
const { resolveTeamNumericId } = useScopeNumericId()
const teamId = ref<string | null>(null)
const notification = useNotification()

// ===== 一覧 =====
const fees = ref<TournamentFeeResponse[]>([])
const loading = ref(true)

async function loadFees() {
  loading.value = true
  try {
    if (!teamId.value) throw new Error('team_not_resolved')
    fees.value = await listFees(teamId.value)
  } catch {
    notification.error(t('tournament.fees.error_load'))
  } finally {
    loading.value = false
  }
}

// ===== 支払い =====
const checkingOutFeeId = ref<string | null>(null)

type Prepared = Awaited<ReturnType<typeof prepareApproval>>['data']
type Attempt = { feeId: string; teamId: string; approvalId: string; idempotencyKey: string }
const prepared = ref<Prepared | null>(null)
const preparedFeeId = ref<string | null>(null)
const activeAttempt = ref<Attempt | null>(null)
const STORAGE_KEY = `cmp261215:tournament-team:${orgId}:${tId}:${teamSlug}`
const passkeyAvailable = computed(() => import.meta.client === true && !!window.PublicKeyCredential && !!navigator.credentials)
function transaction() {
  if (!prepared.value) throw new Error('approval_not_prepared')
  return { transactionId: prepared.value.transactionId }
}
async function authenticatePasskey() {
  const snapshot = prepared.value
  const feeId = preparedFeeId.value
  const targetTeam = teamId.value
  if (!snapshot || !feeId || !targetTeam) return false
  const begin = (await approvalStep<WebAuthnReauthenticateBeginResponse>(feeId, targetTeam, 'passkey/begin', transaction())).data
  if (prepared.value !== snapshot) return false
  const credential = await navigator.credentials.get({ publicKey: {
    challenge: b64urlToBuf(begin.challenge), rpId: begin.rpId, timeout: begin.timeout,
    userVerification: 'required',
    allowCredentials: begin.allowCredentials.map(id => ({ type: 'public-key' as const, id: b64urlToBuf(id) })),
  } }) as PublicKeyCredential | null
  if (!credential || prepared.value !== snapshot) return false
  const assertion = credential.response as AuthenticatorAssertionResponse
  await approvalStep(feeId, targetTeam, 'passkey/complete', { ...transaction(), assertion: {
    credentialId: bufToB64url(credential.rawId), authenticatorData: bufToB64url(assertion.authenticatorData),
    clientDataJson: bufToB64url(assertion.clientDataJSON), signature: bufToB64url(assertion.signature),
    signCount: new DataView(assertion.authenticatorData).getUint32(33, false),
  } })
  return prepared.value === snapshot
}
async function sendEmailCode() {
  if (!preparedFeeId.value || !teamId.value) throw new Error('approval_not_prepared')
  await approvalStep(preparedFeeId.value, teamId.value, 'email/send', transaction())
}
async function authenticateEmail(code: string) {
  const snapshot = prepared.value
  if (!snapshot || !preparedFeeId.value || !teamId.value) return false
  await approvalStep(preparedFeeId.value, teamId.value, 'email/verify', { ...transaction(), code })
  return prepared.value === snapshot
}
async function handleCheckout(fee: TournamentFeeResponse) {
  if (!fee.id || !teamId.value || activeAttempt.value) return
  checkingOutFeeId.value = fee.id
  try {
    const result = await prepareApproval(fee.id, teamId.value)
    if (!result.data.transactionId || result.data.currency !== 'JPY'
        || !Number.isSafeInteger(result.data.amount) || result.data.amount <= 0) throw new Error('invalid_snapshot')
    preparedFeeId.value = fee.id
    prepared.value = result.data
  } catch {
    notification.error(t('tournament.fees.error_checkout'))
  } finally { checkingOutFeeId.value = null }
}
async function finishApproval() {
  if (!prepared.value || !preparedFeeId.value || !teamId.value) return
  const attempt: Attempt = { feeId: preparedFeeId.value, teamId: teamId.value,
    approvalId: prepared.value.transactionId, idempotencyKey: crypto.randomUUID() }
  activeAttempt.value = attempt
  sessionStorage.setItem(STORAGE_KEY, JSON.stringify(attempt))
  prepared.value = null
  await resumeCheckout()
}
async function resumeCheckout() {
  const attempt = activeAttempt.value
  if (!attempt || checkingOutFeeId.value) return
  checkingOutFeeId.value = attempt.feeId
  try {
    const result: CheckoutResponse = await runStripeOperation(() => checkout(attempt.feeId, attempt.teamId, attempt.approvalId, attempt.idempotencyKey))
    if (!result.checkoutUrl) throw new Error('missing_checkout_url')
    const url = new URL(result.checkoutUrl, window.location.origin)
    const stripeUrl = url.protocol === 'https:' && url.hostname === 'checkout.stripe.com'
    const completionUrl = url.origin === window.location.origin && url.pathname === route.path
    if (!stripeUrl && !completionUrl) throw new Error('invalid_checkout_url')
    notification.info(t('tournament.fees.checkout_redirect'))
    window.location.href = url.toString()
  } catch {
    notification.error(t('tournament.fees.error_checkout'))
  } finally { checkingOutFeeId.value = null }
}

async function verifyResult() {
  const attempt = activeAttempt.value
  if (!attempt) return
  checkingOutFeeId.value = attempt.feeId
  try {
    const deadline = Date.now() + 10_000
    while (Date.now() < deadline) {
      const result = await checkoutStatus(attempt.feeId, attempt.teamId, attempt.approvalId, attempt.idempotencyKey)
      if (result.data.status === 'PAID') {
        activeAttempt.value = null
        sessionStorage.removeItem(STORAGE_KEY)
        notification.success(t('tournamentFee.checkoutSuccess'))
        await loadFees()
        return
      }
      if (result.data.status === 'CANCELLED' || result.data.status === 'REFUNDED') {
        activeAttempt.value = null
        sessionStorage.removeItem(STORAGE_KEY)
        notification.error(t('tournament.fees.error_checkout'))
        await loadFees()
        return
      }
      await new Promise(resolve => setTimeout(resolve, 500))
    }
    notification.info(t('payment.guardianBulkPayment.webhookPending'))
  } catch { notification.error(t('tournament.fees.error_checkout')) }
  finally { checkingOutFeeId.value = null }
}

// ===== ヘルパー =====
function formatAmount(fee: TournamentFeeResponse): string {
  if (fee.amount == null) return '-'
  const currency = fee.currency ?? 'JPY'
  return new Intl.NumberFormat('ja-JP', { style: 'currency', currency }).format(fee.amount)
}

const { formatDate } = useDatetime()

function formatDueDate(fee: TournamentFeeResponse): string {
  if (!fee.paymentDue) return '-'
  return formatDate(fee.paymentDue)
}

function isOverdue(fee: TournamentFeeResponse): boolean {
  if (!fee.paymentDue) return false
  return new Date(fee.paymentDue) < new Date()
}

onMounted(async () => {
  if (!orgId) {
    notification.error(t('tournament.fees.error_org_missing'))
    return
  }
  try {
    teamId.value = String(await resolveTeamNumericId(teamSlug))
    const saved = JSON.parse(sessionStorage.getItem(STORAGE_KEY) ?? 'null') as Attempt | null
    if (saved?.teamId === teamId.value && saved.feeId && saved.approvalId && saved.idempotencyKey) activeAttempt.value = saved
    await loadFees()
    if (route.query.payment === 'success' && activeAttempt.value) await verifyResult()
  } catch { notification.error(t('tournament.fees.error_load')) }
})
</script>

<template>
  <div>
    <div class="mb-6">
      <PageHeader :title="$t('tournament.fees.title')" :back-to="`/teams/${teamSlug}/tournaments`" :back-label="$t('tournament.fees.title')" />
    </div>

    <PageLoading v-if="loading" size="40px" />
    <template v-else>
      <DashboardEmptyState
        v-if="fees.length === 0"
        icon="pi pi-money-bill"
        :message="$t('tournament.fees.empty')"
      />
      <div v-else class="grid gap-4 sm:grid-cols-2">
        <SectionCard
          v-for="fee in fees"
          :key="fee.id"
        >
          <div class="flex items-start justify-between gap-3">
            <div class="min-w-0 flex-1">
              <h3 class="truncate text-sm font-semibold">{{ fee.title || $t('tournament.fees.title') }}</h3>
              <p class="mt-1 text-xl font-bold text-primary-600">{{ formatAmount(fee) }}</p>
              <div class="mt-2 flex flex-wrap gap-2 text-xs text-surface-500">
                <span>{{ $t('tournament.fees.due_date') }}: {{ formatDueDate(fee) }}</span>
                <span
                  v-if="isOverdue(fee)"
                  class="rounded bg-red-100 px-1.5 py-0.5 text-red-600"
                >
                  {{ $t('tournament.fees.overdue') }}
                </span>
              </div>
            </div>
            <div class="shrink-0">
              <Button
                :label="$t('tournament.fees.pay')"
                icon="pi pi-credit-card"
                size="small"
                :loading="checkingOutFeeId === fee.id"
                :disabled="Boolean(activeAttempt)"
                @click="handleCheckout(fee)"
              />
            </div>
          </div>
        </SectionCard>
      </div>
    </template>
    <PurchaseReauthDialog
      stripe-notice
      :open="Boolean(prepared)" :organization="prepared?.recipient ?? ''"
      :item="prepared ? `${prepared.tournamentName} — ${prepared.feeTitle} — ${prepared.teamName} — ${prepared.organizerName}` : ''"
      :amount="prepared ? `${prepared.amount.toLocaleString()} ${prepared.currency}` : ''"
      :passkey-available="passkeyAvailable" :email-available="true"
      :authenticate-passkey="authenticatePasskey" :send-email-code="sendEmailCode" :authenticate-email="authenticateEmail"
      @cancel="prepared = null" @authenticated="finishApproval"
    />
    <Button v-if="activeAttempt" :label="$t('payment.membership.subscribe.retry')" @click="resumeCheckout" />
  </div>
</template>
