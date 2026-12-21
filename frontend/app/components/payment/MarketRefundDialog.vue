<script setup lang="ts">
/**
 * F22.1 市の謝礼決済: エスクロー返金ダイアログ（受取側 ADMIN）。
 *
 * BE 配線（recon 済み・実在 EP）:
 *   - POST /api/v1/payment/escrow/{id}/refund
 *     body = { amount?, feeBearer?(PAYER|PAYEE), reason?, reasonDetail? }（RefundRequest.java）
 *
 * 機能:
 *   - feeBearer 選択（PAYER=支払者負担 / PAYEE=受取側負担）。各モードの説明 hint を表示。
 *   - 金額（全額 / 一部）。一部時のみ金額入力。
 *   - 理由（reason）・補足（reasonDetail）。
 *   - PAYEE モードは追加の確認ダイアログ（手数料が受取側負担になる旨）を挟む。
 *
 * i18n は既存 market.payment.refund.* を再利用する。
 */
import Dialog from 'primevue/dialog'
import Button from 'primevue/button'
import InputNumber from 'primevue/inputnumber'
import Textarea from 'primevue/textarea'
import RadioButton from 'primevue/radiobutton'
import type { FeeBearer, MarketRefundResponse } from '~/types/marketPayment'
import { parseApiError } from '~/utils/apiError'
import PurchaseReauthDialog from '~/components/payment/PurchaseReauthDialog.vue'
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'

interface Props {
  /** ダイアログ表示状態（v-model:visible）。 */
  visible: boolean
  /** 返金対象のエスクロー取引 ID。 */
  escrowId: string
  /** 返金可能な上限額（額面ベース・任意。指定時は一部金額の上限に使う）。 */
  maxAmount?: number | null
  /** 取引通貨。入力値はこの通貨の最小単位。 */
  currency: string
}

const props = defineProps<Props>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  refunded: [result: MarketRefundResponse]
}>()

const { t } = useI18n()
const approval = useEscrowRefundApproval()
const { run: runStripeOperation } = useStripeOperationNotice()
const recovery = computed(() => approval.prepared.value?.operation === 'REFUND_CONTINUE'
  || approval.prepared.value?.operation === 'REFUND_RECOVERY')
const writesToStripe = computed(() => approval.prepared.value?.operation === 'REFUND'
  || approval.prepared.value?.operation === 'CANCEL_AUTHORIZATION'
  || approval.prepared.value?.operation === 'REFUND_CONTINUE')
const reauthOpen = ref(false)
const approvalVerified = ref(false)
let generation = 0

const feeBearer = ref<FeeBearer>('PAYER')
/** 'full'=全額 / 'partial'=一部。 */
const amountMode = ref<'full' | 'partial'>('full')
const partialAmount = ref<number | null>(null)
const reason = ref<string>('')
const reasonDetail = ref<string>('')

const submitting = ref(false)
const errorMessage = ref<string | null>(null)
/** PAYEE モードの最終確認ダイアログ表示状態。 */
const showPayeeConfirm = ref(false)

/** 現在の feeBearer に対応する hint 文言。 */
const feeBearerHint = computed(() =>
  feeBearer.value === 'PAYER'
    ? t('market.payment.refund.feeBearerHint.PAYER')
    : t('market.payment.refund.feeBearerHint.PAYEE'),
)

function reset() {
  feeBearer.value = 'PAYER'
  amountMode.value = 'full'
  partialAmount.value = null
  reason.value = ''
  reasonDetail.value = ''
  errorMessage.value = null
  submitting.value = false
  showPayeeConfirm.value = false
  reauthOpen.value = false
  approvalVerified.value = false
  approval.clear()
  generation++
}

function close() {
  emit('update:visible', false)
}

/** 送信前バリデーション。一部金額モードでは正の金額が必須。 */
function validate(): boolean {
  errorMessage.value = null
  if (amountMode.value === 'partial') {
    if (!partialAmount.value || !Number.isSafeInteger(partialAmount.value) || partialAmount.value <= 0) {
      errorMessage.value = t('market.payment.refund.amountRequired')
      return false
    }
    if (props.maxAmount != null && partialAmount.value > props.maxAmount) {
      errorMessage.value = t('market.payment.refund.amountTooLarge')
      return false
    }
  }
  return true
}

function onSubmitClick() {
  if (submitting.value || !validate()) {
    return
  }
  // PAYEE は手数料が受取側負担になるため最終確認を挟む。
  if (feeBearer.value === 'PAYEE') {
    showPayeeConfirm.value = true
    return
  }
  if (approvalVerified.value && !recovery.value) void doRefund()
  else void prepareApproval()
}

async function prepareApproval() {
  if (submitting.value) return
  submitting.value = true
  errorMessage.value = null
  showPayeeConfirm.value = false
  approvalVerified.value = false
  approval.clear()
  const current = ++generation
  try {
    await approval.prepare(props.escrowId, {
      amount: amountMode.value === 'partial' ? partialAmount.value : null,
      feeBearer: feeBearer.value,
      reason: reason.value.trim() || null,
      reasonDetail: reasonDetail.value.trim() || null,
    })
    if (current !== generation || !props.visible) return
    const preparedCurrency = approval.prepared.value?.currency
    if (preparedCurrency && preparedCurrency.toUpperCase() !== props.currency.toUpperCase()) throw new Error('refund_currency_changed')
    reauthOpen.value = true
  } catch (e: unknown) {
    if (current === generation) errorMessage.value = e instanceof Error ? e.message : t('market.payment.refund.failed')
  } finally {
    if (current === generation) submitting.value = false
  }
}

async function prepareRecovery() {
  if (submitting.value || reauthOpen.value) return
  submitting.value = true
  approvalVerified.value = false
  errorMessage.value = null
  const current = ++generation
  try {
    await approval.prepareRecovery(props.escrowId)
    if (current !== generation || !props.visible) return
    const quote = approval.prepared.value
    if (!quote || quote.currency?.toUpperCase() !== props.currency.toUpperCase()) throw new Error('refund_currency_changed')
    reauthOpen.value = true
  } catch {
    if (current !== generation || !props.visible) return
    approval.clear()
    errorMessage.value = t('payment.escrowRefundRecovery.unavailable')
  } finally {
    if (current === generation) submitting.value = false
  }
}

async function approved() {
  if (!reauthOpen.value || !props.visible) return
  reauthOpen.value = false
  approvalVerified.value = true
  await doRefund()
}

async function doRefund() {
  if (submitting.value) {
    return
  }
  submitting.value = true
  errorMessage.value = null
  showPayeeConfirm.value = false
  const current = generation
  const recovering = recovery.value
  try {
    const res = await (writesToStripe.value ? runStripeOperation(approval.execute) : approval.execute())
    if (current !== generation || !props.visible) return
    emit('refunded', res.data)
    reset()
    close()
  } catch (e: unknown) {
    if (current !== generation || !props.visible) return
    if (recovering) {
      approvalVerified.value = false
      approval.clear()
      errorMessage.value = t('payment.escrowRefundRecovery.unavailable')
      return
    }
    if (parseApiError(e).code === 'PAYMENT_APPROVAL_001') approvalVerified.value = false
    errorMessage.value = e instanceof Error ? e.message : t('market.payment.refund.failed')
  } finally {
    if (current === generation) submitting.value = false
  }
}

// ダイアログを開くたびに初期化する。
watch(
  [() => props.visible, () => props.escrowId],
  ([v]) => {
    if (v) {
      reset()
    } else {
      generation++
      submitting.value = false
      reauthOpen.value = false
      approval.clear()
    }
  },
)
watch([feeBearer, amountMode, partialAmount, reason, reasonDetail], () => {
  generation++
  approvalVerified.value = false
  reauthOpen.value = false
  submitting.value = false
  approval.clear()
}, { flush: 'sync' })

function amountLabel(amount: number | null, currency: string | null): string {
  if (amount == null || !currency) return t('market.refundApproval.noAmount')
  return t('market.refundApproval.minorUnits', { amount: amount.toLocaleString(), currency })
}
const approvalSummary = computed(() => {
  const p = approval.prepared.value
  if (!p) return ''
  const summary = t('market.refundApproval.summary', {
    payer: p.payerName,
    source: `${p.sourceKind} #${p.sourceId}${p.sourceParticipantId == null ? '' : ` / #${p.sourceParticipantId}`}`,
    mode: t(`market.payment.refund.feeBearer.${p.feeBearer}`),
    settlement: p.operation === 'NO_OP' ? t('market.refundApproval.noOp') : amountLabel(p.settlementAmount, p.currency),
  })
  if (p.operation === 'REFUND_CONTINUE') return `${t('payment.escrowRefundRecovery.continue')} ${summary}`
  if (p.operation === 'REFUND_RECOVERY') return `${t('payment.escrowRefundRecovery.reconcile')} ${summary}`
  return summary
})
const approvalAmount = computed(() => {
  const p = approval.prepared.value
  if (!p) return ''
  if (p.operation === 'NO_OP') return t('market.refundApproval.noOp')
  return amountLabel(p.stripeRefundAmount, p.currency)
})
</script>

<template>
  <Dialog
    :visible="visible"
    modal
    :draggable="false"
    :header="t('market.payment.refund.title')"
    :closable="!submitting"
    :close-on-escape="!submitting"
    :style="{ width: '32rem' }"
    :breakpoints="{ '640px': '92vw' }"
    @update:visible="(v: boolean) => emit('update:visible', v)"
  >
    <div class="flex flex-col gap-4">
      <!-- feeBearer 選択 -->
      <div>
        <p class="block text-sm font-medium mb-2">
          {{ t('market.payment.refund.feeBearerLabel') }}
        </p>
        <div class="flex flex-col gap-2">
          <label class="flex items-center gap-2 cursor-pointer">
            <RadioButton v-model="feeBearer" input-id="feeBearer-payer" :disabled="submitting || reauthOpen" value="PAYER" />
            <span>{{ t('market.payment.refund.feeBearer.PAYER') }}</span>
          </label>
          <label class="flex items-center gap-2 cursor-pointer">
            <RadioButton v-model="feeBearer" input-id="feeBearer-payee" :disabled="submitting || reauthOpen" value="PAYEE" />
            <span>{{ t('market.payment.refund.feeBearer.PAYEE') }}</span>
          </label>
        </div>
        <p class="text-xs text-surface-500 mt-1">
          {{ feeBearerHint }}
        </p>
      </div>

      <!-- 金額: 全額 / 一部 -->
      <div>
        <p class="block text-sm font-medium mb-2">
          {{ t('market.payment.refund.amountLabel') }}
        </p>
        <div class="flex flex-col gap-2">
          <label class="flex items-center gap-2 cursor-pointer">
            <RadioButton v-model="amountMode" input-id="amount-full" :disabled="submitting || reauthOpen" value="full" />
            <span>{{ t('market.payment.refund.amountFull') }}</span>
          </label>
          <label class="flex items-center gap-2 cursor-pointer">
            <RadioButton v-model="amountMode" input-id="amount-partial" :disabled="submitting || reauthOpen" value="partial" />
            <span>{{ t('market.payment.refund.amountPartial') }}</span>
          </label>
        </div>
        <div v-if="amountMode === 'partial'" class="mt-2">
          <InputNumber
            v-model="partialAmount"
            :disabled="submitting || reauthOpen"
            class="w-full"
            mode="decimal"
            :max-fraction-digits="0"
            :min="1"
            :max="maxAmount ?? undefined"
          />
          <p class="text-xs text-surface-500">{{ t('market.refundApproval.unitHint', { currency }) }}</p>
        </div>
        <p class="text-xs text-surface-500 mt-1">
          {{ t('market.payment.breakdown.refundFeeConditionalNote') }}
        </p>
      </div>

      <!-- 理由 -->
      <div>
        <label class="block text-sm font-medium mb-1">
          {{ t('market.payment.refund.reasonLabel') }}
        </label>
        <Textarea v-model="reasonDetail" :disabled="submitting || reauthOpen" class="w-full" rows="2" :maxlength="500" />
      </div>

      <Button
        data-testid="escrow-refund-recovery"
        :label="t('payment.escrowRefundRecovery.check')"
        severity="secondary"
        outlined
        :disabled="submitting"
        @click="prepareRecovery"
      />

      <p v-if="errorMessage" class="text-red-600 text-sm" role="alert">
        {{ errorMessage }}
      </p>
    </div>

    <template #footer>
      <Button
        :label="t('common.cancel')"
        severity="secondary"
        text
        :disabled="submitting"
        @click="close"
      />
      <Button
        :label="t('market.payment.refund.submit')"
        :loading="submitting"
        @click="onSubmitClick"
      />
    </template>
  </Dialog>

  <!-- PAYEE モード最終確認 -->
  <Dialog
    :visible="showPayeeConfirm"
    modal
    :draggable="false"
    :header="t('market.payment.refund.confirmTitle')"
    :style="{ width: '28rem' }"
    :breakpoints="{ '640px': '92vw' }"
    @update:visible="(v: boolean) => (showPayeeConfirm = v)"
  >
    <p class="text-sm">
      {{ t('market.payment.refund.confirmPayee') }}
    </p>
    <template #footer>
      <Button
        :label="t('common.cancel')"
        severity="secondary"
        text
        :disabled="submitting"
        @click="showPayeeConfirm = false"
      />
      <Button
        :label="t('market.payment.refund.submit')"
        :loading="submitting"
        @click="approvalVerified && !recovery ? doRefund() : prepareApproval()"
      />
    </template>
  </Dialog>
  <PurchaseReauthDialog
    v-if="approval.prepared.value"
    :key="approval.prepared.value.transactionId"
    :open="reauthOpen"
    :stripe-notice="writesToStripe"
    :organization="approval.prepared.value.payeeName"
    :item="approvalSummary"
    :amount="approvalAmount"
    :passkey-available="approval.passkeyAvailable.value"
    :email-available="true"
    :authenticate-passkey="approval.authenticatePasskey"
    :send-email-code="approval.sendEmailCode"
    :authenticate-email="approval.authenticateEmail"
    @cancel="reauthOpen = false"
    @authenticated="approved"
  />
</template>
