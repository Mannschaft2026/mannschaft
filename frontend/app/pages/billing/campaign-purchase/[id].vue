<script setup lang="ts">
import BillingCampaignAmountBreakdown from '~/components/billing/CampaignAmountBreakdown.vue'
import type { CampaignPurchase } from '~/composables/useCampaignPurchaseApi'
import { campaignPurchaseExpiry } from '~/utils/campaignPurchaseDisplay'
definePageMeta({ middleware: 'auth' })
const { t, locale } = useI18n()
const route = useRoute()
const api = useCampaignPurchaseApi()
const purchase = ref<CampaignPurchase | null>(null)
const busy = ref(false)
const failed = ref(false)
let confirmKey = ''
const id = computed(() => String(route.params.id))
async function load() {
  busy.value = true; failed.value = false
  try { purchase.value = (await api.getCampaignPurchase(id.value)).data }
  catch { failed.value = true }
  finally { busy.value = false }
}
async function confirm() {
  if (busy.value || purchase.value?.state !== 'CONSENT_REQUIRED') return
  busy.value = true; failed.value = false
  try {
    const storageKey = `campaign-confirm:${id.value}`
    confirmKey ||= sessionStorage.getItem(storageKey) || crypto.randomUUID()
    sessionStorage.setItem(storageKey, confirmKey)
    purchase.value = (await api.confirm(id.value, confirmKey)).data
  } catch { failed.value = true }
  finally { busy.value = false }
}
function refreshOnFocus() { if (!document.hidden && !busy.value) void load() }
onMounted(() => { void load(); document.addEventListener('visibilitychange', refreshOnFocus) })
onUnmounted(() => document.removeEventListener('visibilitychange', refreshOnFocus))
</script>
<template>
  <div class="mx-auto max-w-xl space-y-4">
    <PageHeader :title="t('campaignPurchase.title')" />
    <div v-if="failed" role="alert">{{ t('campaignPurchase.failed') }}</div>
    <template v-if="purchase">
      <p>{{ t('campaignPurchase.state') }}: {{ t(`campaignPurchase.states.${purchase.state}`) }}</p>
      <BillingCampaignAmountBreakdown v-if="purchase.campaignDiscount?.initialRegularTotal && purchase.campaignDiscount?.nextRegularTotal" :initial="purchase.initialTotal" :next="purchase.nextMonthlyTotal" :discount="purchase.campaignDiscount" />
      <p v-else role="alert">{{ t('campaignPurchase.failed') }}</p>
      <p>{{ t('campaignPurchase.expires') }}: {{ campaignPurchaseExpiry(purchase.expiresAt, locale) }}</p>
      <p v-if="purchase.state === 'APPLIED'" role="status">{{ t('campaignPurchase.applied') }}</p>
      <Button v-if="purchase.state === 'CONSENT_REQUIRED' && purchase.campaignDiscount?.initialRegularTotal && purchase.campaignDiscount?.nextRegularTotal" :label="t('campaignPurchase.confirm')" :disabled="busy" @click="confirm" />
      <a v-if="purchase.state === 'SETUP_REQUIRED' && purchase.checkoutUrl" :href="purchase.checkoutUrl">{{ t('campaignPurchase.continue') }}</a>
      <a v-if="purchase.state === 'PAYMENT_REQUIRED' && purchase.checkoutUrl" :href="purchase.checkoutUrl" target="_blank" rel="noopener noreferrer">{{ t('campaignPurchase.continue') }}</a>
    </template>
    <Button :label="t('campaignPurchase.refresh')" :disabled="busy" @click="load" />
  </div>
</template>
