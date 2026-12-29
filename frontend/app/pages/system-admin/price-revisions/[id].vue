<script setup lang="ts">
/**
 * 価格改定（price-revisions）詳細画面 — band別の成否・provision/retry/reconcile/activate 導線。
 *
 * 正本: `.claude/campaigns/price-rev-plan-v3.md` K群 AC-148/151/152/158/159/161/162/163。
 * `pages/system-admin/price-revisions/index.vue` を金型に踏襲する。
 *
 * AC-158: 業務再試行ボタン（onRetryProvisionClick 等）は押下ごとに新しい Idempotency-Key を
 * 発行する。一方、通信結果不明（ネットワーク断・タイムアウト等でレスポンスが受け取れない）の
 * 自動再送（autoResendOnNetworkError）は、同一操作の識別を壊さないよう同じ key を使い回す。
 *
 * AC-159: Stripe の生応答や決済用の一時シークレット等の秘密は画面・DOM・browser storage のどこにも
 * 保持・表示しない。band の表示に使うのは BE が返す安全なフィールド（status/errorCode/attempts/
 * stripePriceRef 等）のみで、Stripe レスポンスをそのまま持ち回らない。Price ID（`price_...`）は秘密ではなく、
 * 運用者が Stripe ダッシュボードと突き合わせるための識別子なので band ごとに表示する
 * （Product ID は API 応答 `PriceBandVersionResponse` に含まれない設計＝02_api_design.md のため表示しない）。
 */
import Button from 'primevue/button'
import Column from 'primevue/column'
import DataTable from 'primevue/datatable'
import Tag from 'primevue/tag'

import type {
  PriceRevisionBandResponse,
  PriceRevisionProductKind,
  PriceRevisionResponse,
} from '~/composables/useBillingApi'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t, te } = useI18n()
const authStore = useAuthStore()
const billingApi = useBillingApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { formatDateTime } = useDatetime()
const { confirmAction } = useConfirmDialog()
const route = useRoute()

const isAllowed = computed(() => authStore.isSystemAdmin)
const revisionId = computed(() => String(route.params.id))

const statusLabel = (value: string) => t(`billing.priceRevisions.labels.status.${value}`)
const scopeKindLabel = (value: string) => t(`billing.priceRevisions.labels.scopeKind.${value}`)
const taxBehaviorLabel = (value: string) => t(`billing.priceRevisions.labels.taxBehavior.${value}`)

function productKeyLabel(kind: PriceRevisionProductKind, key: string): string {
  if (kind === 'PLAN' && ['FREE', 'BASIC', 'FULL'].includes(key)) {
    return t(`billing.priceRevisions.labels.productKey.${key}`)
  }
  const dictionaryKey = `billing.features.${key.replaceAll('.', '_')}.name`
  if (kind === 'ADDON' && te?.(dictionaryKey)) return t(dictionaryKey)
  return t('billing.priceRevisions.productKeyFallback', { key })
}

// ============================================================
// 取得
// ============================================================

const loading = ref(false)
const revision = ref<PriceRevisionResponse | null>(null)

async function load() {
  loading.value = true
  try {
    const result = await billingApi.getPriceRevision(revisionId.value)
    revision.value = result.data
  } catch (err) {
    console.error('price-revisions/[id].vue: load failed', err)
    notification.error(t('billing.priceRevisions.loadFailed'))
    revision.value = null
  } finally {
    loading.value = false
  }
}

// 権限が無ければ詳細 API を呼ばない（呼ぶと 403 を受けて「読み込みに失敗しました」のトーストまで出てしまい、
// 権限なし表示と二重に知らせることになる）。
onMounted(() => {
  if (isAllowed.value) void load()
})

function backToList() {
  navigateTo('/system-admin/price-revisions')
}

// ============================================================
// band 一覧・活性判定
// ============================================================

const bands = computed<PriceRevisionBandResponse[]>(() => revision.value?.bands ?? [])

// 回収後に対応が必要な band だけを運営の確認事項として示す。
function provisionTodo(band: PriceRevisionBandResponse): string {
  if (band.status === 'READY') return ''
  if (band.provisionErrorCode === 'RECONCILE_PRICE_NOT_FOUND') return t('billing.priceRevisions.todoPriceNotFound')
  if (band.provisionErrorCode === 'RECONCILE_ATTRIBUTE_MISMATCH') return t('billing.priceRevisions.todoAttributeMismatch')
  return ''
}

/** AC-152: 全 band が READY のときだけ Activate が押せる。 */
const allBandsReady = computed(() =>
  bands.value.length > 0 && bands.value.every((b) => b.status === 'READY'))

const activateDisabledReason = computed(() =>
  allBandsReady.value ? '' : t('billing.priceRevisions.activateDisabledReason'))

/**
 * AC-151: PROVISIONING のまま停滞している（=reconcile 導線を出す）状態かどうか。
 * reconcile は PROVISIONING 専用（PROVISION_FAILED の再実行は retry-provision の責務。BE も409を返す）。
 * 停滞の判定（staleThreshold=9分）は BE が注入時計で行い、未満なら 409 PRICE_REVISION_020 を返すので
 * 「処理中」の文言で知らせる（apiErrorMessage）。
 */
const showReconcile = computed(() => revision.value?.status === 'PROVISIONING')

/** 未確定の改定だけを取り消せる（DRAFT / READY / PROVISION_FAILED）。 */
const CANCELLABLE_STATUSES = ['DRAFT', 'READY', 'PROVISION_FAILED']
const canCancel = computed(() => !!revision.value && CANCELLABLE_STATUSES.includes(revision.value.status))

function statusSeverity(status: string): 'success' | 'warn' | 'secondary' | 'danger' | 'info' {
  if (status === 'ACTIVE' || status === 'READY') return 'success'
  if (status === 'PROVISION_FAILED') return 'danger'
  if (status === 'PROVISIONING' || status === 'SCHEDULED') return 'warn'
  if (status === 'RETIRED' || status === 'CANCELLED') return 'secondary'
  return 'info'
}

/**
 * AC-161: エラーコード別に別々の文言キーへ振り分ける（overlap/CAS競合/税コード不正/
 * RECONCILE_ATTRIBUTE_MISMATCH/PROCESSING を判別）。band.provisionErrorCode は
 * `PriceRevisionErrorCode` の enum 名（例: RECONCILE_ATTRIBUTE_MISMATCH）、
 * BE 例外の簡易メッセージ、または PROCESSING（冪等 lease 保持中）のいずれかが入る。
 */
function bandErrorMessage(code?: string | null): string {
  if (!code) return ''
  if (code.includes('REVISION_OVERLAP') || code.includes('OVERLAP')) {
    return t('billing.priceRevisions.errorOverlap')
  }
  if (code.includes('LOCK_VERSION_CONFLICT')) {
    return t('billing.priceRevisions.errorLockVersionConflict')
  }
  if (code.includes('TAX_CODE_NOT_FOUND') || code.includes('INVALID_TAX_CODE')) {
    return t('billing.priceRevisions.errorInvalidTaxCode')
  }
  if (code.includes('TAX_SNAPSHOT_LEGACY_FORMAT')) {
    return t('billing.priceRevisions.errorTaxSnapshotLegacy')
  }
  if (code.includes('RECONCILE_ATTRIBUTE_MISMATCH')) {
    return t('billing.priceRevisions.errorReconcileMismatch')
  }
  if (code.includes('PROCESSING') || code.includes('PROVISION_IN_PROGRESS')) {
    return t('billing.priceRevisions.errorProvisionInProgress')
  }
  if (code.includes('STATE_CONFLICT')) {
    return t('billing.priceRevisions.errorStateConflict')
  }
  // 未知のコードを「状態の衝突」に寄せると、実際には別の失敗（Stripe 側の拒否・サーバーエラー等）なのに
  // 「現在の状態ではこの操作を実行できません」と誤った案内になる。汎用の失敗文言にする。
  return t('billing.priceRevisions.errorUnknown')
}

/**
 * API エラー応答の code（`PriceRevisionErrorCode#getCode` の `PRICE_REVISION_0xx`）から文言キーへの対応。
 * band の provisionErrorCode（enum 名）とは表記が異なるため、応答側はこの表で振り分ける。
 */
const API_ERROR_CODE_MESSAGE_KEYS: Record<string, string> = {
  PRICE_REVISION_003: 'billing.priceRevisions.errorInvalidTaxCode',
  PRICE_REVISION_013: 'billing.priceRevisions.errorFutureExists',
  PRICE_REVISION_014: 'billing.priceRevisions.errorOverlap',
  PRICE_REVISION_017: 'billing.priceRevisions.errorLockVersionConflict',
  PRICE_REVISION_018: 'billing.priceRevisions.errorStateConflict',
  PRICE_REVISION_019: 'billing.priceRevisions.errorReconcileMismatch',
  PRICE_REVISION_020: 'billing.priceRevisions.errorProvisionInProgress',
  PRICE_REVISION_023: 'billing.priceRevisions.errorReservationOrder',
}

/**
 * API 呼び出し失敗時（トースト表示用）の振り分け。価格改定の既知コードだけを専用文言にし、
 * 未知のコード（COMMON_999 等）は null を返して共通のエラー処理（{@link notifyActionError}）へ委ねる。
 */
function apiErrorMessage(err: unknown): string | null {
  const apiError = err as { data?: { error?: { code?: string } } }
  const code = apiError?.data?.error?.code
  if (!code) return null
  const key = API_ERROR_CODE_MESSAGE_KEYS[code]
  return key ? t(key) : null
}

/** HTTP 5xx か。5xx は useApi の共通ハンドラが「サーバーエラー」のトーストを既に出している。 */
function isServerError(err: unknown): boolean {
  const apiError = err as { statusCode?: number; status?: number }
  const status = apiError?.statusCode ?? apiError?.status
  return typeof status === 'number' && status >= 500
}

/**
 * 操作（provision/retry/reconcile/cancel/activate）の失敗を1回だけ知らせる。
 * - 価格改定の既知コード → 専用文言
 * - 5xx → useApi の共通ハンドラがトースト済みのため、ここでは重ねて出さない（二重表示の防止）
 * - それ以外 → useErrorHandler.handleApiError（BE の message / 汎用文言）
 */
function notifyActionError(err: unknown, context: string) {
  const mapped = apiErrorMessage(err)
  if (mapped) {
    notification.error(mapped)
    return
  }
  if (isServerError(err)) return
  handleApiError(err, context)
}

// ============================================================
// ネットワーク断検知・Idempotency-Key の使い分け（AC-158）
// ============================================================

/** レスポンスを受け取れず通信結果が不明なエラーかどうか（HTTPステータスが無い＝未達）。 */
function isNetworkError(err: unknown): boolean {
  const apiError = err as { statusCode?: number; status?: number; data?: unknown }
  return apiError?.statusCode === undefined && apiError?.status === undefined && apiError?.data === undefined
}

/**
 * 通信結果不明（ネットワーク断・タイムアウト）の自動再送。同一 Idempotency-Key を使い回すことで
 * サーバー側の冪等判定を壊さない（1回だけ自動再送し、それでも失敗すれば呼び出し元に例外を返す）。
 */
async function autoResendOnNetworkError(
  action: (key: string) => Promise<PriceRevisionResponse>,
  key: string,
): Promise<PriceRevisionResponse> {
  try {
    return await action(key)
  } catch (err) {
    if (isNetworkError(err)) {
      // 同一キーで1回だけ自動再送する。
      return action(key)
    }
    throw err
  }
}

// ============================================================
// Provision / Retry / Reconcile / Activate（AC-148/151/152）
// ============================================================

const provisioning = ref(false)
const retrying = ref(false)
const reconciling = ref(false)
const activating = ref(false)
const cancelling = ref(false)
const busy = computed(() => loading.value || provisioning.value || retrying.value || reconciling.value
  || activating.value || cancelling.value)

async function onProvisionClick() {
  if (revision.value?.status !== 'DRAFT' || busy.value) return
  provisioning.value = true
  const key = crypto.randomUUID()
  try {
    const result = await autoResendOnNetworkError(
      (idempotencyKey) => billingApi.provisionPriceRevision(revision.value!.id, revision.value!.lockVersion ?? 0, idempotencyKey)
        .then((r) => r.data),
      key,
    )
    revision.value = result
    notification.success(t('billing.priceRevisions.provisionSuccess'))
  } catch (err) {
    console.error('price-revisions/[id].vue: provision failed', err)
    notifyActionError(err, 'price-revisions-provision')
  } finally {
    provisioning.value = false
  }
}

/** AC-158: 業務再試行ボタン。押下のたびに新しい Idempotency-Key を発行する。 */
async function onRetryProvisionClick() {
  if (revision.value?.status !== 'PROVISION_FAILED' || busy.value) return
  retrying.value = true
  const key = crypto.randomUUID()
  try {
    const result = await autoResendOnNetworkError(
      (idempotencyKey) => billingApi.retryProvisionPriceRevision(revision.value!.id, revision.value!.lockVersion ?? 0, idempotencyKey)
        .then((r) => r.data),
      key,
    )
    revision.value = result
    notification.success(t('billing.priceRevisions.retryProvisionSuccess'))
  } catch (err) {
    console.error('price-revisions/[id].vue: retry-provision failed', err)
    notifyActionError(err, 'price-revisions-retry-provision')
  } finally {
    retrying.value = false
  }
}

async function onReconcileClick() {
  if (!revision.value || busy.value) return
  reconciling.value = true
  const key = crypto.randomUUID()
  try {
    const result = await autoResendOnNetworkError(
      (idempotencyKey) => billingApi.reconcileProvisionPriceRevision(revision.value!.id, revision.value!.lockVersion ?? 0, idempotencyKey)
        .then((r) => r.data),
      key,
    )
    revision.value = result
    notification.success(t('billing.priceRevisions.reconcileProvisionSuccess'))
  } catch (err) {
    console.error('price-revisions/[id].vue: reconcile-provision failed', err)
    notifyActionError(err, 'price-revisions-reconcile-provision')
  } finally {
    reconciling.value = false
  }
}

/** 取り消しの実行本体。確認ダイアログの accept から呼ばれる（押下ごとに新しい Idempotency-Key・AC-158）。 */
async function executeCancel() {
  if (!revision.value || busy.value || !canCancel.value) return
  cancelling.value = true
  const key = crypto.randomUUID()
  try {
    const result = await autoResendOnNetworkError(
      (idempotencyKey) => billingApi.cancelPriceRevision(revision.value!.id, revision.value!.lockVersion ?? 0, idempotencyKey)
        .then((r) => r.data),
      key,
    )
    revision.value = result
    notification.success(t('billing.priceRevisions.cancelSuccess'))
  } catch (err) {
    console.error('price-revisions/[id].vue: cancel failed', err)
    notifyActionError(err, 'price-revisions-cancel')
  } finally {
    cancelling.value = false
  }
}

/** 取り消し。PrimeVue の useConfirm 経由で確認を取ってから実行する（FE規約41行: window.confirm 禁止）。 */
function onCancelClick() {
  if (!revision.value || busy.value || !canCancel.value) return
  confirmAction({
    message: t('billing.priceRevisions.confirmCancel'),
    onAccept: executeCancel,
  })
}

async function executeActivate() {
  if (!revision.value || busy.value || !allBandsReady.value) return
  activating.value = true
  const key = crypto.randomUUID()
  try {
    const result = await autoResendOnNetworkError(
      (idempotencyKey) => billingApi.activatePriceRevision(revision.value!.id, revision.value!.lockVersion ?? 0, idempotencyKey)
        .then((r) => r.data),
      key,
    )
    revision.value = result
    notification.success(t('billing.priceRevisions.activateSuccess'))
  } catch (err) {
    console.error('price-revisions/[id].vue: activate failed', err)
    notifyActionError(err, 'price-revisions-activate')
  } finally {
    activating.value = false
  }
}

/** Activate。PrimeVue の useConfirm 経由で確認を取ってから実行する（FE規約41行: window.confirm 禁止）。 */
function onActivateClick() {
  if (!revision.value || busy.value || !allBandsReady.value) return
  confirmAction({
    message: t('billing.priceRevisions.confirmActivate'),
    onAccept: executeActivate,
  })
}
</script>

<template>
  <div class="mx-auto max-w-screen-xl space-y-6 p-4">
    <div
      v-if="!isAllowed"
      class="flex flex-col items-center gap-3 rounded-xl border border-dashed border-surface-300 py-16 text-surface-400"
    >
      <i class="pi pi-lock text-4xl" aria-hidden="true" />
      <p class="text-sm">{{ t('billing.priceRevisions.noPermission') }}</p>
    </div>

    <template v-else>
      <header class="flex flex-wrap items-center justify-between gap-2">
        <div class="flex items-center gap-2">
          <Button
            icon="pi pi-arrow-left"
            text
            aria-label="back-to-list"
            :label="t('billing.priceRevisions.backToList')"
            @click="backToList"
          />
        </div>
        <h1 class="text-2xl font-bold text-surface-800 dark:text-surface-100">
          {{ t('billing.priceRevisions.detailTitle') }}
        </h1>
      </header>

      <div v-if="loading" class="flex items-center justify-center py-12">
        <i class="pi pi-spin pi-spinner mr-2 text-2xl text-surface-400" aria-hidden="true" />
      </div>

      <template v-else-if="revision">
        <section class="grid grid-cols-2 gap-3 rounded-md border border-surface-200 p-4 text-sm dark:border-surface-700 md:grid-cols-4">
          <div>
            <span class="block text-xs text-surface-500">{{ t('billing.priceRevisions.productKey') }}</span>
            <span>{{ productKeyLabel(revision.productKind, revision.productKey) }}</span>
          </div>
          <div>
            <span class="block text-xs text-surface-500">{{ t('billing.priceRevisions.scopeKind') }}</span>
            <span>{{ scopeKindLabel(revision.scopeKind) }}</span>
          </div>
          <div>
            <span class="block text-xs text-surface-500">{{ t('billing.priceRevisions.status') }}</span>
            <Tag :value="statusLabel(revision.status)" :severity="statusSeverity(revision.status)" />
          </div>
          <div>
            <span class="block text-xs text-surface-500">{{ t('billing.priceRevisions.effectiveFrom') }}</span>
            <span>{{ formatDateTime(revision.effectiveFrom) }}</span>
          </div>
        </section>

        <!-- band別成否・エラー・試行回数（AC-148） -->
        <DataTable :value="bands" data-key="id" striped-rows class="text-sm">
          <template #empty>
            <p class="py-8 text-center text-surface-400">{{ t('billing.priceRevisions.noData') }}</p>
          </template>
          <Column :header="t('billing.priceRevisions.bandNo')" field="bandNo" />
          <Column :header="t('billing.priceRevisions.status')">
            <template #body="{ data: row }: { data: PriceRevisionBandResponse }">
              <Tag :value="statusLabel(row.status)" :severity="statusSeverity(row.status)" />
            </template>
          </Column>
          <Column :header="t('billing.priceRevisions.taxBehavior')">
            <template #body="{ data: row }: { data: PriceRevisionBandResponse }">
              {{ taxBehaviorLabel(row.taxBehavior) }}
            </template>
          </Column>
          <Column :header="t('billing.priceRevisions.amountIncludingTax')" field="amountIncludingTax" />
          <Column :header="t('billing.priceRevisions.stripePriceRef')">
            <template #body="{ data: row }: { data: PriceRevisionBandResponse }">
              <code
                v-if="row.stripePriceRef"
                class="break-all text-xs"
                :aria-label="`band-stripe-price-ref-${row.bandNo}`"
              >{{ row.stripePriceRef }}</code>
              <span v-else class="text-xs text-surface-400" :aria-label="`band-stripe-price-ref-${row.bandNo}`">
                {{ t('billing.priceRevisions.stripePriceRefUnset') }}
              </span>
            </template>
          </Column>
          <Column :header="t('billing.priceRevisions.attemptCount')">
            <template #body="{ data: row }: { data: PriceRevisionBandResponse }">
              <span data-testid="band-attempt-count">{{ row.provisionAttempts }}</span>
            </template>
          </Column>
          <Column :header="t('billing.priceRevisions.provisionErrorLabel')">
            <template #body="{ data: row }: { data: PriceRevisionBandResponse }">
              <span
                v-if="row.provisionErrorCode"
                class="text-xs text-red-600 dark:text-red-400"
                :aria-label="`band-error-${row.bandNo}`"
              >{{ bandErrorMessage(row.provisionErrorCode) }}</span>
              <p v-if="provisionTodo(row)" class="mt-2 text-sm" data-testid="provision-recovery-todo">{{ provisionTodo(row) }}</p>
            </template>
          </Column>
        </DataTable>

        <!-- PROVISIONING 停滞時の reconcile 導線（AC-151） -->
        <p v-if="revision.status === 'PROVISIONING'" class="text-xs text-surface-500">
          {{ t('billing.priceRevisions.status') }}: {{ statusLabel(revision.status) }}
        </p>

        <!-- 操作導線: provision / retry-provision / reconcile-provision / activate -->
        <div class="flex flex-wrap items-center gap-2">
          <Button
            :label="t('billing.priceRevisions.provisionAction')"
            icon="pi pi-play"
            aria-label="provision-price-revision"
            :loading="provisioning"
            :disabled="loading || busy || revision.status !== 'DRAFT'"
            @click="onProvisionClick"
          />
          <Button
            :label="t('billing.priceRevisions.retryProvisionAction')"
            icon="pi pi-refresh"
            severity="secondary"
            aria-label="retry-provision-price-revision"
            :loading="retrying"
            :disabled="revision.status !== 'PROVISION_FAILED' || busy"
            @click="onRetryProvisionClick"
          />
          <Button
            v-if="showReconcile"
            :label="t('billing.priceRevisions.reconcileProvisionAction')"
            icon="pi pi-sync"
            severity="secondary"
            aria-label="reconcile-provision-price-revision"
            :loading="reconciling"
            :disabled="busy"
            @click="onReconcileClick"
          />
          <Button
            :label="t('billing.priceRevisions.activateAction')"
            icon="pi pi-check"
            severity="success"
            aria-label="activate-price-revision"
            :loading="activating"
            :disabled="!allBandsReady || loading || busy"
            @click="onActivateClick"
          />
          <Button
            v-if="canCancel"
            :label="t('billing.priceRevisions.cancelAction')"
            icon="pi pi-times"
            severity="danger"
            outlined
            aria-label="cancel-price-revision"
            :loading="cancelling"
            :disabled="busy"
            @click="onCancelClick"
          />
        </div>
        <p v-if="!allBandsReady" class="text-xs text-surface-500" aria-label="activate-disabled-reason">
          {{ activateDisabledReason }}
        </p>
      </template>
    </template>
  </div>
</template>
