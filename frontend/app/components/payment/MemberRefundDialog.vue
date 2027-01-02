<script setup lang="ts">
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'
import Dialog from 'primevue/dialog'
import Button from 'primevue/button'
import { parseApiError } from '~/utils/apiError'

const props = defineProps<{ visible: boolean, scopeType: 'team' | 'organization', scopeId: string, itemId: number, paymentId: number, recovery?: boolean }>()
const emit = defineEmits<{ 'update:visible': [value: boolean]; submitted: [status: 'SUBMITTED' | 'SUCCEEDED'] }>()
const { t } = useI18n()
const { run: runStripeOperation } = useStripeOperationNotice()
const approval = useMemberRefundApproval()
const loading = ref(false)
const reauthOpen = ref(false)
const verified = ref(false)
const error = ref('')
let generation = 0

async function prepare() {
  if (loading.value) return
  const current = ++generation
  loading.value = true
  verified.value = false
  error.value = ''
  approval.clear()
  try {
    await approval.prepare(props.scopeType, props.scopeId, props.itemId, props.paymentId, props.recovery)
    if (current === generation && props.visible) reauthOpen.value = true
  } catch (e: unknown) {
    if (current === generation) error.value = parseApiError(e).message || t('payment.refundApproval.error')
  } finally {
    if (current === generation) loading.value = false
  }
}
async function execute() {
  if (loading.value) return
  const current = generation
  loading.value = true
  error.value = ''
  try {
    const response = await (props.recovery ? approval.execute() : runStripeOperation(approval.execute))
    if (current !== generation || !props.visible) return
    if (!['SUBMITTED', 'SUCCEEDED'].includes(response.data.status)) throw new Error('refund_not_submitted')
    emit('submitted', response.data.status as 'SUBMITTED' | 'SUCCEEDED')
    emit('update:visible', false)
  } catch (e: unknown) {
    if (current !== generation || !props.visible) return
    if (parseApiError(e).code === 'PAYMENT_APPROVAL_001') verified.value = false
    error.value = parseApiError(e).message || t('payment.refundApproval.error')
  } finally {
    if (current === generation) loading.value = false
  }
}
async function authenticated() { reauthOpen.value = false; verified.value = true; await execute() }
function close() { emit('update:visible', false) }
watch(() => [props.visible, props.scopeType, props.scopeId, props.itemId, props.paymentId, props.recovery], () => {
  generation++
  approval.clear()
  reauthOpen.value = false
  verified.value = false
  loading.value = false
  error.value = ''
  if (props.visible) void prepare()
}, { immediate: true })
</script>

<template>
  <Dialog :visible="visible && !reauthOpen" modal :header="t(props.recovery ? 'payment.refundApproval.recoveryTitle' : 'payment.refundApproval.title')" @update:visible="v => { if (!v) close() }">
    <LoadingBounce v-if="loading" />
    <template v-else>
      <p>{{ t('payment.refundApproval.fee') }}</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <Button v-if="error" :label="t('payment.refundApproval.retry')" @click="verified ? execute() : prepare()" />
      <Button :label="t('common.cancel')" text @click="close" />
    </template>
  </Dialog>
  <PurchaseReauthDialog
    :stripe-notice="!recovery"    v-if="approval.prepared.value"
    :key="approval.prepared.value.transactionId"
    :open="reauthOpen"
    :organization="approval.prepared.value.scopeName"
    :item="`${t(props.recovery ? 'payment.refundApproval.recoveryRecipient' : 'payment.refundApproval.recipient', { item: approval.prepared.value.itemName, recipient: approval.prepared.value.recipientName })} — ${t('payment.refundApproval.fee')}`"
    :amount="t('payment.refundApproval.amount', { amount: approval.prepared.value.amountMinor.toLocaleString(), currency: approval.prepared.value.currency })"
    :passkey-available="approval.passkeyAvailable.value"
    :email-available="true"
    :authenticate-passkey="approval.authenticatePasskey"
    :send-email-code="approval.sendEmailCode"
    :authenticate-email="approval.authenticateEmail"
    @cancel="close"
    @authenticated="authenticated"
  />
</template>
