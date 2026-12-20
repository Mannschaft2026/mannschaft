<script setup lang="ts">
import { onBeforeUnmount, shallowRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import type { BillingContractChangeResponse } from '~/composables/useBillingApi'
import {
  type BillingPlanChangeApprovalQuote,
  matchesPlanChangeApproval,
  useBillingPlanChangeApproval,
} from '~/composables/useBillingPlanChangeApproval'
import PurchaseReauthDialog from '~/components/payment/PurchaseReauthDialog.vue'
import { parseApiError } from '~/utils/apiError'
import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'

const props = defineProps<{
  open: boolean
  quote: BillingPlanChangeApprovalQuote
  planLabel: string
  passkeyAvailable: boolean
  emailAvailable: boolean
}>()
const emit = defineEmits<{
  cancel: []
  refreshQuote: []
  accepted: [result: BillingContractChangeResponse]
  failed: [error: unknown]
}>()
const { t, locale } = useI18n()
const api = useBillingPlanChangeApproval()
type Prepared = Awaited<ReturnType<typeof api.prepare>>['data']
const prepared = shallowRef<Prepared | null>(null)
let generation = 0
let submitting = false
let passkeyRequest: AbortController | null = null

function invalidate() {
  generation++
  passkeyRequest?.abort()
  passkeyRequest = null
  prepared.value = null
}

function cancel() {
  invalidate()
  emit('cancel')
  emit('refreshQuote')
}

function changedTerms(error: unknown) {
  const { code } = parseApiError(error)
  return code === 'PAYMENT_APPROVAL_001' || code === 'ENTITLEMENT_020' || code === 'ENTITLEMENT_021'
}

function refreshQuote() {
  invalidate()
  emit('refreshQuote')
}

async function prepare() {
  const current = generation
  const quote = { ...props.quote }
  try {
    const { data } = await api.prepare(quote)
    if (current !== generation) return
    if (!data || !matchesPlanChangeApproval(quote, data)) {
      refreshQuote()
      return
    }
    prepared.value = data
  } catch (error) {
    if (current !== generation) return
    if (changedTerms(error)) refreshQuote()
    else emit('failed', error)
  }
}

watch(() => [props.open, props.quote.contractId, props.quote.previewId, props.quote.version,
  props.quote.fromPlan, props.quote.toPlan, props.quote.amount, props.quote.currency, props.quote.expiresAt], () => {
  invalidate()
  if (props.open) void prepare()
}, { immediate: true, flush: 'sync' })
onBeforeUnmount(invalidate)

function currentApproval() {
  const approval = prepared.value
  if (approval && props.open && matchesPlanChangeApproval(props.quote, approval)) return approval
  refreshQuote()
  return null
}

async function authenticate(action: (approval: Prepared, current: number) => Promise<boolean>) {
  const approval = currentApproval()
  if (!approval) return false
  const current = generation
  try {
    return await action(approval, current) && current === generation && currentApproval() !== null
  } catch (error) {
    if (current !== generation) return false
    if (changedTerms(error)) {
      refreshQuote()
      return false
    }
    throw error
  }
}

async function passkey() {
  return authenticate(async (approval, current) => {
    const { data } = await api.begin(approval)
    if (current !== generation || !currentApproval()) return false
    const request = new AbortController()
    passkeyRequest = request
    const credential = await navigator.credentials.get({
      signal: request.signal,
      publicKey: {
        challenge: b64urlToBuf(data.challenge),
        rpId: data.rpId,
        timeout: data.timeout,
        userVerification: 'required',
        allowCredentials: data.allowCredentials.map(id => ({ type: 'public-key', id: b64urlToBuf(id) })),
      },
    }).finally(() => {
      if (passkeyRequest === request) passkeyRequest = null
    }) as PublicKeyCredential | null
    if (!credential || current !== generation || !currentApproval()) return false
    const assertion = credential.response as AuthenticatorAssertionResponse
    await api.complete(approval, {
      credentialId: bufToB64url(credential.rawId),
      authenticatorData: bufToB64url(assertion.authenticatorData),
      clientDataJson: bufToB64url(assertion.clientDataJSON),
      signature: bufToB64url(assertion.signature),
      signCount: new DataView(assertion.authenticatorData).getUint32(33, false),
    })
    return true
  })
}

async function sendEmail() {
  await authenticate(async (approval) => {
    await api.send(approval)
    return true
  })
}

async function verifyEmail(code: string) {
  return authenticate(async (approval) => {
    await api.verify(approval, code)
    return true
  })
}

async function execute() {
  if (submitting) return
  const approval = currentApproval()
  if (!approval) return
  const quote = { ...props.quote }
  invalidate()
  const current = generation
  submitting = true
  try {
    const { data } = await api.execute(quote, approval)
    if (current === generation) emit('accepted', data)
  } catch (error) {
    if (current !== generation) return
    if (changedTerms(error)) refreshQuote()
    else emit('failed', error)
  } finally {
    submitting = false
  }
}

function money(amount: number, currency: string) {
  return new Intl.NumberFormat(locale.value, { style: 'currency', currency }).format(amount)
}
</script>

<template>
  <PurchaseReauthDialog
    v-if="open && prepared"
    :key="prepared.transactionId"
    :open="true"
    :item="planLabel"
    :amount="money(prepared.amount, prepared.currency)"
    :payment-method="`${prepared.paymentMethodBrand} •••• ${prepared.paymentMethodLast4}`"
    :passkey-available="passkeyAvailable"
    :email-available="emailAvailable"
    :authenticate-passkey="passkey"
    :send-email-code="sendEmail"
    :authenticate-email="verifyEmail"
    @cancel="cancel"
    @authenticated="execute"
  >
    <dl>
      <dt>{{ t('payment.membership.subscription.nextBilling') }}</dt>
      <dd>{{ new Date(prepared.nextAt).toLocaleDateString(locale) }} {{ money(prepared.nextAmount, prepared.currency) }}</dd>
    </dl>
  </PurchaseReauthDialog>
</template>
