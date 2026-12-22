<script setup lang="ts">
import BillingContractCardRegistration from './BillingContractCardRegistration.vue'
import PurchaseReauthDialog from '~/components/payment/PurchaseReauthDialog.vue'
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'
import type { BillingScopeKind } from '~/composables/useBillingApi'
import type {
  BillingContractCard,
  BillingContractCardApproval,
  BillingContractPaymentMethod,
} from '~/composables/useBillingContractPaymentMethod'
import { parseApiError } from '~/utils/apiError'

const props = defineProps<{ contractId: string, scopeKind: BillingScopeKind, scopeId: number }>()
const { t } = useI18n()
const { handleApiError } = useErrorHandler()
const { run: runStripeOperation } = useStripeOperationNotice()

interface CardChange {
  approval: BillingContractCardApproval
  preview: BillingContractPaymentMethod
}

const preview = shallowRef<BillingContractPaymentMethod | null>(null)
const selectedCardId = ref('')
const prepared = shallowRef<CardChange | null>(null)
const authorized = shallowRef<CardChange | null>(null)
const busy = ref(false)
const registering = ref(false)
const changed = ref(false)
const errorKey = ref('')
let generation = 0

const api = useBillingContractPaymentMethod(() => props.contractId, () => prepared.value?.approval ?? null)
const cardSelectId = useId()
const selectedCard = computed(() => preview.value?.availableCards.find(card => card.id === selectedCardId.value))

function clear() {
  generation++
  preview.value = null
  selectedCardId.value = ''
  prepared.value = null
  authorized.value = null
  changed.value = false
  registering.value = false
  errorKey.value = ''
  busy.value = false
}

watch(() => [props.contractId, props.scopeKind, props.scopeId], clear, { flush: 'sync' })
onBeforeUnmount(clear)

function checkTarget(data: BillingContractPaymentMethod) {
  if (data.contractId !== props.contractId || data.scopeKind !== props.scopeKind || data.scopeId !== props.scopeId
    || !data.productName?.trim() || !Array.isArray(data.availableCards)) {
    throw new Error('billing_contract_payment_method_target_mismatch')
  }
}

function sameCard(expected: BillingContractCard | null, actual: BillingContractCard | null) {
  return expected != null && actual != null && expected.brand === actual.brand && expected.last4 === actual.last4
}

function cardLabel(card: BillingContractCard) {
  return t('billing.manage.contractPaymentMethod.maskedCard', { brand: card.brand, last4: card.last4 })
}

function showError(error: unknown) {
  const { status, code } = parseApiError(error)
  if (status === 403) {
    preview.value = null
    selectedCardId.value = ''
    errorKey.value = 'forbidden'
  } else if (status === 404 || status === 409 || code === 'PAYMENT_APPROVAL_001') {
    preview.value = null
    selectedCardId.value = ''
    errorKey.value = 'changed'
  } else {
    errorKey.value = 'failed'
    handleApiError(error, 'billing.manage.contractPaymentMethod', t('billing.manage.contractPaymentMethod.failed'))
  }
}

async function load() {
  if (busy.value || prepared.value || authorized.value || registering.value) return
  clear()
  const current = generation
  busy.value = true
  try {
    const { data } = await runStripeOperation(api.get)
    if (current !== generation) return
    checkTarget(data)
    preview.value = data
  } catch (error) {
    if (current === generation) showError(error)
  } finally {
    if (current === generation) busy.value = false
  }
}

async function prepare() {
  const card = selectedCard.value
  if (!card || busy.value || prepared.value || authorized.value || registering.value) return
  const current = generation
  busy.value = true
  errorKey.value = ''
  try {
    const { data } = await runStripeOperation(() => api.prepare(card.id))
    if (current !== generation) return
    checkTarget(data.preview)
    if (data.preview.status !== 'READY' || !data.transactionId || !data.approvalContext
      || !sameCard(card, data.preview.replacementCard)) {
      throw new Error('billing_contract_payment_method_selection_mismatch')
    }
    prepared.value = {
      approval: { cardId: card.id, transactionId: data.transactionId, approvalContext: data.approvalContext },
      preview: data.preview,
    }
  } catch (error) {
    if (current === generation) showError(error)
  } finally {
    if (current === generation) busy.value = false
  }
}

function cancelApproval() {
  prepared.value = null
}

async function apply(change: CardChange) {
  if (busy.value) return
  const current = generation
  busy.value = true
  errorKey.value = ''
  try {
    const { data } = await runStripeOperation(() => api.apply(change.approval))
    if (current !== generation) return
    checkTarget(data)
    if (data.status !== 'ALREADY_APPLIED' || !sameCard(change.preview.replacementCard, data.currentCard)) {
      throw new Error('billing_contract_payment_method_result_mismatch')
    }
    preview.value = data
    selectedCardId.value = ''
    authorized.value = null
    changed.value = true
  } catch (error) {
    if (current !== generation) return
    const { status, code } = parseApiError(error)
    // 通信断で結果が不明な場合は、承認済みの同じ操作を照会・再試行できる。
    if ((status != null && status < 500 && status !== 408 && status !== 429) || code === 'PAYMENT_APPROVAL_001') {
      authorized.value = null
    }
    showError(error)
  } finally {
    if (current === generation) busy.value = false
  }
}

function onAuthenticated() {
  const change = prepared.value
  if (!change) return
  prepared.value = null
  authorized.value = change
  return apply(change)
}

function passkey() {
  const change = prepared.value
  return change ? runStripeOperation(() => api.challenges.passkey(change.approval.transactionId)) : Promise.resolve(false)
}

async function sendEmail() {
  const change = prepared.value
  if (change) await runStripeOperation(() => api.challenges.sendEmail(change.approval.transactionId))
}

function verifyEmail(code: string) {
  const change = prepared.value
  return change ? runStripeOperation(() => api.challenges.verifyEmail(change.approval.transactionId, code)) : Promise.resolve(false)
}
</script>

<template>
  <div class="space-y-2 text-sm">
    <Button
      v-if="!preview"
      :label="t('billing.manage.contractPaymentMethod.open')"
      :loading="busy"
      severity="secondary"
      outlined
      size="small"
      data-testid="billing-contract-card-open"
      @click="load"
    />
    <template v-else>
      <p>{{ t('billing.manage.contractPaymentMethod.contract', { product: preview.productName, id: preview.contractId }) }}</p>
      <p v-if="preview.currentCard">
        {{ t('billing.manage.contractPaymentMethod.current', { card: cardLabel(preview.currentCard) }) }}
      </p>
      <p v-if="changed" role="status">{{ t('billing.manage.contractPaymentMethod.success') }}</p>
      <BillingContractCardRegistration
        v-if="preview.canRegisterCard"
        :key="contractId"
        v-model:active="registering"
        :contract-id="contractId"
        :disabled="busy || !!prepared || !!authorized"
        @registered="load"
      />
      <template v-if="authorized">
        <p>{{ t('billing.manage.contractPaymentMethod.pendingResult') }}</p>
        <Button
          :label="t('billing.manage.contractPaymentMethod.retry')"
          :loading="busy"
          data-testid="billing-contract-card-retry"
          @click="apply(authorized)"
        />
      </template>
      <form
        v-else-if="!registering && preview.status === 'READY' && preview.availableCards.length"
        class="flex flex-wrap items-end gap-2"
        @submit.prevent="prepare"
      >
        <label :for="cardSelectId" class="grid gap-1">
          {{ t('billing.manage.contractPaymentMethod.newCard') }}
          <select
            :id="cardSelectId"
            v-model="selectedCardId"
            :disabled="busy || !!prepared"
            class="min-h-11 rounded border border-surface-400 bg-surface-0 px-2 dark:bg-surface-900"
            data-testid="billing-contract-card-select"
          >
            <option value="">{{ t('billing.manage.contractPaymentMethod.selectCard') }}</option>
            <option v-for="card in preview.availableCards" :key="card.id" :value="card.id">{{ cardLabel(card) }}</option>
          </select>
        </label>
        <Button
          type="submit"
          :label="t('billing.manage.contractPaymentMethod.confirm')"
          :disabled="!selectedCard || !!prepared"
          :loading="busy"
          size="small"
          data-testid="billing-contract-card-prepare"
        />
      </form>
      <template v-else>
        <p v-if="preview.status === 'NO_SAVED_CARD'">{{ t('billing.manage.contractPaymentMethod.noCard') }}</p>
        <p v-if="preview.status === 'ALREADY_APPLIED' && !changed">{{ t('billing.manage.contractPaymentMethod.alreadyApplied') }}</p>
        <p v-if="preview.status === 'UNAVAILABLE'">{{ t('billing.manage.contractPaymentMethod.unavailable') }}</p>
      </template>
      <Button
        v-if="!authorized && !registering"
        :label="t('billing.manage.contractPaymentMethod.refresh')"
        :disabled="busy || !!prepared"
        severity="secondary"
        text
        size="small"
        data-testid="billing-contract-card-refresh"
        @click="load"
      />
    </template>
    <p v-if="errorKey" role="alert">{{ t(`billing.manage.contractPaymentMethod.${errorKey}`) }}</p>

    <PurchaseReauthDialog
      v-if="prepared && prepared.preview.replacementCard"
      :open="true"
      :item="t('billing.manage.contractPaymentMethod.contract', { product: prepared.preview.productName, id: prepared.preview.contractId })"
      :payment-method="cardLabel(prepared.preview.replacementCard)"
      :passkey-available="api.challenges.passkeyAvailable.value"
      :email-available="true"
      :authenticate-passkey="passkey"
      :send-email-code="sendEmail"
      :authenticate-email="verifyEmail"
      stripe-notice
      @cancel="cancelApproval"
      @authenticated="onAuthenticated"
    >
      <p>{{ t('billing.manage.contractPaymentMethod.confirmNote') }}</p>
    </PurchaseReauthDialog>
  </div>
</template>
