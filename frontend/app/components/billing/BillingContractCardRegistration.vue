<script setup lang="ts">
import BillingCardSetupForm from './BillingCardSetupForm.vue'
import StripeOperationNotice from '~/components/payment/StripeOperationNotice.vue'
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'

const props = defineProps<{ contractId: string, disabled: boolean }>()
const active = defineModel<boolean>('active', { required: true })
const emit = defineEmits<{ registered: [] }>()
const { t } = useI18n()
const { run } = useStripeOperationNotice()
const api = useBillingContractPaymentMethod(() => props.contractId, () => null)
const setup = shallowRef<{ setupIntentId: string, clientSecret: string } | null>(null)
const pendingConfirmation = ref(false)
const busy = ref(false)
const failed = ref(false)
let registrationId = ''
let mounted = true

onBeforeUnmount(() => { mounted = false })

function close() {
  registrationId = ''
  setup.value = null
  pendingConfirmation.value = false
  failed.value = false
  active.value = false
}

async function create() {
  if (!active.value || busy.value) return
  if (!registrationId) registrationId = crypto.randomUUID()
  busy.value = true
  failed.value = false
  try {
    const { data } = await run(() => api.createSetup(registrationId))
    if (!mounted) return
    if (!data.setupIntentId || !data.clientSecret) throw new Error('billing_contract_card_setup_missing')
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
  const selection = setup.value
  if (!selection || busy.value) return
  busy.value = true
  failed.value = false
  pendingConfirmation.value = true
  try {
    const { data } = await run(() => api.confirmSetup(registrationId, selection.setupIntentId))
    if (!mounted) return
    if (!data.id || !data.brand || !/^\d{4}$/.test(data.last4)) throw new Error('billing_contract_card_registration_missing')
    close()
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
      :label="t('billing.manage.handover.registerCard')"
      :disabled="disabled"
      data-testid="billing-contract-register-card"
      outlined
      @click="active = true"
    />
    <template v-else>
      <p>{{ t('billing.manage.contractPaymentMethod.registerNote') }}</p>
      <p v-if="failed" role="alert">{{ t('billing.manage.handover.registrationFailed') }}</p>
      <template v-if="!setup">
        <StripeOperationNotice phase="before" />
        <Button :label="t('billing.manage.handover.registerCard')" :loading="busy" data-testid="billing-contract-register-start" @click="create" />
      </template>
      <BillingCardSetupForm v-else-if="!pendingConfirmation" :client-secret="setup.clientSecret" @confirmed="confirm" />
      <Button v-else-if="failed" :label="t('billing.manage.handover.finalizeCard')" @click="confirm" />
      <Button :label="t('payment.purchaseReauth.cancel')" :disabled="busy" text @click="close" />
    </template>
  </div>
</template>
