<script setup lang="ts">
/**
 * 価格改定（price-revisions）管理画面 — 一覧・検索・DRAFT作成・税コードマスタCRUD。
 *
 * 正本: `.claude/campaigns/price-rev-plan-v3.md` K群 AC-146〜AC-165。
 * `pages/system-admin/provisioning/index.vue` を金型に踏襲する。
 */
import Button from 'primevue/button'
import Column from 'primevue/column'
import DataTable from 'primevue/datatable'
import Dialog from 'primevue/dialog'
import Dropdown from 'primevue/dropdown'
import InputNumber from 'primevue/inputnumber'
import InputText from 'primevue/inputtext'
import Tag from 'primevue/tag'

import {
  basisPointsToPercent,
  buildProductKeyOptions,
  buildTaxCodeOptions,
  isSelectableOption,
  percentToBasisPoints,
} from '~/utils/priceRevisionForm'
import type {
  BillingFeatureAdminResponse,
  BillingPlanAdminResponse,
  BillingTaxCodeCreateRequest,
  BillingTaxCodeResponse,
  PriceRevisionBandInput,
  PriceRevisionProductKind,
  PriceRevisionStatus,
  PriceRevisionSummaryResponse,
} from '~/composables/useBillingApi'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t, te } = useI18n()
const authStore = useAuthStore()
const billingApi = useBillingApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { formatDateTime, buildOffsetDateTimeFromLocalInput } = useDatetime()

/**
 * `<input type="datetime-local">` の値（例 `2026-09-24T12:00`。オフセットを持たない）を、
 * BE の `Instant` が受理するオフセット付き ISO-8601 へ変換する。
 *
 * オフセット無しのまま送ると Jackson が `Instant` に解釈できず 400 になる。入力値は「画面で指した
 * 壁時計」なので、文字列の成分から直接ユーザーTZのオフセットを付ける（`new Date()` を経由すると
 * ブラウザTZの DST 境界で 1 時間ずれる。`formatDateTime` の表示と往復しても値がずれない）。
 *
 * ユーザーTZの DST 開始で**存在しない壁時計**（例: America/New_York の 2026-03-08 02:30）の場合は
 * `null` を返す（2026-09-24 検分指摘 P2）。呼び出し側は必ず `isNonexistentDstTime` でバリデーション
 * してから送信すること。
 */
function toInstantPayload(datetimeLocal: string): string | null {
  return buildOffsetDateTimeFromLocalInput(datetimeLocal)
}

/**
 * 入力済みの datetime-local 値が、ユーザーTZの DST 開始で存在しない壁時計かどうか。
 * フォームのバリデーション表示・送信ブロックに使う（黙って1時間ずれた値を送らないため）。
 */
function isNonexistentDstTime(datetimeLocal: string): boolean {
  if (!datetimeLocal) return false
  try {
    return buildOffsetDateTimeFromLocalInput(datetimeLocal) === null
  } catch {
    return false
  }
}

const isAllowed = computed(() => authStore.isSystemAdmin)

const STATUS_OPTIONS: PriceRevisionStatus[] = [
  'DRAFT', 'PROVISIONING', 'PROVISION_FAILED', 'READY', 'SCHEDULED', 'ACTIVE', 'RETIRED', 'CANCELLED',
]

// 表示ラベルのみを変換する。選択値・API パラメータには内部値を維持する。
const statusLabel = (value: string) => t(`billing.priceRevisions.labels.status.${value}`)
const productKindLabel = (value: string) => t(`billing.priceRevisions.labels.productKind.${value}`)
const scopeKindLabel = (value: string) => t(`billing.priceRevisions.labels.scopeKind.${value}`)
const taxBehaviorLabel = (value: string) => t(`billing.priceRevisions.labels.taxBehavior.${value}`)

function productKeyLabel(kind: PriceRevisionProductKind, key: string): string {
  if (kind === 'PLAN' && ['FREE', 'BASIC', 'FULL'].includes(key)) {
    return t(`billing.priceRevisions.labels.productKey.${key}`)
  }
  const catalogNameKey = kind === 'ADDON'
    ? features.value.find(feature => feature.featureKey === key)?.displayNameKey
    : plans.value.find(plan => plan.planKey === key)?.displayNameKey
  // 一覧はカタログ未取得でも既知の機能辞書を利用できる。
  const dictionaryKey = kind === 'ADDON' ? `billing.features.${key.replaceAll('.', '_')}.name` : ''
  const translationKey = [catalogNameKey, dictionaryKey].find(candidate => candidate && te?.(candidate))
  return translationKey ? t(translationKey) : t('billing.priceRevisions.productKeyFallback', { key })
}

// ============================================================
// 一覧・検索・ページング
// ============================================================

const loading = ref(true)
const loadFailed = ref(false)
const revisions = ref<PriceRevisionSummaryResponse[]>([])
const totalElements = ref(0)
const page = ref(0)
const pageSize = ref(20)
const filterStatus = ref<PriceRevisionStatus | null>(null)
const filterProductKey = ref('')

async function load() {
  loading.value = true
  loadFailed.value = false
  try {
    const result = await billingApi.listPriceRevisions({
      status: filterStatus.value ?? undefined,
      productKey: filterProductKey.value || undefined,
      page: page.value,
      size: pageSize.value,
    })
    revisions.value = result.data.items
    totalElements.value = result.data.totalElements
  } catch (err) {
    console.error('price-revisions/index.vue: load failed', err)
    notification.error(t('billing.priceRevisions.loadFailed'))
    loadFailed.value = true
  } finally {
    loading.value = false
  }
}

// 権限が無ければ一覧 API を呼ばない（呼ぶと 403 を受けて「読み込みに失敗しました」のトーストまで出てしまい、
// 権限なし表示と二重に知らせることになる）。
onMounted(() => {
  if (isAllowed.value) void load()
})

function goToDetail(row: PriceRevisionSummaryResponse) {
  navigateTo(`/system-admin/price-revisions/${row.id}`)
}

function statusSeverity(status: PriceRevisionStatus): 'success' | 'warn' | 'secondary' | 'danger' | 'info' {
  if (status === 'ACTIVE' || status === 'READY') return 'success'
  if (status === 'PROVISION_FAILED') return 'danger'
  if (status === 'PROVISIONING' || status === 'SCHEDULED') return 'warn'
  if (status === 'RETIRED' || status === 'CANCELLED') return 'secondary'
  return 'info'
}

// ============================================================
// DRAFT 作成
// ============================================================

const createDialogOpen = ref(false)
const creating = ref(false)

const form = reactive({
  productKind: 'PLAN' as PriceRevisionProductKind,
  productKey: '',
  scopeKind: 'USER' as 'USER' | 'TEAM' | 'ORG',
  effectiveFrom: '',
  effectiveUntil: '',
})

/** taxMode: 入力金額が税込か税抜か（未選択のまま送信させない・AC-153）。 */
const taxMode = ref<'EXCLUSIVE' | 'INCLUSIVE' | null>(null)

const bandForm = reactive<{ bandNo: number; minMembers: number; maxMembers: number | null; inputAmount: number | null; taxCode: string }>({
  bandNo: 1,
  minMembers: 1,
  maxMembers: null,
  inputAmount: null,
  taxCode: '',
})

// 商品キー・税コードの選択肢（BE の既存マスタ API から取得。存在しない値を送信前に防ぐ）
const plans = ref<BillingPlanAdminResponse[]>([])
const features = ref<BillingFeatureAdminResponse[]>([])
const taxCodes = ref<BillingTaxCodeResponse[]>([])
const createOptionsLoading = ref(false)

const productKeyOptions = computed<string[]>(() =>
  buildProductKeyOptions(form.productKind, plans.value, features.value))

/** 適用開始日時の epoch ミリ秒（未入力・DST 不存在時刻は null → 税コードは選べない）。 */
const effectiveFromMillis = computed<number | null>(() => {
  if (!form.effectiveFrom) return null
  // datetime-local の値は常に整形済み。DST で存在しない壁時計は null（税コードは選べない）。
  const instant = toInstantPayload(form.effectiveFrom)
  return instant === null ? null : Date.parse(instant)
})

/** 税コードマスタ（一覧ダイアログと共用）から、適用開始日時に有効なものだけを選択肢にする。 */
const taxCodeChoices = computed(() => buildTaxCodeOptions(taxCodes.value, effectiveFromMillis.value))
const taxCodeOptionValues = computed<string[]>(() => taxCodeChoices.value.map((c) => c.code))

/** 参考税率（画面プレビュー専用。確定値はサーバー側 BillingTaxDerivationService が計算する）。 */
const previewRateBasisPoints = computed<number | null>(() =>
  taxCodeChoices.value.find((c) => c.code === bandForm.taxCode)?.rateBasisPoints ?? null)

/** 税コード選択済みのときだけプレビューを出す（未選択で税額0と表示して誤解させない）。 */
const taxPreviewAvailable = computed(() => previewRateBasisPoints.value !== null)

/** 税コードの表示名（コード + 税率％）。 */
function taxCodeOptionLabel(code: string): string {
  const choice = taxCodeChoices.value.find((c) => c.code === code)
  return choice
    ? t('billing.priceRevisions.taxCodeOption', { code: choice.code, rate: basisPointsToPercent(choice.rateBasisPoints) })
    : code
}

async function loadCreateOptions() {
  createOptionsLoading.value = true
  try {
    const [planResult, featureResult, taxCodeResult] = await Promise.all([
      billingApi.listPlansAdmin(),
      billingApi.listFeaturesAdmin(),
      billingApi.listTaxCodes(),
    ])
    plans.value = planResult.data
    features.value = featureResult.data
    taxCodes.value = taxCodeResult
  } catch (err) {
    console.error('price-revisions/index.vue: loadCreateOptions failed', err)
    notification.error(t('billing.priceRevisions.loadOptionsFailed'))
    plans.value = []
    features.value = []
  } finally {
    createOptionsLoading.value = false
  }
}

// 商品種別・適用開始日時を変えたら、選択肢から外れた値は選択を解除する（古い値を送らない）。
watch(productKeyOptions, (options) => {
  if (form.productKey && !isSelectableOption(form.productKey, options)) form.productKey = ''
})
watch(taxCodeOptionValues, (options) => {
  if (bandForm.taxCode && !isSelectableOption(bandForm.taxCode, options)) bandForm.taxCode = ''
})

const taxExcludedPreview = computed<number>(() => {
  const rate = previewRateBasisPoints.value
  if (!bandForm.inputAmount || !taxMode.value || rate === null) return 0
  if (taxMode.value === 'EXCLUSIVE') return bandForm.inputAmount
  return Math.round(bandForm.inputAmount / (1 + rate / 10000))
})

const taxAmountPreview = computed<number>(() => {
  const rate = previewRateBasisPoints.value
  if (!bandForm.inputAmount || !taxMode.value || rate === null) return 0
  return Math.round(taxExcludedPreview.value * (rate / 10000))
})

const taxIncludedPreview = computed<number>(() => taxExcludedPreview.value + taxAmountPreview.value)

/** effectiveFrom が DST 開始で存在しない壁時計か（AC-158系・2026-09-24 検分指摘 P2）。 */
const effectiveFromDstInvalid = computed(() => isNonexistentDstTime(form.effectiveFrom))
/** effectiveUntil が DST 開始で存在しない壁時計か。未入力（任意項目）は無効扱いしない。 */
const effectiveUntilDstInvalid = computed(() => isNonexistentDstTime(form.effectiveUntil))

const canCreate = computed(() =>
  !creating.value
  && isSelectableOption(form.productKey, productKeyOptions.value)
  && form.effectiveFrom.length > 0
  && !effectiveFromDstInvalid.value
  && !effectiveUntilDstInvalid.value
  && !!taxMode.value
  && !!bandForm.inputAmount
  && isSelectableOption(bandForm.taxCode, taxCodeOptionValues.value))

function openCreateDialog() {
  form.productKind = 'PLAN'
  form.productKey = ''
  form.scopeKind = 'USER'
  form.effectiveFrom = ''
  form.effectiveUntil = ''
  taxMode.value = null
  bandForm.bandNo = 1
  bandForm.minMembers = 1
  bandForm.maxMembers = null
  bandForm.inputAmount = null
  bandForm.taxCode = ''
  createDialogOpen.value = true
  void loadCreateOptions()
}

function onCreateDialogEsc(event: KeyboardEvent) {
  if (event.key === 'Escape') createDialogOpen.value = false
}

async function createPriceRevision() {
  // 送信前に選択肢外の値（存在しない商品キー・税コード）を弾く。canCreate が同じ条件を含むが、
  // 呼び出し経路に依らず必ずここで止める。
  if (!canCreate.value || !taxMode.value || !bandForm.inputAmount) return
  const effectiveFromInstant = toInstantPayload(form.effectiveFrom)
  const effectiveUntilInstant = form.effectiveUntil ? toInstantPayload(form.effectiveUntil) : null
  // canCreate で既に弾いているはずだが、二重送信対策の防御としても null を送らない。
  if (effectiveFromInstant === null || (form.effectiveUntil && effectiveUntilInstant === null)) {
    notification.error(t('billing.priceRevisions.errorNonexistentDstTime'))
    return
  }
  creating.value = true
  try {
    const bands: PriceRevisionBandInput[] = [{
      bandNo: bandForm.bandNo,
      minMembers: bandForm.minMembers,
      maxMembers: bandForm.maxMembers,
      inputAmount: bandForm.inputAmount,
      taxBehavior: taxMode.value,
      taxCode: bandForm.taxCode,
    }]
    const result = await billingApi.createPriceRevision({
      productKind: form.productKind,
      productKey: form.productKey,
      scopeKind: form.scopeKind,
      effectiveFrom: effectiveFromInstant,
      effectiveUntil: effectiveUntilInstant,
      bands,
    })
    notification.success(t('billing.priceRevisions.createSuccess'))
    createDialogOpen.value = false
    // 作成直後は必ず 'DRAFT'。
    if (result.data.status === 'DRAFT') {
      await navigateTo(`/system-admin/price-revisions/${result.data.id}`)
    }
    await load()
  } catch (err) {
    console.error('price-revisions/index.vue: create failed', err)
    const apiError = err as { data?: { error?: { code?: string } } }
    const code = apiError?.data?.error?.code
    if (code === 'PRICE_REVISION_013') {
      notification.error(t('billing.priceRevisions.errorFutureExists'))
    } else if (code === 'PRICE_REVISION_023') {
      notification.error(t('billing.priceRevisions.errorReservationOrder'))
    } else {
      handleApiError(err, 'price-revisions-create')
    }
  } finally {
    creating.value = false
  }
}

// ============================================================
// 税コードマスタ CRUD
// ============================================================

const taxCodesDialogOpen = ref(false)
const taxCodeLoading = ref(false)
const taxCodeSaving = ref(false)

/** 入力中の値。stripeTaxCode は入力欄の文字列で持ち、送信時に空なら null へ写す。 */
/** 税率の入力値（％）。送信時に basis points へ変換する（`rateBasisPoints` は直接入力させない）。 */
const taxRatePercent = ref<number | null>(10)
const taxRateBasisPoints = computed(() => percentToBasisPoints(taxRatePercent.value))
/** 入力済みだが範囲外（0〜100%以外）・0.01% 未満の端数。 */
const taxRateInvalid = computed(() => taxRatePercent.value !== null && taxRateBasisPoints.value === null)

const taxCodeForm = reactive<Omit<BillingTaxCodeCreateRequest, 'stripeTaxCode'> & { stripeTaxCode: string }>({
  code: '',
  displayName: '',
  rateBasisPoints: 1000,
  stripeTaxCode: '',
  validFrom: '',
  validUntil: null,
  enabled: true,
})

/**
 * Stripe 税コードの形式（BE `BillingTaxCodeService.STRIPE_TAX_CODE_PATTERN` と同じ `^txcd_\d{8}$`）。
 * 任意項目（BE は null を許す＝Product に tax_code を付けない）なので、空欄は妥当として扱う。
 */
const STRIPE_TAX_CODE_PATTERN = /^txcd_\d{8}$/

/** 入力中の Stripe 税コードが形式違反か（空欄は任意項目として妥当）。 */
const stripeTaxCodeInvalid = computed(() => {
  const value = taxCodeForm.stripeTaxCode.trim()
  return value.length > 0 && !STRIPE_TAX_CODE_PATTERN.test(value)
})

/** BE の Stripe 税コード形式検証（400 PRICE_REVISION_021: txcd_ + 数字8桁）に落ちたか。 */
function isInvalidStripeTaxCode(err: unknown): boolean {
  const apiError = err as { data?: { error?: { code?: string } } }
  return apiError?.data?.error?.code === 'PRICE_REVISION_021'
}

async function loadTaxCodes() {
  taxCodeLoading.value = true
  try {
    taxCodes.value = await billingApi.listTaxCodes()
  } catch (err) {
    console.error('price-revisions/index.vue: loadTaxCodes failed', err)
    notification.error(t('billing.priceRevisions.loadFailed'))
  } finally {
    taxCodeLoading.value = false
  }
}

function openTaxCodesDialog() {
  taxCodesDialogOpen.value = true
  void loadTaxCodes()
}

/** 税コード validFrom が DST 開始で存在しない壁時計か。 */
const taxCodeValidFromDstInvalid = computed(() => isNonexistentDstTime(taxCodeForm.validFrom))

const taxCodeCreateDisabled = computed(() =>
  taxCodeSaving.value
  || !taxCodeForm.code.trim()
  || !taxCodeForm.displayName.trim()
  || !taxCodeForm.validFrom
  || taxCodeValidFromDstInvalid.value
  || stripeTaxCodeInvalid.value
  || taxRateBasisPoints.value === null)

async function submitCreateTaxCode() {
  if (!taxCodeForm.code.trim() || !taxCodeForm.displayName.trim() || !taxCodeForm.validFrom) return
  if (stripeTaxCodeInvalid.value) return
  const rateBasisPoints = taxRateBasisPoints.value
  if (rateBasisPoints === null) return
  const validFromInstant = toInstantPayload(taxCodeForm.validFrom)
  if (validFromInstant === null) {
    notification.error(t('billing.priceRevisions.errorNonexistentDstTime'))
    return
  }
  taxCodeSaving.value = true
  try {
    await billingApi.createTaxCode({
      ...taxCodeForm,
      code: taxCodeForm.code.trim(),
      rateBasisPoints,
      stripeTaxCode: taxCodeForm.stripeTaxCode.trim() || null,
      validFrom: validFromInstant,
    })
    notification.success(t('billing.priceRevisions.taxCodeCreateSuccess'))
    taxCodeForm.code = ''
    taxCodeForm.displayName = ''
    taxCodeForm.stripeTaxCode = ''
    await loadTaxCodes()
  } catch (err) {
    console.error('price-revisions/index.vue: createTaxCode failed', err)
    if (isInvalidStripeTaxCode(err)) notification.error(t('billing.priceRevisions.errorInvalidStripeTaxCode'))
    else handleApiError(err, 'price-revisions-tax-code-create')
  } finally {
    taxCodeSaving.value = false
  }
}

async function updateTaxCode(row: BillingTaxCodeResponse, enabled: boolean) {
  try {
    await billingApi.updateTaxCode(row.id, {
      displayName: row.displayName,
      stripeTaxCode: row.stripeTaxCode,
      validUntil: row.validUntil,
      enabled,
    })
    await loadTaxCodes()
  } catch (err) {
    console.error('price-revisions/index.vue: updateTaxCode failed', err)
    if (isInvalidStripeTaxCode(err)) notification.error(t('billing.priceRevisions.errorInvalidStripeTaxCode'))
    else handleApiError(err, 'price-revisions-tax-code-update')
  }
}

async function deactivateTaxCode(row: BillingTaxCodeResponse) {
  try {
    await billingApi.deactivateTaxCode(row.id)
    await loadTaxCodes()
  } catch (err) {
    console.error('price-revisions/index.vue: deactivateTaxCode failed', err)
    handleApiError(err, 'price-revisions-tax-code-deactivate')
  }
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
        <h1 class="text-2xl font-bold text-surface-800 dark:text-surface-100">
          {{ t('billing.priceRevisions.listTitle') }}
        </h1>
        <div class="flex flex-wrap items-center gap-2">
          <Button
            :label="t('billing.priceRevisions.taxCodesTitle')"
            icon="pi pi-percentage"
            severity="secondary"
            aria-label="tax-codes"
            @click="openTaxCodesDialog"
          />
          <Button
            :label="t('billing.priceRevisions.createAction')"
            icon="pi pi-plus"
            aria-label="create-price-revision"
            :disabled="loading"
            @click="openCreateDialog"
          />
        </div>
      </header>

      <p class="rounded-md bg-surface-100 p-3 text-xs text-surface-600 dark:bg-surface-800 dark:text-surface-300">
        {{ t('billing.priceRevisions.notice.nextCycle') }}<br>
        {{ t('billing.priceRevisions.notice.noSaleOnPartialFailure') }}
      </p>

      <!-- 検索条件 -->
      <div class="flex flex-wrap items-end gap-3">
        <div>
          <label class="mb-1 block text-xs" for="pr-filter-product-key">{{ t('billing.priceRevisions.productKey') }}</label>
          <InputText id="pr-filter-product-key" v-model="filterProductKey" size="small" @keyup.enter="load" />
        </div>
        <div>
          <label class="mb-1 block text-xs" for="pr-filter-status">{{ t('billing.priceRevisions.status') }}</label>
          <Dropdown
            id="pr-filter-status"
            v-model="filterStatus"
            :options="STATUS_OPTIONS"
            :option-label="statusLabel"
            show-clear
            class="w-48"
            aria-label="status-filter"
          />
        </div>
        <Button :label="t('button.search')" icon="pi pi-search" :disabled="loading" @click="page = 0; load()" />
      </div>

      <div v-if="loading" class="flex items-center justify-center py-12">
        <i class="pi pi-spin pi-spinner mr-2 text-2xl text-surface-400" aria-hidden="true" />
      </div>
      <p v-else-if="loadFailed" role="alert" class="py-12 text-center text-sm text-red-600">
        {{ t('billing.priceRevisions.loadFailed') }}
      </p>

      <!-- モバイル代替表示（375px 幅で横スクロールを起こさない・AC-164） -->
      <div v-if="!loading && !loadFailed" class="space-y-2 sm:hidden">
        <div v-if="revisions.length === 0" class="flex flex-col items-center justify-center gap-3 py-12 text-surface-400">
          <i class="pi pi-inbox text-4xl" aria-hidden="true" />
          <p class="text-sm">{{ t('billing.priceRevisions.noData') }}</p>
        </div>
        <button
          v-for="row in revisions"
          :key="row.id"
          type="button"
          class="w-full rounded-lg border border-surface-200 p-3 text-left dark:border-surface-700"
          :aria-label="`price-revision-${row.id}`"
          @click="goToDetail(row)"
        >
          <div class="flex items-center justify-between">
            <span class="font-medium">{{ productKeyLabel(row.productKind, row.productKey) }}</span>
            <Tag :value="statusLabel(row.status)" :severity="statusSeverity(row.status)" />
          </div>
          <p class="mt-1 text-xs text-surface-500">{{ formatDateTime(row.effectiveFrom) }}</p>
        </button>
      </div>

      <!-- デスクトップ表示 -->
      <DataTable
        v-if="!loading && !loadFailed"
        :value="revisions"
        data-key="id"
        striped-rows
        class="hidden text-sm sm:block"
        @row-click="(e: { data: PriceRevisionSummaryResponse }) => goToDetail(e.data)"
      >
        <template #empty>
          <div class="flex flex-col items-center justify-center gap-3 py-12 text-surface-400">
            <i class="pi pi-inbox text-4xl" aria-hidden="true" />
            <p class="text-sm">{{ t('billing.priceRevisions.noData') }}</p>
          </div>
        </template>
        <Column :header="t('billing.priceRevisions.productKey')">
          <template #body="{ data: row }: { data: PriceRevisionSummaryResponse }">
            {{ productKeyLabel(row.productKind, row.productKey) }}
          </template>
        </Column>
        <Column :header="t('billing.priceRevisions.scopeKind')">
          <template #body="{ data: row }: { data: PriceRevisionSummaryResponse }">
            {{ scopeKindLabel(row.scopeKind) }}
          </template>
        </Column>
        <Column :header="t('billing.priceRevisions.status')">
          <template #body="{ data: row }: { data: PriceRevisionSummaryResponse }">
            <Tag :value="statusLabel(row.status)" :severity="statusSeverity(row.status)" />
          </template>
        </Column>
        <Column :header="t('billing.priceRevisions.effectiveFrom')">
          <template #body="{ data: row }: { data: PriceRevisionSummaryResponse }">
            {{ formatDateTime(row.effectiveFrom) }}
          </template>
        </Column>
        <Column :header="t('common.detail')" style="width: 8rem">
          <template #body="{ data: row }: { data: PriceRevisionSummaryResponse }">
            <Button
              icon="pi pi-arrow-right"
              text
              :aria-label="`detail-${row.id}`"
              @click.stop="goToDetail(row)"
            />
          </template>
        </Column>
      </DataTable>

      <div v-if="!loading && !loadFailed" class="flex items-center justify-end gap-2 text-xs text-surface-500">
        <span>{{ totalElements }}</span>
        <Button icon="pi pi-chevron-left" text :disabled="page === 0 || loading" aria-label="prev-page" @click="page -= 1; load()" />
        <Button icon="pi pi-chevron-right" text :disabled="(page + 1) * pageSize >= totalElements || loading" aria-label="next-page" @click="page += 1; load()" />
      </div>
    </template>

    <!-- DRAFT 作成 Dialog -->
    <Dialog
      v-model:visible="createDialogOpen"
      modal
      :header="t('billing.priceRevisions.createTitle')"
      :style="{ width: 'min(36rem, calc(100vw - 2rem))' }"
      :draggable="false"
      @keydown="onCreateDialogEsc"
    >
      <div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
        <div>
          <label class="mb-1 block text-xs" for="pr-product-kind">{{ t('billing.priceRevisions.productKind') }}</label>
          <Dropdown id="pr-product-kind" v-model="form.productKind" :options="['PLAN', 'ADDON']" :option-label="productKindLabel" class="w-full" aria-label="product-kind" />
        </div>
        <div>
          <label class="mb-1 block text-xs" for="pr-product-key">{{ t('billing.priceRevisions.productKey') }}</label>
          <Dropdown
            id="pr-product-key"
            v-model="form.productKey"
            :options="productKeyOptions"
            :option-label="(key: string) => productKeyLabel(form.productKind, key)"
            :placeholder="t('billing.priceRevisions.selectProductKey')"
            :loading="createOptionsLoading"
            :empty-message="t('billing.priceRevisions.noProductOptions')"
            class="w-full"
            aria-label="product-key"
          />
        </div>
        <div>
          <label class="mb-1 block text-xs" for="pr-scope-kind">{{ t('billing.priceRevisions.scopeKind') }}</label>
          <Dropdown id="pr-scope-kind" v-model="form.scopeKind" :options="['USER', 'TEAM', 'ORG']" :option-label="scopeKindLabel" class="w-full" aria-label="scope-kind" />
        </div>
        <div>
          <label class="mb-1 block text-xs" for="pr-effective-from">{{ t('billing.priceRevisions.effectiveFrom') }}</label>
          <input id="pr-effective-from" v-model="form.effectiveFrom" type="datetime-local" class="w-full rounded border p-2 text-sm" aria-label="effective-from">
          <p
            v-if="effectiveFromDstInvalid"
            class="mt-1 text-xs text-red-600 dark:text-red-400"
            aria-label="effective-from-dst-error"
          >
            {{ t('billing.priceRevisions.errorNonexistentDstTime') }}
          </p>
        </div>
        <div class="sm:col-span-2">
          <label class="mb-1 block text-xs" for="pr-tax-mode">{{ t('billing.priceRevisions.taxBehavior') }}</label>
          <Dropdown
            id="pr-tax-mode"
            v-model="taxMode"
            :options="['EXCLUSIVE', 'INCLUSIVE']"
            :option-label="taxBehaviorLabel"
            :placeholder="t('billing.priceRevisions.taxBehavior')"
            class="w-full"
            aria-label="tax-mode"
          />
          <p class="mt-1 text-xs text-surface-500">{{ t('billing.priceRevisions.taxBehaviorHelp') }}</p>
        </div>
        <div>
          <label class="mb-1 block text-xs" for="pr-input-amount">{{ t('billing.priceRevisions.inputAmount') }}</label>
          <InputNumber id="pr-input-amount" v-model="bandForm.inputAmount" class="w-full" input-class="min-w-0 w-full" aria-label="input-amount" />
        </div>
        <div>
          <label class="mb-1 block text-xs" for="pr-tax-code">{{ t('billing.priceRevisions.taxCode') }}</label>
          <Dropdown
            id="pr-tax-code"
            v-model="bandForm.taxCode"
            :options="taxCodeOptionValues"
            :option-label="taxCodeOptionLabel"
            :placeholder="t('billing.priceRevisions.selectTaxCode')"
            :loading="createOptionsLoading"
            :empty-message="form.effectiveFrom ? t('billing.priceRevisions.noTaxCodeOptions') : t('billing.priceRevisions.taxCodeNeedsEffectiveFrom')"
            class="w-full"
            aria-label="tax-code"
          />
        </div>
      </div>

      <!-- 税額プレビュー（確定前確認・AC-154） -->
      <div class="mt-4 rounded-md border border-surface-200 p-3 text-sm dark:border-surface-700">
        <p class="mb-2 font-medium">{{ t('billing.priceRevisions.taxPreviewTitle') }}</p>
        <p v-if="!taxPreviewAvailable" class="text-xs text-surface-500" aria-label="tax-preview-hint">
          {{ t('billing.priceRevisions.taxPreviewNeedsTaxCode') }}
        </p>
        <div v-else class="grid grid-cols-3 gap-2 text-xs">
          <div>{{ t('billing.priceRevisions.amountExcludingTax') }}: {{ taxExcludedPreview }}</div>
          <div>{{ t('billing.priceRevisions.taxAmount') }}: {{ taxAmountPreview }}</div>
          <div>{{ t('billing.priceRevisions.amountIncludingTax') }}: {{ taxIncludedPreview }}</div>
        </div>
      </div>

      <template #footer>
        <Button :label="t('button.cancel')" severity="secondary" text @click="createDialogOpen = false" />
        <Button
          :label="t('billing.priceRevisions.createAction')"
          :loading="creating"
          :disabled="!canCreate || creating || !taxMode"
          aria-label="submit-create-price-revision"
          @click="createPriceRevision"
        />
      </template>
    </Dialog>

    <!-- 税コードマスタ Dialog -->
    <Dialog
      v-model:visible="taxCodesDialogOpen"
      modal
      :header="t('billing.priceRevisions.taxCodesTitle')"
      :style="{ width: 'min(48rem, calc(100vw - 2rem))' }"
      :draggable="false"
    >
      <div class="mb-4 grid grid-cols-1 items-start gap-2 sm:grid-cols-2 md:grid-cols-3">
        <InputText v-model="taxCodeForm.code" :placeholder="t('billing.priceRevisions.taxCode')" aria-label="new-tax-code-code" />
        <InputText v-model="taxCodeForm.displayName" :placeholder="t('billing.priceRevisions.taxCodeDisplayName')" aria-label="new-tax-code-display-name" />
        <div>
          <InputNumber
            v-model="taxRatePercent"
            :placeholder="t('billing.priceRevisions.taxCodeRate')"
            :min="0"
            :max="100"
            :min-fraction-digits="0"
            :max-fraction-digits="2"
            suffix="%"
            :invalid="taxRateInvalid"
            class="w-full"
            input-class="min-w-0 w-full"
            aria-label="new-tax-code-rate"
          />
          <p
            v-if="taxRateInvalid"
            class="mt-1 text-xs text-red-600 dark:text-red-400"
            aria-label="tax-rate-format-error"
          >
            {{ t('billing.priceRevisions.errorInvalidTaxRate') }}
          </p>
        </div>
        <div>
          <InputText
            v-model="taxCodeForm.stripeTaxCode"
            :placeholder="t('billing.priceRevisions.stripeTaxCodePlaceholder')"
            :invalid="stripeTaxCodeInvalid"
            class="w-full"
            aria-label="new-tax-code-stripe-tax-code"
          />
          <p
            v-if="stripeTaxCodeInvalid"
            class="mt-1 text-xs text-red-600 dark:text-red-400"
            aria-label="stripe-tax-code-format-error"
          >
            {{ t('billing.priceRevisions.errorInvalidStripeTaxCode') }}
          </p>
        </div>
        <div>
          <input v-model="taxCodeForm.validFrom" type="datetime-local" class="w-full rounded border p-2 text-sm" aria-label="new-tax-code-valid-from">
          <p
            v-if="taxCodeValidFromDstInvalid"
            class="mt-1 text-xs text-red-600 dark:text-red-400"
            aria-label="tax-code-valid-from-dst-error"
          >
            {{ t('billing.priceRevisions.errorNonexistentDstTime') }}
          </p>
        </div>
        <Button
          :label="t('billing.priceRevisions.taxCodeCreateAction')"
          :loading="taxCodeSaving"
          :disabled="taxCodeCreateDisabled"
          aria-label="submit-create-tax-code"
          @click="submitCreateTaxCode"
        />
      </div>
      <DataTable :value="taxCodes" :loading="taxCodeLoading" data-key="id" class="text-sm">
        <Column field="code" :header="t('billing.priceRevisions.taxCode')" />
        <Column field="displayName" :header="t('billing.priceRevisions.taxCodeDisplayName')" />
        <Column :header="t('billing.priceRevisions.taxCodeRate')">
          <template #body="{ data: row }: { data: BillingTaxCodeResponse }">
            {{ basisPointsToPercent(row.rateBasisPoints) }}%
          </template>
        </Column>
        <Column :header="t('billing.priceRevisions.stripeTaxCode')">
          <template #body="{ data: row }: { data: BillingTaxCodeResponse }">
            <span :aria-label="`stripe-tax-code-${row.id}`">{{ row.stripeTaxCode ?? t('billing.priceRevisions.stripeTaxCodeUnset') }}</span>
          </template>
        </Column>
        <Column :header="t('billing.priceRevisions.taxCodeEnabled')">
          <template #body="{ data: row }: { data: BillingTaxCodeResponse }">
            <Button
              :label="row.enabled ? 'ON' : 'OFF'"
              text
              size="small"
              :aria-label="`toggle-tax-code-${row.id}`"
              @click="updateTaxCode(row, !row.enabled)"
            />
          </template>
        </Column>
        <Column>
          <template #body="{ data: row }: { data: BillingTaxCodeResponse }">
            <Button
              icon="pi pi-ban"
              text
              severity="danger"
              :aria-label="`deactivate-tax-code-${row.id}`"
              @click="deactivateTaxCode(row)"
            />
          </template>
        </Column>
      </DataTable>
    </Dialog>
  </div>
</template>
