<script setup lang="ts">
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'
import PurchaseReauthDialog from '~/components/payment/PurchaseReauthDialog.vue'

interface Quote {
  transactionId: string
  scopeKind: 'TEAM' | 'ORG'
  scopeId: number
  handoverRequestId: string
  productName: string
  amountNow: number
  monthlyAmount: number
  currency: string
  firstChargeAt: string
  paymentMethodRegistered: boolean
}

const { run: runStripeOperation } = useStripeOperationNotice()
const props = defineProps<{ scopeKind: 'TEAM' | 'ORG', scopeId: number, requestId: string }>()
const { t, locale } = useI18n()
const { formatDate } = useDatetime()
const { handleApiError } = useErrorHandler()
const api = useApi()
const path = computed(() => `/api/v1/${props.scopeKind === 'TEAM' ? 'teams' : 'organizations'}/${props.scopeId}/billing/payer-handover-requests/${props.requestId}/acceptance`)
const approval = usePaymentApprovalChallenges(() => `${path.value}/approvals`, () => ({}), 'transactionId')
const quote = ref<Quote | null>(null)
const busy = ref(false)
const registeredMethodNeeded = ref(false)
const accepted = ref(false)
let generation = 0

watch(path, () => {
  generation++
  quote.value = null
  busy.value = false
  registeredMethodNeeded.value = false
  accepted.value = false
})
onBeforeUnmount(() => { generation++ })

async function prepare() {
  if (busy.value || quote.value) return
  const current = generation
  busy.value = true
  registeredMethodNeeded.value = false
  try {
    const { data } = await approval.prepare<Quote>()
    if (current !== generation) return
    if (data.scopeKind !== props.scopeKind || data.scopeId !== props.scopeId || data.handoverRequestId !== props.requestId
      || data.amountNow !== 0 || data.currency !== 'JPY' || !Number.isSafeInteger(data.monthlyAmount)
      || data.monthlyAmount <= 0 || !data.transactionId || !data.firstChargeAt) {
      throw new Error('billing handover approval quote did not match')
    }
    if (data.paymentMethodRegistered) quote.value = data
    else registeredMethodNeeded.value = true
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
    const { data } = await runStripeOperation(() => api<{ data: { status: string, checkoutUrl?: string | null } }>(path.value, {
      method: 'POST', headers: { 'X-Payment-Approval': selection.transactionId },
    }))
    if (current !== generation) return
    if (data.status === 'REQUIRES_PAYMENT_METHOD') {
      registeredMethodNeeded.value = true
    } else if (data.status === 'ACCEPTED') {
      if (!data.checkoutUrl) {
        accepted.value = true
        return
      }
      const checkout = new URL(data.checkoutUrl)
      if (checkout.protocol !== 'https:' || checkout.hostname !== 'checkout.stripe.com') {
        throw new Error('billing handover checkout URL is invalid')
      }
      window.location.assign(checkout.href)
    } else {
      throw new Error('billing handover was not accepted')
    }
  } catch (error) {
    if (current === generation) handleApiError(error, 'billing.manage.handover.failed')
  } finally {
    if (current === generation) busy.value = false
  }
}

function amount(value: number) {
  return new Intl.NumberFormat(locale.value, { style: 'currency', currency: 'JPY' }).format(value)
}
</script>

<template>
  <SectionCard :title="t('billing.manage.handover.title')">
    <p v-if="accepted" role="status">{{ t('billing.manage.handover.accepted') }}</p>
    <template v-else>
      <p v-if="registeredMethodNeeded" role="status">{{ t('billing.manage.handover.paymentMethodRequired') }}</p>
      <Button :label="t('billing.manage.handover.action')" :disabled="busy" @click="prepare" />
    </template>
    <PurchaseReauthDialog
      stripe-notice
      v-if="quote"
      :open="true"
      :item="quote.productName"
      :amount="amount(quote.amountNow)"
      :passkey-available="approval.passkeyAvailable.value"
      :email-available="true"
      :authenticate-passkey="() => approval.passkey(quote!.transactionId)"
      :send-email-code="() => approval.sendEmail(quote!.transactionId)"
      :authenticate-email="(code) => approval.verifyEmail(quote!.transactionId, code)"
      @authenticated="accept"
      @cancel="quote = null"
    >
      <dl>
        <dt>{{ t('payment.membership.subscription.nextBilling') }}</dt>
        <dd>{{ formatDate(quote.firstChargeAt) }} · {{ amount(quote.monthlyAmount) }}</dd>
      </dl>
    </PurchaseReauthDialog>
  </SectionCard>
</template>
