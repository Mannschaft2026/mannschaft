<script setup lang="ts">
import BillingCampaignAmountBreakdown from '~/components/billing/CampaignAmountBreakdown.vue'
import type { BillingScopeKind } from '~/composables/useBillingApi'
import type { CampaignQuote } from '~/composables/useCampaignPurchaseApi'
import { campaignPurchaseErrorKey, campaignPurchaseExpiry } from '~/utils/campaignPurchaseDisplay'
const props = defineProps<{ scopeKind: BillingScopeKind; scopeId: string | number; productKind: 'PLAN' | 'ADDON'; productKey: string }>()
const emit = defineEmits<{ busy: [value: boolean] }>()
const { t, locale } = useI18n()
const api = useCampaignPurchaseApi()
const team = useTeamStore()
const org = useOrganizationStore()
const auth = useAuthStore()
const code = ref('')
const quote = ref<CampaignQuote | null>(null)
const busy = ref(false)
const failureKey = ref<string | null>(null)
watch(busy, value => emit('busy', value))
let quoteKey = ''
let checkoutKey = ''
let generation = 0
const storageKey = computed(() => `campaign-quote:${auth.user?.id ?? 'unknown'}:${props.scopeKind}:${props.scopeId}:${props.productKind}:${props.productKey}`)
onMounted(() => {
  try {
    if (!auth.user?.id) return
    const saved = sessionStorage.getItem(storageKey.value)
    if (saved) {
      const state = JSON.parse(saved) as { quote: CampaignQuote; checkoutKey: string }
      if (Date.parse(state.quote.expiresAt) > Date.now() && state.quote.campaignDiscount?.initialRegularTotal && state.quote.campaignDiscount?.nextRegularTotal) { quote.value = state.quote; checkoutKey = state.checkoutKey }
      else sessionStorage.removeItem(storageKey.value)
    }
  } catch { sessionStorage.removeItem(storageKey.value) }
})
async function scopeNumericId(): Promise<number> {
  if (props.scopeKind === 'USER') return Number(auth.user?.id)
  if (typeof props.scopeId === 'number') return props.scopeId
  if (/^[1-9]\d*$/.test(props.scopeId)) return Number(props.scopeId)
  if (props.scopeKind === 'TEAM') {
    await team.fetchMyTeams()
    return Number(team.myTeams.find(x => x.slug === props.scopeId)?.id)
  }
  await org.fetchMyOrganizations()
  return Number(org.myOrganizations.find(x => x.slug === props.scopeId)?.id)
}
async function loadQuote() {
  if (busy.value || !code.value.trim()) return
  busy.value = true; failureKey.value = null; quote.value = null
  const current = generation
  try {
    const scopeId = await scopeNumericId()
    if (!Number.isSafeInteger(scopeId) || scopeId < 1) throw new Error('scope unavailable')
    quoteKey ||= crypto.randomUUID()
    const response = await api.quote({ scopeKind: props.scopeKind, scopeId, productKind: props.productKind, productKey: props.productKey, couponCode: code.value.trim() }, quoteKey)
    if (current !== generation) return
    if (!response.data.campaignDiscount?.initialRegularTotal || !response.data.campaignDiscount?.nextRegularTotal) throw new Error('discount not applied')
    quote.value = response.data; checkoutKey = crypto.randomUUID()
    sessionStorage.setItem(storageKey.value, JSON.stringify({ quote: quote.value, checkoutKey }))
  } catch (error) {
    if (current === generation) failureKey.value = campaignPurchaseErrorKey(error)
  }
  finally { busy.value = false }
}
function clearQuote() { generation++; sessionStorage.removeItem(storageKey.value); quote.value = null; quoteKey = ''; checkoutKey = ''; failureKey.value = null }
watch(() => [props.scopeKind, props.scopeId, props.productKind, props.productKey], clearQuote)
async function start() {
  if (busy.value || !quote.value) return
  busy.value = true; failureKey.value = null
  try {
    checkoutKey ||= crypto.randomUUID()
    const response = await api.checkout(quote.value.quoteId, checkoutKey)
    if (!response.data.campaignPurchaseId || !response.data.checkoutUrl) throw new Error('missing campaign operation')
    sessionStorage.removeItem(storageKey.value)
    window.location.assign(response.data.checkoutUrl)
  } catch (error) { failureKey.value = campaignPurchaseErrorKey(error) }
  finally { busy.value = false }
}
</script>
<template>
  <div class="space-y-2">
    <label>{{ t('campaignPurchase.code') }} <InputText v-model="code" :disabled="busy" @update:model-value="clearQuote" /></label>
    <Button :label="t('campaignPurchase.quote')" :disabled="busy || !code.trim()" @click="loadQuote" />
    <div v-if="failureKey" role="alert">{{ t(failureKey) }}</div>
    <div v-if="quote">
      <BillingCampaignAmountBreakdown v-if="quote.campaignDiscount?.initialRegularTotal && quote.campaignDiscount?.nextRegularTotal" :initial="quote.initialTotal" :next="quote.nextMonthlyTotal" :discount="quote.campaignDiscount" />
      <p>{{ t('campaignPurchase.expires') }}: {{ campaignPurchaseExpiry(quote.expiresAt, locale) }}</p>
      <Button :label="t('campaignPurchase.setup')" :disabled="busy" @click="start" />
    </div>
  </div>
</template>
