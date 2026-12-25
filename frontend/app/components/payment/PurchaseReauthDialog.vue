<script setup lang="ts">
import StripeOperationNotice from './StripeOperationNotice.vue'
import { parseApiError } from '~/utils/apiError'
interface Props {
  open: boolean
  organization?: string
  item: string
  amount?: string
  paymentMethod?: string
  stripeNotice?: boolean
  passkeyAvailable: boolean
  emailAvailable: boolean
  authenticatePasskey: () => Promise<boolean>
  sendEmailCode: () => Promise<void>
  authenticateEmail: (code: string) => Promise<boolean>
}
const props = defineProps<Props>()
const emit = defineEmits<{ cancel: []; authenticated: [] }>()
const { t } = useI18n()
const busy = ref(false)
const emailSent = ref(false)
const emailUnavailable = ref(false)
const passkeyFailed = ref(false)
const code = ref('')
const error = ref(false)
const errorDetail = ref('')
const completed = ref(false)
let generation = 0
watch(() => [props.open, props.organization, props.item, props.amount, props.paymentMethod], () => {
  generation++
  emailSent.value = false
  emailUnavailable.value = false
  passkeyFailed.value = false
  code.value = ''
  error.value = false
  errorDetail.value = ''
  completed.value = false
}, { flush: 'sync' })
async function run(action: () => Promise<boolean>, success: () => void) {
  if (busy.value || completed.value || !props.open) return
  busy.value = true
  error.value = false
  errorDetail.value = ''
  const current = generation
  try {
    const ok = await action()
    if (current !== generation || !props.open) return
    if (ok) success()
    else error.value = true
  } catch (cause) {
    if (current === generation && props.open) {
      error.value = true
      const apiError = parseApiError(cause)
      if (apiError.code === 'PAYMENT_APPROVAL_001') errorDetail.value = apiError.message ?? ''
      if (apiError.code === 'AUTH_081') {
        emailUnavailable.value = true
        emailSent.value = false
        code.value = ''
        errorDetail.value = props.passkeyAvailable
          ? t('payment.purchaseReauth.verifiedEmailRequired')
          : t('payment.purchaseReauth.verifiedEmailOrPasskeyRequired')
      }
    }
  } finally {
    busy.value = false
  }
}
function authenticated() {
  completed.value = true
  code.value = ''
  emit('authenticated')
}
async function tryPasskey() {
  if (busy.value || completed.value || !props.open) return
  const current = generation
  await run(props.authenticatePasskey, authenticated)
  if (current === generation && props.open && !completed.value) passkeyFailed.value = true
}
function sendEmail() {
  return run(async () => { await props.sendEmailCode(); return true }, () => { emailSent.value = true })
}
function cancel() {
  if (completed.value) return
  generation++
  code.value = ''
  emit('cancel')
}
</script>

<template>
  <Dialog :visible="open" :header="t('payment.purchaseReauth.title')" modal  :closable="!completed" :close-on-escape="!completed" @update:visible="value => { if (!value) cancel() }">
    <dl>
      <template v-if="organization"><dt>{{ t('payment.purchaseReauth.organization') }}</dt><dd>{{ organization }}</dd></template>
      <dt>{{ t('payment.purchaseReauth.item') }}</dt><dd>{{ item }}</dd>
      <template v-if="amount"><dt>{{ t('payment.purchaseReauth.amount') }}</dt><dd>{{ amount }}</dd></template>
      <template v-if="paymentMethod">
        <dt>{{ t('payment.purchaseReauth.paymentMethod') }}</dt><dd>{{ paymentMethod }}</dd>
      </template>
    </dl>
    <slot />
    <StripeOperationNotice v-if="stripeNotice && !completed" phase="before" />
    <p v-if="error" role="alert">{{ errorDetail || t('payment.purchaseReauth.error') }}</p>
    <button v-if="passkeyAvailable" type="button" data-testid="passkey" :disabled="busy || completed" @click="tryPasskey">{{ t('payment.purchaseReauth.passkey') }}</button>
    <button v-if="emailAvailable && (!passkeyAvailable || passkeyFailed) && !emailUnavailable && !emailSent && !completed" type="button" data-testid="email" :disabled="busy" @click="sendEmail">{{ t('payment.purchaseReauth.email') }}</button>
    <form v-if="emailSent" @submit.prevent="run(() => authenticateEmail(code), authenticated)">
      <label for="purchase-reauth-code">{{ t('payment.purchaseReauth.code') }}</label>
      <input id="purchase-reauth-code" v-model="code" inputmode="numeric" autocomplete="one-time-code" :disabled="busy || completed">
      <button type="submit" :disabled="busy || completed || !code.trim()">{{ t('payment.purchaseReauth.verify') }}</button>
    </form>
    <p v-if="!passkeyAvailable && !emailAvailable">{{ t('payment.purchaseReauth.unavailable') }}</p>
    <button type="button" data-testid="cancel" :disabled="completed" @click="cancel">{{ t('payment.purchaseReauth.cancel') }}</button>
  </Dialog>
</template>
