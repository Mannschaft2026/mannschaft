<script setup lang="ts">
import BillingCampaignAmountBreakdown from '~/components/billing/CampaignAmountBreakdown.vue'
import PurchaseReauthDialog from '~/components/payment/PurchaseReauthDialog.vue'
import { campaignPurchasePath } from '~/composables/useCampaignPurchaseApi'
import type { CampaignPurchase } from '~/composables/useCampaignPurchaseApi'
import { usePaymentApprovalChallenges } from '~/composables/usePaymentApprovalChallenges'
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'
import { parseApiError } from '~/utils/apiError'
import { campaignPurchaseExpiry } from '~/utils/campaignPurchaseDisplay'

definePageMeta({ middleware: 'auth' })
const { t, locale } = useI18n()
const route = useRoute()
const api = useCampaignPurchaseApi()
const { run: runStripeOperation } = useStripeOperationNotice()
const purchase = ref<CampaignPurchase | null>(null)
const busy = ref(false)
const failed = ref(false)
const approvalId = ref<string | null>(null)
const pendingConfirmation = ref<PendingConfirmation | null>(null)
const id = computed(() => String(route.params.id))
const challenges = usePaymentApprovalChallenges(() => `${campaignPurchasePath(id.value)}/approvals`, () => ({}))
const canConfirm = computed(() => !!purchase.value?.campaignDiscount?.initialRegularTotal
  && !!purchase.value.campaignDiscount?.nextRegularTotal
  && (purchase.value.state === 'CONSENT_REQUIRED' || (purchase.value.state === 'PENDING' && !!pendingConfirmation.value)))
let generation = 0

interface PendingConfirmation {
  approvalId: string
  key: string
}

function storageKey(purchaseId: string) {
  return `campaign-confirmation:${purchaseId}`
}

function savedConfirmation(purchaseId: string): PendingConfirmation | null {
  const key = storageKey(purchaseId)
  const saved = sessionStorage.getItem(key)
  if (!saved) return null
  try {
    const stored = JSON.parse(saved) as Partial<PendingConfirmation> | null
    if (typeof stored?.approvalId !== 'string' || !stored.approvalId
      || typeof stored.key !== 'string' || !stored.key) return null
    return { approvalId: stored.approvalId, key: stored.key }
  } catch {
    // 壊れた保存データを使わず、確定前の取引では本人確認からやり直す。
    sessionStorage.removeItem(key)
    return null
  }
}

function reflectPurchase(data: CampaignPurchase) {
  purchase.value = data
  if (data.state === 'APPLIED' || data.state === 'REVIEW' || data.state === 'EXPIRED') {
    sessionStorage.removeItem(storageKey(data.id))
    pendingConfirmation.value = null
  } else {
    pendingConfirmation.value ??= savedConfirmation(data.id)
  }
}

async function load() {
  const current = generation
  busy.value = true
  failed.value = false
  try {
    const { data } = await api.getCampaignPurchase(id.value)
    if (generation !== current || data.id !== id.value) return
    reflectPurchase(data)
  } catch {
    if (generation === current) failed.value = true
  } finally {
    if (generation === current) busy.value = false
  }
}

async function startConfirmation() {
  if (busy.value || approvalId.value || !canConfirm.value) return
  if (pendingConfirmation.value) {
    await confirm(pendingConfirmation.value)
    return
  }
  const current = generation
  busy.value = true
  failed.value = false
  try {
    const { data } = await challenges.prepare<{ approvalId: string }>()
    if (generation !== current) return
    if (typeof data?.approvalId !== 'string' || !data.approvalId) throw new Error('campaign_approval_missing')
    approvalId.value = data.approvalId
  } catch {
    if (generation === current) failed.value = true
  } finally {
    if (generation === current) busy.value = false
  }
}

function cancelApproval() {
  approvalId.value = null
}

async function confirmApproved() {
  const approved = approvalId.value
  if (!approved || !canConfirm.value) return
  cancelApproval()
  await confirm({ approvalId: approved, key: crypto.randomUUID() })
}

async function confirm(attempt: PendingConfirmation) {
  if (busy.value) return
  const current = generation
  const purchaseId = id.value
  busy.value = true
  failed.value = false
  try {
    sessionStorage.setItem(storageKey(purchaseId), JSON.stringify(attempt))
    pendingConfirmation.value = attempt
    const { data } = await runStripeOperation(() => api.confirm(purchaseId, attempt.approvalId, attempt.key))
    if (generation !== current || data.id !== purchaseId) return
    reflectPurchase(data)
  } catch (error) {
    if (generation !== current) return
    if (parseApiError(error).code === 'PAYMENT_APPROVAL_001' && purchase.value?.state === 'CONSENT_REQUIRED') {
      sessionStorage.removeItem(storageKey(purchaseId))
      pendingConfirmation.value = null
    }
    failed.value = true
  } finally {
    if (generation === current) busy.value = false
  }
}

function refreshOnFocus() {
  if (!document.hidden && !busy.value && !approvalId.value) void load()
}

watch(id, () => {
  generation++
  purchase.value = null
  pendingConfirmation.value = null
  cancelApproval()
  void load()
})
onMounted(() => { void load(); document.addEventListener('visibilitychange', refreshOnFocus) })
onUnmounted(() => {
  generation++
  document.removeEventListener('visibilitychange', refreshOnFocus)
})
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
      <Button v-if="canConfirm" data-testid="campaign-purchase-confirm" :label="t('campaignPurchase.confirm')" :disabled="busy || !!approvalId" @click="startConfirmation" />
      <a v-if="purchase.state === 'SETUP_REQUIRED' && purchase.checkoutUrl" :href="purchase.checkoutUrl">{{ t('campaignPurchase.continue') }}</a>
      <a v-if="purchase.state === 'PAYMENT_REQUIRED' && purchase.checkoutUrl" :href="purchase.checkoutUrl" target="_blank" rel="noopener noreferrer">{{ t('campaignPurchase.continue') }}</a>
    </template>
    <Button :label="t('campaignPurchase.refresh')" :disabled="busy || !!approvalId" @click="load" />
    <PurchaseReauthDialog
      v-if="approvalId && purchase?.campaignDiscount"
      stripe-notice
      :open="true"
      :item="t('campaignPurchase.title')"
      :passkey-available="challenges.passkeyAvailable.value"
      :email-available="true"
      :authenticate-passkey="() => challenges.passkey(approvalId!)"
      :send-email-code="() => challenges.sendEmail(approvalId!)"
      :authenticate-email="(code) => challenges.verifyEmail(approvalId!, code)"
      @cancel="cancelApproval"
      @authenticated="confirmApproved"
    >
      <BillingCampaignAmountBreakdown :initial="purchase.initialTotal" :next="purchase.nextMonthlyTotal" :discount="purchase.campaignDiscount" />
    </PurchaseReauthDialog>
  </div>
</template>
