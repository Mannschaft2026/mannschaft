<script setup lang="ts">
import BillingCardSetupForm from './BillingCardSetupForm.vue'
import PurchaseReauthDialog from '~/components/payment/PurchaseReauthDialog.vue'
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'

const props = defineProps<{ path: string, disabled: boolean }>()
const active = defineModel<boolean>('active', { required: true })
const emit = defineEmits<{ registered: [] }>()
const { t } = useI18n()
const { run } = useStripeOperationNotice()
const api = useApi()
const challenges = usePaymentApprovalChallenges(() => `${props.path}/approvals`, () => ({}))
const approvalId = ref('')
const setup = shallowRef<{ registrationId: string, clientSecret: string } | null>(null)
const pendingConfirmation = ref('')
const busy = ref(false)
const failed = ref(false)
let mounted = true

onBeforeUnmount(() => { mounted = false })

function cancel() {
  approvalId.value = ''
  setup.value = null
  pendingConfirmation.value = ''
  failed.value = false
  active.value = false
}

async function prepare() {
  if (busy.value || props.disabled) return
  active.value = true
  busy.value = true
  failed.value = false
  try {
    const { data } = await challenges.prepare<{ approvalId: string }>()
    if (!data.approvalId) throw new Error('billing_handover_registration_approval_missing')
    if (mounted) approvalId.value = data.approvalId
  } catch {
    if (mounted) failed.value = true
  } finally {
    if (mounted) busy.value = false
  }
}

async function createSetup() {
  const id = approvalId.value
  if (!id || busy.value) return
  busy.value = true
  approvalId.value = ''
  try {
    const { data } = await run(() => api<{ data: { registrationId: string, clientSecret: string, status: string } }>(`${props.path}/setup-intent`, {
      method: 'POST',
      headers: { 'Payment-Approval-Id': id },
    }))
    if (!mounted) return
    if (!data.registrationId || !data.clientSecret) throw new Error('billing_handover_registration_invalid')
    setup.value = data
    if (data.status === 'succeeded') {
      busy.value = false
      await confirm()
    }
  } catch {
    if (mounted) failed.value = true
  } finally {
    if (mounted) busy.value = false
  }
}

async function confirm() {
  const id = pendingConfirmation.value || setup.value?.registrationId
  if (!id || busy.value) return
  busy.value = true
  failed.value = false
  pendingConfirmation.value = id
  setup.value = null
  try {
    const { data } = await run(() => api<{ data: { registrationId: string, brand: string, last4: string } }>(`${props.path}/${encodeURIComponent(id)}/confirm`, { method: 'POST' }))
    if (!mounted) return
    if (data.registrationId !== id || !data.brand || !/^\d{4}$/.test(data.last4)) {
      throw new Error('billing_handover_registration_result_mismatch')
    }
    cancel()
    emit('registered')
  } catch {
    if (mounted) failed.value = true
  } finally {
    if (mounted) busy.value = false
  }
}
</script>

<template>
  <div class="space-y-2">
    <Button
      v-if="!active"
      type="button"
      :label="t('billing.manage.handover.registerCard')"
      :disabled="disabled"
      outlined
      data-testid="billing-handover-register-card"
      @click="prepare"
    />
    <p v-if="failed" role="alert">{{ t('billing.manage.handover.registrationFailed') }}</p>
    <BillingCardSetupForm v-if="setup" :client-secret="setup.clientSecret" @confirmed="confirm" />
    <Button v-if="pendingConfirmation && failed" :label="t('billing.manage.handover.finalizeCard')" @click="confirm" />
    <Button v-if="active && !approvalId && !busy" :label="t('payment.purchaseReauth.cancel')" text @click="cancel" />
    <PurchaseReauthDialog
      v-if="approvalId"
      :open="true"
      :item="t('billing.manage.handover.registerCard')"
      :passkey-available="challenges.passkeyAvailable.value"
      :email-available="true"
      :authenticate-passkey="() => challenges.passkey(approvalId)"
      :send-email-code="() => challenges.sendEmail(approvalId)"
      :authenticate-email="code => challenges.verifyEmail(approvalId, code)"
      stripe-notice
      @authenticated="createSetup"
      @cancel="cancel"
    />
  </div>
</template>
