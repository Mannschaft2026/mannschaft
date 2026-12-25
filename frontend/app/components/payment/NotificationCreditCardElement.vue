<script setup lang="ts">
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'
import type { Stripe, StripeElements, StripePaymentElement } from '@stripe/stripe-js'

const props = defineProps<{ amount: number }>()
const emit = defineEmits<{ ready: [boolean] }>()
const { t } = useI18n()
const { getStripe } = useStripeSetup()
const container = ref<HTMLElement | null>(null)
const message = ref('')
const { run: runStripeOperation } = useStripeOperationNotice()

let stripe: Stripe | null = null
let elements: StripeElements | null = null
let paymentElement: StripePaymentElement | null = null
let mounted = true

onMounted(async () => {
  try {
    stripe = await getStripe()
    if (!mounted || !container.value) return
    elements = stripe.elements({
      mode: 'payment',
      amount: props.amount,
      currency: 'jpy',
      paymentMethodCreation: 'manual',
      paymentMethodTypes: ['card'],
    })
    paymentElement = elements.create('payment', {
      wallets: { applePay: 'never', googlePay: 'never', link: 'never' },
    })
    paymentElement.on('ready', () => emit('ready', true))
    paymentElement.on('loaderror', () => { message.value = t('notificationCredit.cardFormFailed') })
    paymentElement.mount(container.value)
  } catch {
    if (mounted) message.value = t('notificationCredit.cardFormFailed')
  }
})

onBeforeUnmount(() => {
  mounted = false
  paymentElement?.destroy()
})

async function validate(): Promise<boolean> {
  if (!elements) return false
  const { error } = await elements.submit()
  message.value = error ? (error.message ?? t('notificationCredit.cardFormFailed')) : ''
  return !error
}

async function createPaymentMethod(): Promise<string | undefined> {
  if (!stripe || !elements || !await validate()) return
  const stripeClient = stripe
  const cardElements = elements
  const result = await runStripeOperation(() => stripeClient.createPaymentMethod({ elements: cardElements }))
  if (!result.paymentMethod || result.paymentMethod.type !== 'card') {
    message.value = result.error?.message ?? t('notificationCredit.cardFormFailed')
    return
  }
  return result.paymentMethod.id
}

defineExpose({ validate, createPaymentMethod })
</script>

<template>
  <div>
    <div ref="container" />
    <p v-if="message" role="alert" class="mt-2 text-sm text-red-600">{{ message }}</p>
  </div>
</template>
