<script setup lang="ts">
import BillingHandoverCardRegistration from './BillingHandoverCardRegistration.vue'
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'
import PurchaseReauthDialog from '~/components/payment/PurchaseReauthDialog.vue'

type PaymentPhase = 'READY' | 'SCHEDULED' | 'COLLECTING' | 'REAPPROVAL_REQUIRED' | 'PAID' | 'EXPIRED'

interface Quote {
  transactionId: string
  scopeKind: 'TEAM' | 'ORG'
  scopeId: number
  handoverRequestId: string
  productName: string
  amountNow: number
  initialTaxAmount: number
  monthlyAmount: number
  currency: string
  firstChargeAt: string
  nextPeriodStart: string
  paymentMethodRegistered: boolean
  cardBrand: string
  cardLast4: string
}

interface PaymentStatus {
  paymentPhase: PaymentPhase
  graceExpiresAt?: string
}

const props = defineProps<{ scopeKind: 'TEAM' | 'ORG', scopeId: number, requestId: string }>()
const { t, locale } = useI18n()
const { formatDate, formatDateTime } = useDatetime()
const { handleApiError } = useErrorHandler()
const { run } = useStripeOperationNotice()
const api = useApi()
const base = computed(() => `/api/v1/${props.scopeKind === 'TEAM' ? 'teams' : 'organizations'}/${props.scopeId}/billing/payer-handover-requests/${props.requestId}`)
const approvalsPath = computed(() => `${base.value}/acceptance/approvals`)
const cardPath = computed(() => `${base.value}/card-setup`)
const approval = usePaymentApprovalChallenges(() => approvalsPath.value, () => ({}), 'transactionId')
const quote = shallowRef<Quote | null>(null)
const status = shallowRef<PaymentStatus | null>(null)
const registeredCard = shallowRef<{ brand: string, last4: string } | null>(null)
const busy = ref(false)
const registering = ref(false)
let generation = 0

const canApprove = computed(() => status.value?.paymentPhase === 'READY' || status.value?.paymentPhase === 'REAPPROVAL_REQUIRED')

function isPhase(phase: string): phase is PaymentPhase {
  return ['READY', 'SCHEDULED', 'COLLECTING', 'REAPPROVAL_REQUIRED', 'PAID', 'EXPIRED'].includes(phase)
}

async function load() {
  if (busy.value) return
  const current = generation
  busy.value = true
  status.value = null
  registeredCard.value = null
  try {
    const { data } = await run(() => api<{ data: PaymentStatus }>(approvalsPath.value))
    if (current !== generation) return
    if (!data || !isPhase(data.paymentPhase)) throw new Error('billing_handover_payment_status_missing')
    status.value = data
    if (data.paymentPhase === 'READY') {
      const result = await run(() => api<{ data: { brand: string, last4: string } | null }>(cardPath.value))
      if (current !== generation) return
      if (result.data?.brand && /^\d{4}$/.test(result.data.last4)) registeredCard.value = result.data
    }
  } catch (error) {
    if (current === generation) handleApiError(error, 'billing.manage.handover.failed')
  } finally {
    if (current === generation) busy.value = false
  }
}

watch(base, () => {
  generation++
  quote.value = null
  busy.value = false
  registering.value = false
  void load()
}, { flush: 'sync' })
onBeforeUnmount(() => { generation++ })
onMounted(load)

async function prepare() {
  const card = registeredCard.value
  if (!canApprove.value || (status.value?.paymentPhase === 'READY' && !card)
    || busy.value || quote.value || registering.value) return
  const current = generation
  busy.value = true
  try {
    const { data } = await run(() => approval.prepare<Quote>())
    if (current !== generation) return
    if (data.scopeKind !== props.scopeKind || data.scopeId !== props.scopeId || data.handoverRequestId !== props.requestId
      || !data.transactionId || !data.productName?.trim() || !data.paymentMethodRegistered
      || data.currency !== 'JPY' || !Number.isSafeInteger(data.amountNow) || data.amountNow <= 0
      || !Number.isSafeInteger(data.initialTaxAmount) || data.initialTaxAmount < 0 || data.initialTaxAmount > data.amountNow
      || !Number.isSafeInteger(data.monthlyAmount) || data.monthlyAmount <= 0
      || !Number.isFinite(Date.parse(data.firstChargeAt)) || !Number.isFinite(Date.parse(data.nextPeriodStart))
      || !data.cardBrand?.trim() || !/^\d{4}$/.test(data.cardLast4)
      || (card && (data.cardBrand !== card.brand || data.cardLast4 !== card.last4))) {
      throw new Error('billing_handover_approval_quote_mismatch')
    }
    quote.value = data
  } catch (error) {
    if (current === generation) handleApiError(error, 'billing.manage.handover.failed')
  } finally {
    if (current === generation) busy.value = false
  }
}

async function accept() {
  const selection = quote.value
  if (!selection || busy.value) return
  quote.value = null
  const current = generation
  busy.value = true
  try {
    const { data } = await run(() => api<{ data: PaymentStatus & { handoverRequestId: string, checkoutUrl?: string | null } }>(
      `${base.value}/acceptance`,
      { method: 'POST', headers: { 'X-Payment-Approval': selection.transactionId } },
    ))
    if (current !== generation) return
    if (data.handoverRequestId !== props.requestId || data.checkoutUrl || data.paymentPhase === 'READY'
      || !isPhase(data.paymentPhase)) throw new Error('billing_handover_payment_result_mismatch')
  } catch (error) {
    if (current === generation) handleApiError(error, 'billing.manage.handover.failed')
  } finally {
    if (current === generation) {
      busy.value = false
      await load()
    }
  }
}

function amount(value: number) {
  return new Intl.NumberFormat(locale.value, { style: 'currency', currency: 'JPY' }).format(value)
}
</script>

<template>
  <SectionCard :title="t('billing.manage.handover.title')">
    <p v-if="status && status.paymentPhase !== 'READY'" role="status">
      {{ t(`billing.manage.handover.phase.${status.paymentPhase}`) }}
    </p>
    <p v-if="status?.paymentPhase === 'REAPPROVAL_REQUIRED' && status.graceExpiresAt">
      {{ t('billing.manage.handover.retryBy', { date: formatDateTime(status.graceExpiresAt) }) }}
    </p>
    <template v-if="canApprove">
      <p v-if="registeredCard">{{ t('billing.manage.contractPaymentMethod.maskedCard', { brand: registeredCard.brand, last4: registeredCard.last4 }) }}</p>
      <p v-else-if="status?.paymentPhase === 'READY'">{{ t('billing.manage.handover.paymentMethodRequired') }}</p>
      <BillingHandoverCardRegistration
        v-if="status?.paymentPhase === 'READY'"
        :key="cardPath"
        v-model:active="registering"
        :path="cardPath"
        :disabled="busy || !!quote"
        @registered="load"
      />
      <Button
        :label="t(status?.paymentPhase === 'REAPPROVAL_REQUIRED' ? 'billing.manage.handover.retry' : 'billing.manage.handover.action')"
        :disabled="busy || registering || (status?.paymentPhase === 'READY' && !registeredCard)"
        data-testid="billing-handover-approve"
        @click="prepare"
      />
    </template>
    <Button
      :label="t('billing.manage.contractPaymentMethod.refresh')"
      :disabled="busy || registering || !!quote"
      text
      @click="load"
    />
    <PurchaseReauthDialog
      v-if="quote"
      :open="true"
      :item="quote.productName"
      :payment-method="t('billing.manage.contractPaymentMethod.maskedCard', { brand: quote.cardBrand, last4: quote.cardLast4 })"
      :passkey-available="approval.passkeyAvailable.value"
      :email-available="true"
      :authenticate-passkey="() => run(() => approval.passkey(quote!.transactionId))"
      :send-email-code="() => run(() => approval.sendEmail(quote!.transactionId))"
      :authenticate-email="code => run(() => approval.verifyEmail(quote!.transactionId, code))"
      stripe-notice
      @authenticated="accept"
      @cancel="quote = null"
    >
      <dl>
        <dt>{{ t('billing.manage.planChange.amountInclTax') }}</dt>
        <dd>{{ amount(quote.amountNow) }}</dd>
        <dt>{{ t('billing.manage.planChange.taxAmount') }}</dt>
        <dd>{{ amount(quote.initialTaxAmount) }}</dd>
        <dt>{{ t('billing.manage.handover.firstCharge') }}</dt>
        <dd>{{ formatDate(quote.firstChargeAt) }}</dd>
        <dt>{{ t('payment.membership.subscription.nextBilling') }}</dt>
        <dd>{{ formatDate(quote.nextPeriodStart) }} · {{ amount(quote.monthlyAmount) }}</dd>
      </dl>
    </PurchaseReauthDialog>
  </SectionCard>
</template>
