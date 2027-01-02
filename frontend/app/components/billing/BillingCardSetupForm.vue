<script setup lang="ts">
import type { Stripe, StripeCardElement } from '@stripe/stripe-js'
import StripeOperationNotice from '~/components/payment/StripeOperationNotice.vue'
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'

const props = defineProps<{ clientSecret: string }>()
const emit = defineEmits<{ confirmed: [] }>()
const { t } = useI18n()
const { getStripe } = useStripeSetup()
const { run } = useStripeOperationNotice()
const host = ref<HTMLElement | null>(null)
const ready = ref(false)
const busy = ref(false)
const failed = ref(false)
let stripe: Stripe | null = null
let card: StripeCardElement | null = null
let mounted = true

onMounted(async () => {
  try {
    stripe = await run(getStripe)
    if (!mounted || !host.value) return
    card = stripe.elements().create('card')
    card.on('ready', () => { ready.value = true })
    card.mount(host.value)
  } catch {
    if (mounted) failed.value = true
  }
})

onBeforeUnmount(() => {
  mounted = false
  card?.destroy()
})

async function confirmCard() {
  if (!stripe || !card || !ready.value || busy.value) return
  const instance = stripe
  const input = card
  const secret = props.clientSecret
  busy.value = true
  failed.value = false
  try {
    const result = await run(() => instance.confirmCardSetup(secret, { payment_method: { card: input } }))
    if (!mounted) return
    if (result.setupIntent?.status === 'succeeded') emit('confirmed')
    else failed.value = true
  } catch {
    if (mounted) failed.value = true
  } finally {
    if (mounted) busy.value = false
  }
}
</script>

<template>
  <form class="space-y-2" @submit.prevent="confirmCard">
    <div ref="host" class="rounded border border-surface-300 p-3" />
    <StripeOperationNotice phase="before" />
    <p v-if="failed" role="alert">{{ t('billing.manage.handover.registrationFailed') }}</p>
    <Button
      type="submit"
      :label="t('billing.manage.handover.saveCard')"
      :disabled="!ready"
      :loading="busy"
      data-testid="billing-card-setup-confirm"
    />
  </form>
</template>
