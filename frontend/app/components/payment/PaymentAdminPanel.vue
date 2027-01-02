<script setup lang="ts">
import { formatNumericLocalDate, spacedRangeSeparator } from '~/utils/localDate'
import type { PaymentItemResponse, MemberPaymentResponse, PaymentItemType, PaymentSummaryResponse, PaymentMethod } from '~/types/payment'
import type { MemberResponse } from '~/types/member'

const props = defineProps<{ scopeType: 'team' | 'organization'; scopeId: string }>()

const { t, locale } = useI18n()
const {
  getPaymentItems,
  getMemberPayments,
  sendReminder,
  getPaymentSummary,
  exportPayments,
  recordManualPayment,
  bulkRecordPayment,
  cancelPayment,
  getBeneficiarySetting,
  updateBeneficiarySetting,
} = usePaymentApi()
const { getMembers: getTeamMembers } = useTeamApi()
const { getMembers: getOrgMembers } = useOrganizationApi()
const { showSuccess, showError } = useNotification()

/** F08.9 P8: CSV ダウンロード中フラグ */
const csvDownloading = ref(false)

// === AC-S8: 受益者制限設定 ===
/** 受益者を会員のみに限定する設定値。onMounted で取得。 */
const beneficiaryMemberOnly = ref(false)
/** 受益者制限設定の更新中フラグ */
const beneficiarySettingUpdating = ref(false)

/**
 * 支払い種別バッジのスタイルクラスを返す。
 */
function getTypeClass(type: PaymentItemType): string {
  switch (type) {
    case 'ANNUAL_FEE': return 'bg-blue-100 text-blue-700'
    case 'MONTHLY_FEE': return 'bg-indigo-100 text-indigo-700'
    case 'ITEM': return 'bg-surface-100 text-surface-600'
    case 'DONATION': return 'bg-green-100 text-green-700'
    case 'TERM': return 'bg-orange-100 text-orange-700'
    default: return 'bg-surface-100 text-surface-500'
  }
}

/**
 * 支払い種別ラベルを i18n キーから取得する。
 */
function getTypeLabel(type: PaymentItemType): string {
  const keyMap: Record<PaymentItemType, string> = {
    ANNUAL_FEE: t('payment.term.typeLabel.ANNUAL_FEE'),
    MONTHLY_FEE: t('payment.term.typeLabel.MONTHLY_FEE'),
    ITEM: t('payment.term.typeLabel.ITEM'),
    DONATION: t('payment.term.typeLabel.DONATION'),
    TERM: t('payment.term.typeLabel.TERM'),
  }
  return keyMap[type] ?? type
}

const items = ref<PaymentItemResponse[]>([])
const selectedItem = ref<PaymentItemResponse | null>(null)
const payments = ref<MemberPaymentResponse[]>([])
const loading = ref(false)
/** F08.9 P8: サマリー（支払い項目ごとの PAID/UNPAID/EXPIRED 件数）。 */
const summary = ref<PaymentSummaryResponse | null>(null)
/** 集計（サマリー）取得に失敗したか。失敗を「集計ゼロ/未表示」と区別して表示する（課金・誤表示防止）。 */
const summaryError = ref(false)
/**
 * スコープメンバー一覧（team / organization 両スコープで取得する）。
 * 手動入金記録ダイアログのメンバー選択肢として使用する。
 * 既存の payments から生成すると新規 payment-item では空になるため、
 * スコープメンバー全員を別途取得する。
 */
const scopeMembers = ref<MemberResponse[]>([])

/** 選択中の支払い項目のサマリー行。 */
const selectedSummaryItem = computed(() =>
  summary.value?.items.find((s) => s.paymentItemId === selectedItem.value?.id) ?? null,
)

async function loadItems() {
  summaryError.value = false
  try {
    // 主データ（items）は失敗を外側 catch で showError する。集計（summary・課金）は補助だが、
    // 失敗を「集計ゼロ」に見せないため per-section のエラー状態を立て、ログでも表面化する。
    const [itemsRes, summaryRes] = await Promise.all([
      getPaymentItems(props.scopeType, props.scopeId),
      getPaymentSummary(props.scopeType, props.scopeId).catch((e) => {
        console.warn('[PaymentAdminPanel] 支払い集計の取得に失敗（集計を非表示にしエラー表示）', e)
        summaryError.value = true
        return null
      }),
    ])
    items.value = itemsRes.data
    summary.value = summaryRes?.data ?? null
  } catch { showError(t('payment.admin.loadItemsError')) }
}

/**
 * AC-S8: 受益者制限設定を取得してトグル初期値を反映する。
 * 失敗時はサイレント（false = 制限なし でフォールバック）。
 */
async function loadBeneficiarySetting() {
  try {
    const res = await getBeneficiarySetting(props.scopeType, props.scopeId)
    beneficiaryMemberOnly.value = res.data.beneficiaryMemberOnly
  } catch {
    // 取得失敗時は false（制限なし）でフォールバック
    beneficiaryMemberOnly.value = false
  }
}

/**
 * AC-S8: 受益者制限設定を切り替えて即時 PUT する。
 * 成功で成功トースト、失敗でエラートースト＋値を元に戻す。
 */
async function onBeneficiarySettingChange(value: boolean) {
  beneficiarySettingUpdating.value = true
  try {
    await updateBeneficiarySetting(props.scopeType, props.scopeId, value)
    showSuccess(t('payment.admin.beneficiarySetting.saveSuccess'))
  } catch {
    // 失敗時はトグルを元の値に戻す
    beneficiaryMemberOnly.value = !value
    showError(t('payment.admin.beneficiarySetting.saveError'))
  } finally {
    beneficiarySettingUpdating.value = false
  }
}

/**
 * スコープメンバー一覧を取得して scopeMembers を更新する。
 * team / organization どちらのスコープにも対応する。
 * 失敗時は scopeMembers を空のまま維持し、payment 一覧からのフォールバックに委ねる。
 */
async function loadScopeMembers() {
  try {
    if (props.scopeType === 'team') {
      const res = await getTeamMembers(props.scopeId, { size: 200 })
      scopeMembers.value = res.data
    } else if (props.scopeType === 'organization') {
      const res = await getOrgMembers(props.scopeId, { size: 200 })
      scopeMembers.value = res.data
    }
  } catch (e) {
    // メンバー取得失敗はサイレント（payment 一覧からフォールバックする）。
    // 開発時の問題検知のため、エラー内容はコンソールに残す。
    console.warn('[PaymentAdminPanel] loadScopeMembers failed:', e)
  }
}

async function loadPayments(item: PaymentItemResponse) {
  selectedItem.value = item
  loading.value = true
  try {
    const res = await getMemberPayments(props.scopeType, props.scopeId, item.id)
    payments.value = res.data
  } catch { showError(t('payment.admin.loadPaymentsError')) }
  finally { loading.value = false }
}

async function onRemind() {
  if (!selectedItem.value) return
  try {
    await sendReminder(props.scopeType, props.scopeId, selectedItem.value.id)
    showSuccess(t('payment.admin.remindSuccess'))
  } catch { showError(t('payment.admin.remindError')) }
}

/**
 * F08.9 P8: 支払い一覧を CSV としてダウンロードする。
 * BE: GET /api/v1/teams/{id}/payment-items/{itemId}/payments/export
 */
async function onExportCsv() {
  if (!selectedItem.value) return
  csvDownloading.value = true
  try {
    const blob = await exportPayments(props.scopeType, props.scopeId, selectedItem.value.id)
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = `payments_${selectedItem.value.id}.csv`
    link.click()
    URL.revokeObjectURL(url)
  } catch { showError(t('payment.admin.exportError')) }
  finally { csvDownloading.value = false }
}

/**
 * F08.9 P8: 支払い状態の PrimeVue Tag severity。
 * EXPIRED = 期限切れ（赤）, PAID = 支払い済み（緑）, UNPAID/PENDING = 未払い（橙）, その他（グレー）。
 */
function statusSeverity(status: string): 'success' | 'warn' | 'danger' | 'secondary' | 'info' {
  switch (status) {
    case 'PAID': return 'success'
    case 'UNPAID': case 'PENDING': return 'warn'
    case 'EXPIRED': return 'danger'
    default: return 'secondary'
  }
}

function statusLabel(status: string): string {
  const key = `payment.admin.status.${status}`
  return t(key, status)
}

/**
 * AC-18: 決済手段ラベルを i18n キー `payment.admin.method.<ENUM>` から取得する。
 * paymentMethod が null の行はラベルを表示しない（空文字を返す）。
 */
function methodLabel(method: PaymentMethod | null): string {
  if (!method) return ''
  return t(`payment.admin.method.${method}`, method)
}

// === AC-16/AC-17: 手動入金 記録ダイアログ ===
const recordDialogVisible = ref(false)

function openRecordDialog() {
  recordDialogVisible.value = true
}

/**
 * AC-17: 単一記録の実行。成功で一覧再取得＋成功トースト、失敗で error トースト。
 */
async function onRecordSubmit(body: Record<string, unknown>) {
  if (!selectedItem.value) return
  try {
    await recordManualPayment(props.scopeType, props.scopeId, selectedItem.value.id, body)
    recordDialogVisible.value = false
    await loadPayments(selectedItem.value)
    showSuccess(t('payment.admin.record.success'))
  } catch {
    showError(t('payment.admin.record.error'))
  }
}

// === AC-20: 一括記録ダイアログ ===
const bulkDialogVisible = ref(false)

function openBulkDialog() {
  bulkDialogVisible.value = true
}

/**
 * AC-20: 一括記録の実行。成功件数/スキップ件数のサマリーをトースト表示する。
 */
async function onBulkSubmit(bodies: Array<Record<string, unknown>>) {
  if (!selectedItem.value) return
  try {
    const res = await bulkRecordPayment(props.scopeType, props.scopeId, selectedItem.value.id, bodies)
    bulkDialogVisible.value = false
    await loadPayments(selectedItem.value)
    // BE が返す実数（createdCount / skippedCount）でサマリーを出す。
    // 件数を握りつぶさず、既払い・重複等でスキップされた件数も正直に表示する。
    showSuccess(
      t('payment.admin.bulk.resultSummary', {
        created: res.data.createdCount,
        skipped: res.data.skippedCount,
      }),
    )
  } catch {
    showError(t('payment.admin.bulk.error'))
  }
}

// === AC-19: 取消（PAID 行のみ操作可） ===
/** PAID 行のみ取消を許可する。 */
function canCancel(p: MemberPaymentResponse): boolean {
  return p.statusInfo.status === 'PAID'
}

async function onCancel(p: MemberPaymentResponse) {
  if (!selectedItem.value || !canCancel(p)) return
  try {
    await cancelPayment(props.scopeType, props.scopeId, selectedItem.value.id, p.id)
    await loadPayments(selectedItem.value)
    showSuccess(t('payment.admin.cancel.success'))
  } catch {
    showError(t('payment.admin.cancel.error'))
  }
}

const refundDialogVisible = ref(false)
const refundPaymentId = ref<number | null>(null)
const refundRecovery = ref(false)
function openRefund(payment: MemberPaymentResponse) {
  if (payment.paymentMethod !== 'STRIPE' || payment.statusInfo.status !== 'PAID') return
  refundPaymentId.value = payment.id
  refundRecovery.value = false
  refundDialogVisible.value = true
}
function openRefundRecovery(payment: MemberPaymentResponse) {
  if (payment.paymentMethod !== 'STRIPE' || !['PAID', 'REFUNDED'].includes(payment.statusInfo.status)) return
  refundPaymentId.value = payment.id
  refundRecovery.value = true
  refundDialogVisible.value = true
}
function onRefundSubmitted(status: 'SUBMITTED' | 'SUCCEEDED') {
  showSuccess(t(status === 'SUCCEEDED' ? 'payment.refundApproval.succeeded' : 'payment.refundApproval.pending'))
  if (selectedItem.value) void loadPayments(selectedItem.value)
}

onMounted(() => {
  loadItems()
  loadScopeMembers()
  loadBeneficiarySetting()
})
</script>

<template>
  <div class="flex flex-col gap-4">
    <ContentGateManager :scope-type="props.scopeType" :scope-id="props.scopeId" />
    <!-- AC-S8: 受益者制限設定トグル -->
    <div class="rounded-xl border border-surface-200 bg-surface-0 p-4">
      <div class="flex items-center justify-between gap-4">
        <div>
          <div class="text-sm font-semibold text-surface-700">{{ $t('payment.admin.beneficiarySetting.label') }}</div>
          <div class="mt-0.5 text-xs text-surface-400">{{ $t('payment.admin.beneficiarySetting.description') }}</div>
        </div>
        <ToggleSwitch
          v-model="beneficiaryMemberOnly"
          :disabled="beneficiarySettingUpdating"
          data-testid="beneficiary-member-only-toggle"
          @update:model-value="onBeneficiarySettingChange"
        />
      </div>
    </div>

    <div class="flex gap-4">
    <!-- 項目一覧 -->
    <div class="w-64 shrink-0 rounded-xl border border-surface-300 bg-surface-0 p-3">
      <h3 class="mb-3 text-sm font-semibold">{{ $t('payment.admin.itemsTitle') }}</h3>
      <button v-for="item in items" :key="item.id" class="mb-1 w-full rounded-lg px-3 py-2 text-left text-sm transition-colors hover:bg-surface-100" :class="selectedItem?.id === item.id ? 'bg-primary/10 text-primary' : ''" @click="loadPayments(item)">
        <div class="flex items-center gap-1.5">
          <span class="font-medium">{{ item.meta.name }}</span>
          <span :class="getTypeClass(item.meta.type)" class="rounded px-1.5 py-0.5 text-xs font-medium">
            {{ getTypeLabel(item.meta.type) }}
          </span>
        </div>
        <div class="text-xs text-surface-400">¥{{ item.money.amount.toLocaleString() }}</div>
        <!-- F08.9 P6: TERM 型の有効期間表示 -->
        <div v-if="item.meta.type === 'TERM' && item.term" class="mt-0.5 flex items-center gap-1 text-xs text-orange-600">
          <i class="pi pi-calendar" aria-hidden="true" />
          <span v-if="item.term.termStartsOn && item.term.termEndsOn">
            {{ formatNumericLocalDate(item.term.termStartsOn, locale) }}{{ spacedRangeSeparator(locale) }}{{ formatNumericLocalDate(item.term.termEndsOn, locale) }}
          </span>
          <span v-else-if="item.term.termStartsOn">{{ formatNumericLocalDate(item.term.termStartsOn, locale) }}{{ spacedRangeSeparator(locale) }}</span>
          <span v-else-if="item.term.termEndsOn">{{ spacedRangeSeparator(locale) }}{{ formatNumericLocalDate(item.term.termEndsOn, locale) }}</span>
        </div>
      </button>
    </div>

    <!-- 支払い状況 -->
    <div class="flex-1">
      <div v-if="selectedItem" class="mb-4 flex items-start justify-between gap-2">
        <div>
          <h3 class="text-lg font-semibold">{{ selectedItem.meta.name }}</h3>
          <!-- F08.9 P6: TERM 型の有効期間表示 -->
          <div v-if="selectedItem.meta.type === 'TERM' && selectedItem.term" class="mt-1 flex items-center gap-1 text-sm text-orange-600">
            <i class="pi pi-calendar" aria-hidden="true" />
            <span class="font-medium">{{ t('payment.term.periodLabel') }}:</span>
            <span v-if="selectedItem.term.termStartsOn && selectedItem.term.termEndsOn">
              {{ formatNumericLocalDate(selectedItem.term.termStartsOn, locale) }}{{ spacedRangeSeparator(locale) }}{{ formatNumericLocalDate(selectedItem.term.termEndsOn, locale) }}
            </span>
            <span v-else-if="selectedItem.term.termStartsOn">{{ formatNumericLocalDate(selectedItem.term.termStartsOn, locale) }}{{ spacedRangeSeparator(locale) }}</span>
            <span v-else-if="selectedItem.term.termEndsOn">{{ spacedRangeSeparator(locale) }}{{ formatNumericLocalDate(selectedItem.term.termEndsOn, locale) }}</span>
          </div>
          <!-- F08.9 P8: 支払い状態3区分サマリー -->
          <div v-if="selectedSummaryItem" class="mt-2 flex flex-wrap items-center gap-2">
            <Tag
              :value="`${t('payment.admin.status.PAID')} ${selectedSummaryItem.paidCount}`"
              severity="success"
              rounded
            />
            <Tag
              :value="`${t('payment.admin.status.UNPAID')} ${selectedSummaryItem.unpaidCount}`"
              severity="warn"
              rounded
            />
            <Tag
              :value="`${t('payment.admin.status.EXPIRED')} ${selectedSummaryItem.expiredCount}`"
              severity="danger"
              rounded
            />
          </div>
          <!-- 集計取得失敗（課金・🟡）: 「集計ゼロ」に見せず取得失敗として表示する -->
          <p v-else-if="summaryError && selectedItem" class="mt-2 text-xs text-red-600 dark:text-red-400" role="alert">
            {{ t('error.section_load_failed') }}
          </p>
        </div>
        <div class="flex items-center gap-2">
          <Button :label="t('payment.admin.record.recordButton')" icon="pi pi-plus" size="small" data-testid="payment-record-open" @click="openRecordDialog" />
          <Button :label="t('payment.admin.bulk.bulkButton')" icon="pi pi-users" outlined size="small" data-testid="payment-bulk-open" @click="openBulkDialog" />
          <Button :label="t('payment.exportCsv')" icon="pi pi-download" text size="small" :loading="csvDownloading" @click="onExportCsv" />
          <Button :label="t('payment.admin.remindUnpaid')" icon="pi pi-bell" text size="small" @click="onRemind" />
        </div>
      </div>
      <div v-if="loading" class="flex justify-center py-8"><LoadingBounce /></div>
      <div v-else-if="selectedItem" class="flex flex-col gap-1">
        <div v-for="p in payments" :key="p.id" class="flex items-center gap-3 rounded-lg border border-surface-100 px-4 py-2" :data-testid="`payment-row-${p.id}`">
          <Avatar :label="p.userName?.charAt(0)" shape="circle" size="small" />
          <span class="flex-1 text-sm">{{ p.userName }}</span>
          <!-- AC-18: 決済手段ラベル（paymentMethod が null の行は非表示） -->
          <span v-if="p.paymentMethod" class="rounded bg-surface-100 px-1.5 py-0.5 text-xs text-surface-600" :data-testid="`payment-method-${p.id}`">
            {{ methodLabel(p.paymentMethod) }}
          </span>
          <!-- F08.9 P8: PrimeVue Tag で状態を色分け表示（PAID=緑・UNPAID/PENDING=橙・EXPIRED=赤） -->
          <Tag
            :value="statusLabel(p.statusInfo.status)"
            :severity="statusSeverity(p.statusInfo.status)"
            rounded
          />
          <span v-if="p.statusInfo.paidAt" class="text-xs text-surface-400">{{ p.statusInfo.paidAt }}</span>
          <Button
            v-if="p.paymentMethod === 'STRIPE' && p.statusInfo.status === 'PAID'"
            :label="t('payment.refundApproval.button')"
            icon="pi pi-replay"
            text
            size="small"
            :data-testid="`payment-refund-${p.id}`"
            @click="openRefund(p)"
          />
          <Button
            v-if="p.paymentMethod === 'STRIPE' && ['PAID', 'REFUNDED'].includes(p.statusInfo.status)"
            :label="t('payment.refundApproval.recoveryButton')"
            icon="pi pi-search"
            text
            size="small"
            :data-testid="`payment-refund-recovery-${p.id}`"
            @click="openRefundRecovery(p)"
          />
          <!-- AC-19: 取消（PAID 行のみ操作可） -->
          <Button
            v-if="canCancel(p)"
            :label="t('payment.admin.cancel.button')"
            icon="pi pi-times"
            severity="danger"
            text
            size="small"
            :data-testid="`payment-cancel-${p.id}`"
            @click="onCancel(p)"
          />
        </div>
      </div>
      <div v-else class="py-12 text-center text-surface-400">{{ $t('payment.admin.selectItem') }}</div>
    </div>

    <MemberRefundDialog
      v-if="selectedItem && refundPaymentId != null"
      v-model:visible="refundDialogVisible"
      :scope-type="props.scopeType"
      :scope-id="props.scopeId"
      :item-id="selectedItem.id"
      :payment-id="refundPaymentId"
      :recovery="refundRecovery"
      @submitted="onRefundSubmitted"
    />
    <!-- AC-16/AC-17: 手動入金 記録ダイアログ -->
    <PaymentRecordDialog
      v-if="selectedItem"
      v-model:visible="recordDialogVisible"
      :default-amount="selectedItem.money.amount"
      :payments="payments"
      :scope-members="scopeMembers"
      @submit="onRecordSubmit"
    />
    <!-- AC-20: 一括記録ダイアログ -->
    <PaymentBulkRecordDialog
      v-if="selectedItem"
      v-model:visible="bulkDialogVisible"
      :default-amount="selectedItem.money.amount"
      :payments="payments"
      :scope-members="scopeMembers"
      @submit="onBulkSubmit"
    />
    </div>
  </div>
</template>
