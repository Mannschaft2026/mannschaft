<script setup lang="ts">
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'
/**
 * F20.1 U-3/U-4/U-5: 課金管理パネル（個人・チーム・組織で共通利用する本体コンポーネント）。
 *
 * - 閲覧（契約中プラン・アドオン・利用できる機能一覧）はメンバー以上に許可。
 * - 操作（解約）は ADMIN のみ（`canManage` prop で出し分け。BE 認可と一致させること）。
 * - 解約・解約撤回は Billing Center PR6a の期末解約 saga API
 *   （`POST/DELETE /api/v1/me/billing/contracts/{contractId}/cancel`）を
 *   `BillingCancelReservationDialog` へ委譲する（一画面一確認・撤回導線はAC-58/59/62/63/64を
 *   同コンポーネント側で担保）。旧 `DELETE .../billing/contracts/{contractId}`（即時削除）は
 *   本パネルからの呼び出しを廃止した（Codex 検分 P1 是正。詳細は下記型定義コメント）。
 */
import type {
  BillingActiveContract,
  BillingContractChangeResponse,
  BillingEntitledFeature,
  BillingPendingChange,
  BillingScopeKind,
} from '~/composables/useBillingApi'
import BillingPriceReconcileTodo from '~/components/billing/BillingPriceReconcileTodo.vue'
import BillingCancelReservationDialog from '~/components/billing/BillingCancelReservationDialog.vue'
import BillingContractPaymentMethod from '~/components/billing/BillingContractPaymentMethod.vue'
import BillingPayerHandoverAcceptance from '~/components/billing/BillingPayerHandoverAcceptance.vue'
import BillingPlanChangeDialog from '~/components/billing/BillingPlanChangeDialog.vue'
import { isScopeNotFound } from '~/utils/loadError'
import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'
import { parseApiError } from '~/utils/apiError'
import PurchaseReauthDialog from '~/components/payment/PurchaseReauthDialog.vue'

/**
 * BE の {@code BillingActiveContract} 投影は {@code version}（05_billing_center.md:344 の
 * {@code ContractBase.version:int64}）を返す（第7隊 8f0a0bb5a1 で解消済み。Codex 検分 P1 是正）。
 * とはいえ値が欠落するケースへの安全網として、無い場合は 0 決め打ちで送らず「操作不能」を
 * 誠実に表示する（CAS の意味を失わせる対処療法はしない）。
 *
 * 生成型 {@link BillingActiveContract} は {@code version}/{@code pendingChange} を含め
 * 全フィールドが optional なので、以前の手動拡張（`WithPendingChange`）は撤去し生成型を直接使う。
 */
type BillingActiveContractWithVersion = BillingActiveContract

const { run: runStripeOperation } = useStripeOperationNotice()
const props = defineProps<{
  scopeKind: BillingScopeKind
  /** USER スコープは API 呼び出しに使わないため空文字で可。 */
  scopeId: string
  /** 解約等の操作ボタンを表示するか（ADMIN のみ true にすること）。 */
  canManage: boolean
}>()

const { t, locale } = useI18n()
const route = useRoute()
const handoverRequestId = computed(() => {
  const value = route.query.payerHandoverRequestId
  return typeof value === 'string' && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(value) ? value : null
})
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const billingApi = useBillingApi()
const { formatDate } = useDatetime()

// 価格確認 API はプラン変更と同じ BillingAccessGuard で判定される。
const priceChangeAuthorized = ref(false)
const canManagePriceChange = computed(() => props.canManage || priceChangeAuthorized.value)
watch(() => [props.scopeKind, props.scopeId], () => { priceChangeAuthorized.value = false }, { flush: 'sync' })

const loading = ref(true)
const loadFailure = shallowRef<{ error: unknown } | null>(null)
const activePlan = ref<BillingActiveContract | null>(null)
const activeAddons = ref<BillingActiveContract[]>([])
const entitledFeatures = ref<BillingEntitledFeature[]>([])
const portalScopeId = ref<number | null>(null)
const portalApi = useBillingPortal()
const portalPrepared = ref<{ scopeKind: BillingScopeKind, scopeId: number, transactionId: string } | null>(null)
const portalBusy = ref(false)
let portalGeneration = 0
let portalKey = ''
const portalPasskeyAvailable = computed(() => import.meta.client === true && !!window.PublicKeyCredential && !!navigator.credentials)
function cancelPortal() {
  portalGeneration++
  portalPrepared.value = null
  portalKey = ''
}
watch(() => [props.scopeKind, props.scopeId, props.canManage], cancelPortal)
onBeforeUnmount(cancelPortal)
async function preparePortal() {
  if (portalBusy.value || !props.canManage || portalScopeId.value == null) return
  const generation = ++portalGeneration
  portalBusy.value = true
  try {
    const scope = { scopeKind: props.scopeKind, scopeId: portalScopeId.value }
    const result = (await portalApi.prepare(scope)).data
    if (generation !== portalGeneration) return
    if (result.scopeKind !== scope.scopeKind || result.scopeId !== scope.scopeId || !result.transactionId || !result.customerId) throw new Error('invalid_portal_scope')
    portalPrepared.value = { ...scope, transactionId: result.transactionId }
    portalKey = crypto.randomUUID()
  } catch (error) {
    if (generation === portalGeneration) handleApiError(error, 'billing.manage.portal.failed')
  } finally { portalBusy.value = false }
}
function portalTransaction() {
  if (!portalPrepared.value) throw new Error('portal_not_prepared')
  return portalPrepared.value
}
async function portalPasskey() {
  const generation = portalGeneration
  const transaction = portalTransaction()
  const begin = (await portalApi.begin(transaction)).data
  if (generation !== portalGeneration) return false
  const credential = await navigator.credentials.get({ publicKey: {
    challenge: b64urlToBuf(begin.challenge), rpId: begin.rpId, timeout: begin.timeout,
    userVerification: 'required',
    allowCredentials: begin.allowCredentials.map(id => ({ type: 'public-key' as const, id: b64urlToBuf(id) })),
  } }) as PublicKeyCredential | null
  if (!credential || generation !== portalGeneration) return false
  const assertion = credential.response as AuthenticatorAssertionResponse
  await portalApi.complete(transaction, { credentialId: bufToB64url(credential.rawId),
    authenticatorData: bufToB64url(assertion.authenticatorData), clientDataJson: bufToB64url(assertion.clientDataJSON),
    signature: bufToB64url(assertion.signature), signCount: new DataView(assertion.authenticatorData).getUint32(33, false) })
  return generation === portalGeneration
}
async function portalEmailSend() { await portalApi.send(portalTransaction()) }
async function portalEmailVerify(code: string) {
  const generation = portalGeneration
  await portalApi.verify(portalTransaction(), code)
  return generation === portalGeneration
}
async function openPortal() {
  const prepared = portalPrepared.value
  const key = portalKey
  if (portalBusy.value || !prepared || !key) return
  const generation = portalGeneration
  portalBusy.value = true
  try {
    const result = await runStripeOperation(() => portalApi.open(prepared, key))
    if (generation !== portalGeneration) return
    const url = new URL(result.data.url)
    if (url.protocol !== 'https:' || url.hostname !== 'billing.stripe.com') throw new Error('invalid_portal_url')
    window.location.assign(url.href)
  } catch (error) {
    if (generation === portalGeneration) {
      handleApiError(error, 'billing.manage.portal.failed')
      cancelPortal()
    }
  } finally { portalBusy.value = false }
}

const plansLinkTo = computed(() => {
  if (props.scopeKind === 'TEAM') return { path: '/billing/plans', query: { scope: 'team', slug: props.scopeId } }
  if (props.scopeKind === 'ORG') return { path: '/billing/plans', query: { scope: 'organization', slug: props.scopeId } }
  return { path: '/billing/plans' }
})

/**
 * 契約サマリを取り直す。**成功したか否かを返す**（修繕2巡目 P2-3）。
 *
 * 失敗を内部で catch して握りつぶすと、呼び出し側は「古い投影＝最新の真実」と誤認する。
 * 取得失敗を別の表示状態に保持し、空の契約として描画しない。
 */
async function load(): Promise<boolean> {
  loading.value = true
  loadFailure.value = null
  try {
    const res = await billingApi.getEntitlements(props.scopeKind, props.scopeId)
    portalScopeId.value = res.data.scopeKind === props.scopeKind && Number.isSafeInteger(res.data.scopeId) && (res.data.scopeId ?? 0) > 0
      ? res.data.scopeId! : null
    activePlan.value = res.data.activePlan ?? null
    if (acceptedCancellationChangeId.value && activePlan.value?.pendingChangeCancellation?.changeId === acceptedCancellationChangeId.value) {
      acceptedCancellationChangeId.value = null
    }
    activeAddons.value = res.data.activeAddons ?? []
    entitledFeatures.value = res.data.entitledFeatures ?? []
    return true
  }
  catch (err) {
    loadFailure.value = { error: err }
    return false
  }
  finally {
    loading.value = false
  }
}

function sourceBadgeLabel(sourceKind: string | undefined): string {
  switch (sourceKind) {
    case 'PLAN': return t('billing.manage.sourceBadge.plan')
    case 'ADDON': return t('billing.manage.sourceBadge.addon')
    case 'BETA_GRANT': return t('billing.manage.sourceBadge.betaGrant')
    case 'NONPROFIT_FREE': return t('billing.manage.sourceBadge.nonprofitFree')
    default: return t('billing.manage.sourceBadge.free')
  }
}

// === 解約（Billing Center PR6a: 期末解約の予約・撤回。AC-58/59/62/63/64 は BillingCancelReservationDialog 側） ===
const reservationTarget = ref<BillingActiveContractWithVersion | null>(null)
const reservationVisible = ref(false)

type ResumeLine = { description: string | null, amount: number, currency: string, periodStart: number | null, periodEnd: number | null }
type ResumeQuote = { currency: string, amountDue: number, amountExcludingTax: number, taxAmount: number,
  cardBrand: string, cardLast4: string, periodStart: number, periodEnd: number, lines: ResumeLine[] }
type ResumeAttempt = { contractId: string, version: number, idempotencyKey: string,
  transactionId: string, approvalContext: string, quote: ResumeQuote }
const resumePrepared = ref<ResumeAttempt | null>(null)
const resumeAuthorized = ref<ResumeAttempt | null>(null)
const resumeDraft = ref<{ contractId: string, version: number, idempotencyKey: string } | null>(null)
let resumeGeneration = 0
let resumeBusy = false
const resumeFlow = usePaymentApprovalChallenges(
  () => `/api/v1/me/billing/contracts/${resumeDraft.value?.contractId}/cancel/approvals`,
  () => ({ version: resumeDraft.value?.version, idempotencyKey: resumeDraft.value?.idempotencyKey }),
  'transactionId',
)
function clearResumeApproval() {
  resumeGeneration++
  resumePrepared.value = null
  resumeAuthorized.value = null
  resumeDraft.value = null
}
watch(() => [props.scopeKind, props.scopeId, props.canManage], clearResumeApproval)
onBeforeUnmount(clearResumeApproval)
function resumeMoney(amount: number, currency: string) {
  return new Intl.NumberFormat(undefined, { style: 'currency', currency: currency.toUpperCase() }).format(amount)
}
function validResumeQuote(q: ResumeQuote | undefined): q is ResumeQuote {
  return !!q && typeof q.currency === 'string' && q.currency.toUpperCase() === 'JPY'
    && [q.amountDue, q.amountExcludingTax, q.taxAmount, q.periodStart, q.periodEnd].every(Number.isSafeInteger)
    && q.amountDue >= 0 && q.periodStart > 0 && q.periodEnd > q.periodStart
    && typeof q.cardBrand === 'string' && /^[0-9]{4}$/.test(q.cardLast4)
    && Array.isArray(q.lines) && q.lines.length > 0
    && q.lines.every(line => Number.isSafeInteger(line.amount) && line.currency?.toUpperCase() === 'JPY')
}

/** 通常は BE から返るが、安全網として欠落時は undefined を保つ（コンポーネント冒頭のコメント参照）。 */
const reservationVersion = computed<number | undefined>(() => {
  const v = reservationTarget.value?.version
  return typeof v === 'number' ? v : undefined
})

/** BillingScheduledCancel は両フィールドが optional だが、ダイアログ側は両方揃った形を要求する。 */
const reservationCancelInfo = computed<{ scheduledAt: string; endAt: string } | null>(() => {
  const c = reservationTarget.value?.cancel
  if (c?.scheduledAt && c?.endAt) return { scheduledAt: c.scheduledAt, endAt: c.endAt }
  return null
})

function openCancel(contract: BillingActiveContract) {
  clearResumeApproval()
  reservationTarget.value = contract
  reservationVisible.value = true
}

function closeCancelReservationDialog() {
  clearResumeApproval()
  reservationVisible.value = false
}

/** 契約情報を再取得し、開いているダイアログの投影（canCancel/canResume 等）も最新化する（AC-59）。 */
async function refreshCancelReservationTarget() {
  await load()
  const id = reservationTarget.value?.contractId
  if (!id) return
  const updated: BillingActiveContractWithVersion | null =
    (activePlan.value?.contractId === id ? activePlan.value : null)
    ?? activeAddons.value.find(a => a.contractId === id)
    ?? null
  reservationTarget.value = updated
  if (!updated) reservationVisible.value = false
}

async function confirmCancelReservation() {
  const target = reservationTarget.value
  if (!target?.contractId) return
  const version = reservationVersion.value
  if (version === undefined) {
    // 症状を隠さない: version を決め打ちで送らず、明示的に失敗させて誠実にエラー表示する。
    throw new Error('billing contract version is unavailable from BillingActiveContract projection')
  }
  const contractId = target.contractId
  const cancel = () => billingApi.cancelContractReservation(contractId, version)
  const res = await ((target.priceJpySnapshot ?? 0) > 0 ? runStripeOperation(cancel) : cancel())
  if (res.data.status === 'SCHEDULED' && res.data.endAt) {
    notification.success(t('billing.manage.cancelSuccessPaid', { date: formatDate(res.data.endAt) }))
  }
  else {
    notification.success(t('billing.manage.cancelSuccessFree'))
  }
}

async function confirmResumeReservation() {
  const target = reservationTarget.value
  if (!target?.contractId) return
  if (reservationVersion.value === undefined) {
    throw new Error('billing contract version is unavailable from BillingActiveContract projection')
  }
  if (!target.currentPeriodEnd || Number.isNaN(Date.parse(target.currentPeriodEnd))) {
    throw new Error('billing contract period end is unavailable')
  }
  if (resumeAuthorized.value?.contractId === target.contractId) {
    await executeResumeReservation(resumeAuthorized.value)
    return
  }
  const generation = ++resumeGeneration
  const draft = { contractId: target.contractId, version: reservationVersion.value, idempotencyKey: crypto.randomUUID() }
  resumeDraft.value = draft
  try {
    const { data } = await resumeFlow.prepare<{ transactionId: string, version: number, approvalContext: string, quote: ResumeQuote }>()
    if (generation !== resumeGeneration || !reservationVisible.value || reservationTarget.value?.contractId !== draft.contractId) return
    if (!data.transactionId || data.version !== draft.version || !data.approvalContext || !validResumeQuote(data.quote)) {
      throw new Error('invalid resume approval quote')
    }
    resumePrepared.value = { ...draft, transactionId: data.transactionId, approvalContext: data.approvalContext, quote: data.quote }
  } catch (error) {
    if (generation === resumeGeneration) resumeDraft.value = null
    throw error
  }
}

async function executeResumeReservation(attempt: ResumeAttempt) {
  if (resumeBusy) return
  resumeBusy = true
  const generation = resumeGeneration
  try {
    await runStripeOperation(() => billingApi.resumeContractCancellation(attempt.contractId, attempt.version,
      attempt.transactionId, attempt.approvalContext, attempt.idempotencyKey))
    if (generation !== resumeGeneration || reservationTarget.value?.contractId !== attempt.contractId) return
    clearResumeApproval()
    notification.success(t('billing.manage.resumeSuccess'))
    await refreshCancelReservationTarget()
  } catch (error) {
    if (generation !== resumeGeneration) return
    if (parseApiError(error).code === 'PAYMENT_APPROVAL_001') clearResumeApproval()
    throw error
  } finally {
    resumeBusy = false
  }
}

async function confirmResumeApproval() {
  const attempt = resumePrepared.value
  if (!attempt || attempt.contractId !== reservationTarget.value?.contractId || !reservationVisible.value) return
  resumePrepared.value = null
  resumeAuthorized.value = attempt
  try { await executeResumeReservation(attempt) }
  catch (error) { handleApiError(error, 'billing.manage.cancelError') }
}

// === プラン変更（Billing Center PR6b-1: 上位プラン変更・3DS。AC-125〜135） ===
//
// **PR6a と同型の欠陥の再発防止（最重要）**: 当初の実装はダイアログへ `:preview="null"`
// `:target-plan-key="''"` `:submitting="false"` を固定値で渡し、確定ハンドラを一つも繋いでいなかった。
// 「ダイアログが開く」テストは緑のまま、押しても何も起きない no-op だった（Codex 検分 P1）。
// 現在は次の実 API へ結線してある（番人: `BillingManagePanel.planChangeWiring.spec.ts`）:
//   1. カタログ取得   GET  /api/v1/billing/plans
//   2. 事前見積り     POST /api/v1/me/billing/contracts/{id}/change-previews  （AC-1〜9）
//   3. upgrade の実行 POST /api/v1/me/billing/contracts/{id}/changes           （AC-29〜31）
//   4. 3DS の追加認証 GET  .../changes/{changeId}/payment-action               （AC-48〜54）
//      → `useStripeSetup.confirmPaymentAction`（`handleNextAction`。AC-73）
//   5. 確定待ちの追跡 `usePlanChangePolling`（間隔・回数上限あり。AC-135）
// BE のエンドポイントはスコープに関わらず `/me/billing/contracts/{contractId}` 配下へ集約されている
// ため、USER/TEAM/ORG の3スコープとも同じ経路で動く（認可は BE がスコープを解決して判定する）。
const { confirmPaymentAction } = useStripeSetup()
const planChangePolling = usePlanChangePolling()

/** ダイアログへ渡す見積りの投影（BE の Money を税込主表示の形へ写すだけ。金額計算はしない）。 */
interface PlanChangePreviewView {
  previewId: string
  kind: string
  amountDueNow: number
  currency: string
  taxSnapshot: { amountInclTax: number; amountExclTax: number; taxAmount: number; taxRate: number }
  effectiveAt: string
  expiresAt: string
}

const planChangeTarget = ref<BillingActiveContractWithVersion | null>(null)
const planChangeDialogOpen = ref(false)
const planChangePlans = ref<{ planKey: string; displayNameKey?: string }[]>([])
const planChangeTargetPlanKey = ref('')
const planChangePreview = ref<PlanChangePreviewView | null>(null)
interface PlanChangeApprovalLine {
  amount: number
  currency: string
  description?: string | null
  periodStart?: number | null
  periodEnd?: number | null
}

interface PlanChangeApprovalTerms {
  transactionId: string
  contractId: string
  fromPlan: string
  toPlan: string
  amount: number
  currency: string
  nextAmount: number
  nextAt: string
  expiresAt: string
  lines: PlanChangeApprovalLine[]
  nextLines: PlanChangeApprovalLine[]
}

interface PlanChangeApprovalQuote extends PlanChangeApprovalTerms {
  previewId: string
}

interface PlanChangeResumeQuote extends PlanChangeApprovalTerms {
  changeId: string
}

const planChangeApproval = ref<PlanChangeApprovalQuote | null>(null)
const planChangeAuthorized = ref<PlanChangeApprovalQuote | null>(null)
const planChangeResume = ref<PlanChangeResumeQuote | null>(null)
const displayedPlanChangeApproval = computed(() => planChangeApproval.value ?? planChangeResume.value)
const planChangeApprovalBreakdown = computed(() => {
  const quote = displayedPlanChangeApproval.value
  if (!quote) return []
  return [
    { key: 'current', label: t('billing.manage.planChange.amountDueNow'), lines: quote.lines },
    { key: 'next', label: t('payment.membership.subscription.nextBilling'), lines: quote.nextLines },
  ]
})
const planChangeApprovalFlow = usePaymentApprovalChallenges(
  () => `/api/v1/me/billing/contracts/${planChangeTarget.value?.contractId}/changes/approvals`,
  () => ({ previewId: planChangePreview.value?.previewId }),
  'transactionId',
)
const planChangeResumeFlow = usePaymentApprovalChallenges(
  () => `/api/v1/me/billing/contracts/${planChangeTarget.value?.contractId}/changes/${pendingPaymentChangeId()}/payment-action/approvals`,
  () => ({}),
  'transactionId',
)
const displayedPlanChangeFlow = computed(() => planChangeResume.value ? planChangeResumeFlow : planChangeApprovalFlow)

function resetPlanChangeApproval() {
  planChangeApproval.value = null
  planChangeAuthorized.value = null
  planChangeResume.value = null
}

function dismissPlanChangeApproval() {
  planChangeApproval.value = null
  planChangeResume.value = null
}

function validPlanChangeTerms(data: PlanChangeApprovalTerms) {
  return !!data.transactionId && Number.isSafeInteger(data.amount) && data.amount >= 0
    && Number.isSafeInteger(data.nextAmount) && data.nextAmount >= 0 && data.currency === 'JPY'
    && typeof data.fromPlan === 'string' && !!data.fromPlan.trim()
    && typeof data.toPlan === 'string' && !!data.toPlan.trim()
    && Number.isFinite(Date.parse(data.nextAt)) && Number.isFinite(Date.parse(data.expiresAt))
    && Array.isArray(data.lines) && Array.isArray(data.nextLines)
    && [...data.lines, ...data.nextLines].every(line => Number.isSafeInteger(line?.amount)
      && typeof line.currency === 'string' && line.currency.toUpperCase() === data.currency)
}

function planChangeTermsMatchPreview(terms: PlanChangeApprovalTerms, preview: PlanChangePreviewView) {
  return terms.amount === preview.amountDueNow && terms.currency === preview.currency
}

function planChangeAmount(amount: number, currency: string) {
  return new Intl.NumberFormat(locale.value, { style: 'currency', currency }).format(amount)
}

const planChangePreviewError = ref<string | null>(null)
const planChangeError = ref<string | null>(null)
const planChangeSubmitting = ref(false)
const planChangePaymentActionRunning = ref(false)
const planChangeRefetching = ref(false)
const planChangeId = ref<string | null>(null)
const planChangeHostedInvoice = ref<{ contractId: string, changeId: string, url: string, expiresAt: number } | null>(null)
let planChangeHostedInvoiceTimer: ReturnType<typeof setTimeout> | undefined
let planChangeDialogGeneration = 0
/** 実行直後の `status`（次の再取得までは BE 投影の pendingChange より新しい）。 */
const planChangeLatest = ref<BillingPendingChange | null>(null)

/** ダイアログへ渡す進行中変更。実行直後は自分の応答を優先し、以降は BE 投影に従う。 */
const planChangePending = computed<BillingPendingChange | null>(() =>
  planChangeLatest.value ?? planChangeTarget.value?.pendingChange ?? null,
)
const planChangeHostedInvoiceUrl = computed(() => {
  const invoice = planChangeHostedInvoice.value
  const pending = planChangePending.value
  return invoice && planChangeDialogOpen.value && planChangeTarget.value?.contractId === invoice.contractId
    && pending?.changeId === invoice.changeId && pending.paymentActionRequired
    && (pending.status === 'PENDING_PAYMENT' || pending.status === 'REQUIRES_ACTION')
    ? invoice.url : null
})

/** 契約カードに出す「支払い待ち」表示の判定（AC-104: 押す前から見える）。 */
const activePlanPendingChange = computed<BillingPendingChange | null>(() => {
  const pc = activePlan.value?.pendingChange ?? null
  if (!pc) return null
  return pc.status === 'PENDING_PAYMENT' || pc.status === 'REQUIRES_ACTION' ? pc : null
})

// 取消は ADMIN 操作とは別に、契約ごとのサーバー認可結果で表示する。
const cancellationSubmitting = ref(false)
const cancellationPolling = usePlanChangePolling()
const cancellationKey = ref<{ changeId: string; version: number; key: string } | null>(null)
const acceptedCancellationChangeId = ref<string | null>(null)
const cancellationStatus = computed(() => {
  const result = activePlan.value?.pendingChangeCancellation
  if (acceptedCancellationChangeId.value && result?.changeId !== acceptedCancellationChangeId.value) return 'PROCESSING'
  return result?.status
})
const canCancelPendingChange = computed(() => {
  const plan = activePlan.value
  const change = plan?.pendingChange
  return !!(plan?.contractId && typeof plan.version === 'number' && change?.changeId
    && change.toPlanKey && change.canCancelPendingChange
    && (change.status === 'REQUIRES_ACTION' || change.status === 'PENDING_PAYMENT')
    && !(plan.pendingChangeCancellation?.changeId === change.changeId
      && ['PROCESSING', 'CANCELLED', 'PAID', 'EXPIRED'].includes(plan.pendingChangeCancellation.status ?? ''))
    && !(acceptedCancellationChangeId.value === change.changeId))
})

async function pollCancellation() {
  await cancellationPolling.start(async () => {
    if (!await load()) return { done: false }
    return { done: cancellationStatus.value !== 'PROCESSING' }
  })
}

async function cancelPendingChange() {
  const plan = activePlan.value
  const contractId = plan?.contractId
  const version = plan?.version
  const change = plan?.pendingChange
  if (cancellationSubmitting.value || !canCancelPendingChange.value || !contractId
    || typeof version !== 'number' || !change?.changeId || !change.toPlanKey) return
  const confirmation = t('billing.manage.pendingCancellation.confirm', { plan: change.toPlanKey })
  if (!window.confirm([confirmation, t('payment.stripeOperation.before')].join('\n\n'))) return
  cancellationSubmitting.value = true
  const changeId = change.changeId
  if (planChangeHostedInvoice.value?.changeId === changeId) clearPlanChangeHostedInvoice()
  if (cancellationKey.value?.changeId !== changeId || cancellationKey.value.version !== version) {
    cancellationKey.value = { changeId, version, key: crypto.randomUUID() }
  }
  try {
    const key = cancellationKey.value.key
    await runStripeOperation(() => billingApi.cancelPendingPlanChange(contractId, changeId, version, key))
    acceptedCancellationChangeId.value = changeId
    cancellationKey.value = null
    if (await load() && cancellationStatus.value === 'PROCESSING') await pollCancellation()
  }
  catch (err) {
    handleApiError(err, 'billing.manage.pendingCancellation.failed')
    const error = err as { status?: number; statusCode?: number; response?: { status?: number } }
    if (error?.status === 409 || error?.statusCode === 409 || error?.response?.status === 409) cancellationKey.value = null
    // 競合を含む失敗時は最新状態を取得。応答喪失時の再送は同じ key を使う。
    await load()
  }
  finally {
    cancellationSubmitting.value = false
  }
}

/** 契約の CAS 期待値。欠落時は決め打ちせず undefined を保つ（解約と同じ流儀）。 */
const planChangeVersion = computed<number | undefined>(() => {
  const v = planChangeTarget.value?.version
  return typeof v === 'number' ? v : undefined
})

function clearPlanChangeHostedInvoice() {
  clearTimeout(planChangeHostedInvoiceTimer)
  planChangeHostedInvoiceTimer = undefined
  planChangeHostedInvoice.value = null
}

function openPlanChange(contract: BillingActiveContract) {
  planChangeDialogGeneration++
  clearPlanChangeHostedInvoice()
  resetPlanChangeApproval()
  planChangeTarget.value = contract
  planChangeTargetPlanKey.value = ''
  planChangePreview.value = null
  planChangePreviewError.value = null
  planChangeError.value = null
  planChangeId.value = null
  planChangeLatest.value = null
  planChangeDialogOpen.value = true
  void loadPlanChangeCandidates()
}

function closePlanChangeDialog() {
  planChangeDialogGeneration++
  planChangeDialogOpen.value = false
  clearPlanChangeHostedInvoice()
  resetPlanChangeApproval()
}

watch(() => [props.scopeKind, props.scopeId, props.canManage], closePlanChangeDialog, { flush: 'sync' })
onBeforeUnmount(closePlanChangeDialog)

/**
 * 変更先候補を組み立てる。ダイアログを開いた時だけ叩く。
 *
 * **候補の決定は BE の {@code changeablePlanKeys} に一本化する**（Codex 検分3巡目 P1 是正）。
 * 以前はカタログの {@code baseMonthlyPriceJpy} で「現行プランより上位か」を FE で推測していたが、
 * {@code baseMonthlyPriceJpy} は販売価格の正本ではない（実際の upgrade 判定は現行 revision の
 * {@code billing_price_band_versions.amount_including_tax} と現在の人数で行う・
 * 設計書 05_billing_center.md §5）。基準額が null・古い、あるいは TEAM/ORG のように人数 band で
 * 価格が変わる構成では、この推測は「有効な上位プランを隠す」か「必ず 409 になる候補を出す」
 * のどちらかを起こしうる。BE（{@code BillingCurrentBandResolver}・見積りと同じ band 解決）が
 * 確定した候補一覧だけを使い、カタログは表示名（{@code displayNameKey}）の解決にのみ使う。
 */
async function loadPlanChangeCandidates() {
  try {
    const changeableKeys = new Set(planChangeTarget.value?.changeablePlanKeys ?? [])
    if (changeableKeys.size === 0) {
      planChangePlans.value = []
      return
    }
    const res = await billingApi.getPlanCatalog()
    const plans = res.data.plans ?? []
    planChangePlans.value = plans
      .filter(p => typeof p.planKey === 'string' && changeableKeys.has(p.planKey))
      .map(p => ({ planKey: p.planKey as string, displayNameKey: p.displayNameKey }))
  }
  catch (err) {
    planChangePreviewError.value = t('billing.manage.planChange.catalogLoadFailed')
    handleApiError(err, 'billing.manage.planChange.catalog')
  }
}

/** 変更先が選ばれたら事前見積りを取り直す（AC-126: 確定前に必ず金額を見せるため）。 */
async function onPlanChangeTargetSelected(planKey: string) {
  resetPlanChangeApproval()
  planChangeTargetPlanKey.value = planKey
  planChangePreview.value = null
  planChangePreviewError.value = null
  planChangeError.value = null
  if (!planKey) return

  const contractId = planChangeTarget.value?.contractId
  if (!contractId) return
  const version = planChangeVersion.value
  if (version === undefined) {
    planChangePreviewError.value = t('billing.manage.planChange.versionUnavailable')
    return
  }

  try {
    const res = await billingApi.createPlanChangePreview(contractId, {
      toProductKind: 'PLAN',
      toProductKey: planKey,
      version,
    })
    const { previewId, kind, amountDueNow: money, effectiveAt, expiresAt } = res.data
    // 生成型では全フィールドが optional。確定前に金額・期限を必ず見せる仕様（AC-126/127）上、
    // 欠けたものを 0 や空文字で埋めて「見積れた」と偽装せず、見積り失敗として扱う。
    if (
      !previewId || !kind || !effectiveAt || !expiresAt
      || money?.amountIncludingTax == null || money?.amountExcludingTax == null || money?.taxAmount == null
      || typeof money.currency !== 'string' || money.currency.toUpperCase() !== 'JPY'
    ) {
      planChangePreviewError.value = t('billing.manage.planChange.previewFailed')
      handleApiError(
        new Error('billing plan change preview response missing required fields'),
        'billing.manage.planChange.preview',
      )
      return
    }
    planChangePreview.value = {
      previewId,
      kind,
      // 税込を主表示にする（AC-127）。税率は BE のベーシスポイントを率へ直すだけで金額計算はしない。
      amountDueNow: money.amountIncludingTax,
      currency: money.currency.toUpperCase(),
      taxSnapshot: {
        amountInclTax: money.amountIncludingTax,
        amountExclTax: money.amountExcludingTax,
        taxAmount: money.taxAmount,
        // 税率不明（null）の契約は 0% と決め打ちせず、率不明として 0 表示に倒す（AC-127 の範囲内の
        // 妥協点。金額自体は BE 値そのまま、計算するのは表示用の率だけ）。
        taxRate: (money.taxRateBasisPoints ?? 0) / 10000,
      },
      effectiveAt,
      expiresAt,
    }
  }
  catch (err) {
    planChangePreviewError.value = t('billing.manage.planChange.previewFailed')
    handleApiError(err, 'billing.manage.planChange.preview')
  }
}

/** 表示済みの見積りから、支払いを確定する本人確認を準備する。 */
async function preparePlanChangeApproval() {
  const contractId = planChangeTarget.value?.contractId
  const preview = planChangePreview.value
  if (!contractId || !preview || !planChangeDialogOpen.value
    || planChangeSubmitting.value || planChangeApproval.value) return
  if (planChangeAuthorized.value?.previewId === preview.previewId) {
    await executeApprovedPlanChange(planChangeAuthorized.value)
    return
  }

  planChangeSubmitting.value = true
  try {
    const { data } = await planChangeApprovalFlow.prepare<PlanChangeApprovalQuote>()
    if (!planChangeDialogOpen.value || contractId !== planChangeTarget.value?.contractId
      || preview.previewId !== planChangePreview.value?.previewId) return
    if (data.contractId !== contractId || data.previewId !== preview.previewId || !validPlanChangeTerms(data)
      || data.fromPlan !== planChangeTarget.value?.planKey || data.toPlan !== planChangeTargetPlanKey.value
      || !planChangeTermsMatchPreview(data, preview)) {
      planChangePreviewError.value = t('billing.manage.planChange.previewFailed')
      return
    }
    planChangePreviewError.value = null
    planChangeApproval.value = data
  }
  catch (err) {
    handleApiError(err, 'billing.manage.planChange.preview')
  }
  finally {
    planChangeSubmitting.value = false
  }
}

async function confirmPlanChangeApproval() {
  const resume = planChangeResume.value
  if (resume) {
    planChangeResume.value = null
    if (resume.contractId === planChangeTarget.value?.contractId && resume.changeId === pendingPaymentChangeId()) {
      await runPaymentAction(resume.transactionId)
    }
    return
  }
  const selection = planChangeApproval.value
  if (!selection) return
  planChangeApproval.value = null
  planChangeAuthorized.value = selection
  await executeApprovedPlanChange(selection)
}

/** 承認と同じ見積りについて、再送にも同じ試行のキーを使う。 */
async function executeApprovedPlanChange(approval: PlanChangeApprovalQuote) {
  const contractId = planChangeTarget.value?.contractId
  const preview = planChangePreview.value
  if (!contractId || !preview || approval.contractId !== contractId || approval.previewId !== preview.previewId
    || !planChangeTermsMatchPreview(approval, preview)) return
  const generation = planChangeDialogGeneration
  const version = planChangeVersion.value
  if (version === undefined) {
    planChangePreviewError.value = t('billing.manage.planChange.versionUnavailable')
    return
  }

  planChangeSubmitting.value = true
  planChangeError.value = null
  try {
    const res = await runStripeOperation(() => billingApi.executePlanChange(contractId, {
      previewId: preview.previewId,
      version,
      transactionId: approval.transactionId,
    }))
    if (generation !== planChangeDialogGeneration) return
    const { changeId, status, effectiveAt } = res.data
    // 生成型では changeId/status/effectiveAt がすべて optional。欠けたまま「受理できた」と
    // 偽装せず、明示的に失敗として扱う（対処療法禁止・根治治療の原則）。
    if (!changeId || !status || !effectiveAt) {
      planChangeError.value = 'PLAN_CHANGE_FAILED'
      handleApiError(
        new Error('billing plan change response missing changeId/status/effectiveAt'),
        'billing.manage.planChange.execute',
      )
      await refreshPlanChangeTarget()
      return
    }
    planChangeAuthorized.value = null
    planChangeId.value = changeId
    planChangeLatest.value = {
      changeId,
      status,
      effectiveAt,
      paymentActionRequired: status === 'REQUIRES_ACTION',
      toPlanKey: approval.toPlan,
      // 実行応答は期限を返さない（`POST …/changes` は changeId/status/effectiveAt のみ・AC-25）。
      // 分からないものを埋めず未設定のままにし、期限の誤表示を作らない
      // （生成型は `string | undefined` のため null ではなく undefined を保つ）。
      pendingUpdateExpiresAt: undefined,
    }
    await afterPlanChangeAccepted(status)
  }
  catch (err) {
    if (generation !== planChangeDialogGeneration) return
    if (parseApiError(err).code === 'PAYMENT_APPROVAL_001') planChangeAuthorized.value = null
    // 症状を隠さない: 失敗は明示し（AC-129）、再取得の完了まで確定ボタンを解除しない（AC-130）。
    planChangeError.value = 'PLAN_CHANGE_FAILED'
    handleApiError(err, 'billing.manage.planChange.execute')
    await refreshPlanChangeTarget()
  }
  finally {
    planChangeSubmitting.value = false
  }
}

/** 実行応答の status に応じて、3DS・確定待ちの追跡・失敗表示へ振り分ける。 */
async function afterPlanChangeAccepted(status: NonNullable<BillingContractChangeResponse['status']>) {
  if (status === 'REQUIRES_ACTION') {
    await runPaymentAction()
    return
  }
  if (status === 'FAILED' || status === 'CANCELLED') {
    planChangeError.value = 'PLAN_CHANGE_FAILED'
    await refreshPlanChangeTarget()
    return
  }
  if (status === 'APPLIED') {
    notification.success(t('billing.manage.planChange.appliedSuccess'))
    await refreshPlanChangeTarget()
    return
  }
  // PENDING_PAYMENT: 権利発行は webhook（invoice.paid）が確定させるので、状態が動くまで追う。
  await pollPlanChangeStatus()
}

function pendingPaymentChangeId() {
  return planChangeId.value ?? planChangePending.value?.changeId ?? null
}

async function recoverPlanChangePayment() {
  const contractId = planChangeTarget.value?.contractId
  const changeId = pendingPaymentChangeId()
  if (!contractId || !changeId || planChangeSubmitting.value || planChangePaymentActionRunning.value) return
  const generation = planChangeDialogGeneration
  planChangeSubmitting.value = true
  try {
    const { data } = await billingApi.recoverPlanChangePaymentAction(contractId, changeId)
    if (generation !== planChangeDialogGeneration || !planChangeDialogOpen.value || planChangeTarget.value?.contractId !== contractId
      || pendingPaymentChangeId() !== changeId) return
    await refreshPlanChangeTarget()
    const pending = planChangePending.value
    if (data === 'ACTION_REQUIRED' && generation === planChangeDialogGeneration && pending?.changeId === changeId
      && planChangeTarget.value?.contractId === contractId && planChangeDialogOpen.value
      && (pending.status === 'PENDING_PAYMENT' || pending.status === 'REQUIRES_ACTION')) {
      planChangeLatest.value = { ...pending, status: 'REQUIRES_ACTION', paymentActionRequired: true }
    }
  } catch (error) {
    handleApiError(error, 'billing.manage.planChange.paymentAction')
  } finally {
    planChangeSubmitting.value = false
  }
}

async function resumePlanChangePayment() {
  if (planChangeSubmitting.value || planChangeRefetching.value || planChangeResume.value
    || !planChangePending.value?.paymentActionRequired) return
  await runPaymentAction()
}

async function checkPlanChangeInvoiceStatus() {
  if (!planChangeHostedInvoiceUrl.value || planChangeRefetching.value) return
  await refreshPlanChangeTarget()
}

function openPlanChangeHostedInvoice(event: MouseEvent) {
  const invoice = planChangeHostedInvoice.value
  if (!planChangeHostedInvoiceUrl.value || !invoice || Date.now() >= invoice.expiresAt) {
    event.preventDefault()
    clearPlanChangeHostedInvoice()
  }
}

/** clientSecret は Stripe SDK に渡す一時変数としてだけ扱う（AC-55〜59）。 */
async function runPaymentAction(approvalId?: string) {
  const contractId = planChangeTarget.value?.contractId
  // AC-71: ページ再読込・別端末では `planChangeId`（このセッションで実行した時だけ入る ref）が
  // null なので、BE 投影の `pendingChange.changeId` から再開する。ここを ref だけに頼ると
  // 「支払いを再開する」が無言で何もしない no-op になる（Codex 再検分 P1）。
  const changeId = pendingPaymentChangeId()
  if (!contractId || !changeId || planChangePaymentActionRunning.value) return
  const generation = planChangeDialogGeneration
  const isCurrent = () => generation === planChangeDialogGeneration
    && planChangeDialogOpen.value && planChangeTarget.value?.contractId === contractId
    && planChangePending.value?.changeId === changeId && pendingPaymentChangeId() === changeId
    && !cancellationSubmitting.value && acceptedCancellationChangeId.value !== changeId
  if (!isCurrent()) return

  planChangePaymentActionRunning.value = true
  clearPlanChangeHostedInvoice()
  try {
    const res = await billingApi.getPlanChangePaymentAction(contractId, changeId, approvalId)
    if (!isCurrent()) return
    const paymentAction = res.data.paymentAction
    if (paymentAction?.type === 'hosted_invoice') {
      if (!paymentAction.hostedInvoiceUrl) throw new Error('billing plan change hosted invoice URL missing')
      let invoice: URL
      try {
        invoice = new URL(paymentAction.hostedInvoiceUrl)
      }
      catch {
        throw new Error('billing plan change hosted invoice URL invalid')
      }
      if (invoice.protocol !== 'https:' || invoice.hostname !== 'invoice.stripe.com'
        || invoice.port || invoice.username || invoice.password || !invoice.pathname.startsWith('/i/')
        || invoice.pathname.length <= '/i/'.length) {
        throw new Error('billing plan change hosted invoice URL invalid')
      }
      const expiresAt = Date.parse(paymentAction.expiresAt ?? '')
      const remaining = expiresAt - Date.now()
      if (!Number.isFinite(remaining) || remaining <= 0) throw new Error('billing plan change hosted invoice has expired')
      planChangeError.value = null
      planChangeHostedInvoice.value = { contractId, changeId, url: invoice.href, expiresAt }
      planChangeHostedInvoiceTimer = setTimeout(clearPlanChangeHostedInvoice, Math.min(remaining, 2_147_483_647))
      return
    }
    const clientSecret = paymentAction?.clientSecret
    if (!clientSecret) {
      // 生成型では paymentAction/clientSecret とも optional。欠けたまま Stripe SDK へ渡さず、
      // 明示的に失敗として扱う（symptom を隠さない）。
      planChangeError.value = 'PLAN_CHANGE_FAILED'
      handleApiError(
        new Error('billing plan change payment-action response missing clientSecret'),
        'billing.manage.planChange.paymentAction',
      )
      await refreshPlanChangeTarget()
      return
    }
    const result = await confirmPaymentAction({
      clientSecret,
      // リダイレクト型 3DS の戻り先（BE の `GET /billing/payment-action/return`・E3'）。
      returnUrl: `${window.location.origin}/billing/payment-action/return`,
    })
    if (!isCurrent()) return
    if (result.status === 'error') {
      planChangeError.value = 'PLAN_CHANGE_FAILED'
      notification.error(result.message)
      await refreshPlanChangeTarget()
      return
    }
    // リダイレクトを伴わない 3DS（AC-72）はここへ戻ってくる。確定は webhook が行うため状態を追う。
    await pollPlanChangeStatus()
  }
  catch (err) {
    if (!isCurrent()) return
    if (parseApiError(err).code === 'PAYMENT_APPROVAL_001') {
      try {
        const { data } = await planChangeResumeFlow.prepare<PlanChangeResumeQuote>()
        if (!isCurrent()) return
        const targetPlan = planChangePending.value?.toPlanKey
        const preview = planChangeId.value === changeId ? planChangePreview.value : null
        if (data.contractId !== contractId || data.changeId !== changeId || !validPlanChangeTerms(data)
          || data.fromPlan !== planChangeTarget.value?.planKey || (targetPlan && data.toPlan !== targetPlan)
          || (preview && !planChangeTermsMatchPreview(data, preview))) {
          throw new Error('billing plan change resume response did not match the pending change')
        }
        planChangeResume.value = data
        return
      }
      catch (resumeError) {
        if (!isCurrent()) return
        handleApiError(resumeError, 'billing.manage.planChange.paymentAction')
        await refreshPlanChangeTarget()
        return
      }
    }
    planChangeError.value = 'PLAN_CHANGE_FAILED'
    handleApiError(err, 'billing.manage.planChange.paymentAction')
    await refreshPlanChangeTarget()
  }
  finally {
    planChangePaymentActionRunning.value = false
  }
}

/**
 * 確定（webhook 由来）を待つ（AC-135）。
 *
 * 間隔・回数上限は `usePlanChangePolling` が持つ。契約サマリの再取得だけを行い、
 * Stripe を叩く `payment-action` はここでは呼ばない（AC-147）。
 */
async function pollPlanChangeStatus() {
  await planChangePolling.start(async () => {
    // 修繕2巡目 P2-3: 再取得が失敗した周は「状態が分かった」と見なさない。暫定状態
    // （planChangeLatest）を保ったまま次の周で取り直す。ここで done を返すと、古い投影に
    // pendingChange が無いせいで完了扱いになり、以降の監視が止まる。
    const refreshed = await refreshPlanChangeTarget()
    if (!refreshed) return { done: false }
    const status = planChangeTarget.value?.pendingChange?.status
    if (!status || status === 'APPLIED' || status === 'FAILED' || status === 'CANCELLED') {
      if (status === 'FAILED' || status === 'CANCELLED') planChangeError.value = 'PLAN_CHANGE_FAILED'
      return { done: true }
    }
    return { done: false }
  })
}

/**
 * 契約情報を取り直し、ダイアログの投影（pendingChange・version）も最新化する（AC-130）。
 * **再取得に成功したかを返す**（修繕2巡目 P2-3。失敗を成功と取り違えないため）。
 */
async function refreshPlanChangeTarget(): Promise<boolean> {
  const generation = planChangeDialogGeneration
  planChangeRefetching.value = true
  try {
    const ok = await load()
    if (generation !== planChangeDialogGeneration) return false
    // 失敗した再取得の結果（＝古いままの投影）で暫定状態を上書きしない。
    if (!ok) return false
    const id = planChangeTarget.value?.contractId
    if (!id) return true
    const updated: BillingActiveContractWithVersion | null =
      (activePlan.value?.contractId === id ? activePlan.value : null)
      ?? activeAddons.value.find(a => a.contractId === id)
      ?? null
    planChangeTarget.value = updated
    // 再取得できた時点で BE 投影が真であり、自前の暫定 status は捨てる。
    planChangeLatest.value = null
    if (!planChangeHostedInvoiceUrl.value) clearPlanChangeHostedInvoice()
    if (!updated) planChangeDialogOpen.value = false
    return true
  }
  finally {
    planChangeRefetching.value = false
  }
}

onMounted(async () => {
  if (await load() && cancellationStatus.value === 'PROCESSING') await pollCancellation()
})

defineExpose({ load })
</script>

<template>
  <div class="space-y-6">
    <PageLoading v-if="loading" />
    <ScopeNotFound
      v-else-if="loadFailure && isScopeNotFound(loadFailure.error)"
      data-testid="billing-summary-error"
    />
    <DashboardErrorState
      v-else-if="loadFailure"
      :error="loadFailure.error"
      testid="billing-summary-error"
      @retry="load"
    />

    <template v-else>
      <BillingPriceReconcileTodo v-if="scopeKind === 'TEAM' || scopeKind === 'ORG'" :key="`${scopeKind}-${scopeId}`" :scope-kind="scopeKind" :scope-id="scopeId" @authorized="priceChangeAuthorized = $event" />

      <!-- 契約中のプラン -->
      <SectionCard :title="t('billing.manage.activeContract')">
        <div v-if="activePlan" class="flex flex-wrap items-center justify-between gap-3">
          <div>
            <div class="flex items-center gap-2">
              <span class="text-lg font-semibold">{{ activePlan.planKey }}</span>
              <Tag :value="sourceBadgeLabel('PLAN')" severity="info" />
              <Tag v-if="activePlan.priceJpySnapshot == null" :value="t('billing.manage.sourceBadge.betaGrant')" severity="success" />
            </div>
            <p class="mt-1 text-xs text-surface-500">
              {{ t('billing.manage.contractedAt', { date: formatDate(activePlan.contractedAt) }) }}
            </p>
            <!-- AC-104/105: 支払い待ちであることは操作を試みる前から見える -->
            <p
              v-if="activePlanPendingChange"
              data-testid="billing-plan-change-pending-notice"
              role="status"
              class="mt-1 text-xs text-orange-600"
            >
              {{ t('billing.manage.planChange.pendingPaymentNotice') }}
              <!-- 期限は pending_update の失効時刻だけを根拠にする。effectiveAt（＝変更行を作った
                   時刻）を期限として出すと「現在時刻までに払え」と読ませる誤表示になる（P2-1）。 -->
              <template v-if="activePlanPendingChange.pendingUpdateExpiresAt">
                {{ t('billing.manage.planChange.expiresAtNotice', { date: formatDate(activePlanPendingChange.pendingUpdateExpiresAt) }) }}
              </template>
              <template v-else>
                {{ t('billing.manage.planChange.expiresAtUnknownNotice') }}
              </template>
            </p>
          </div>
          <div v-if="activePlanPendingChange?.toPlanKey" class="text-sm" data-testid="pending-change-target">
            {{ t('billing.manage.pendingCancellation.target', { plan: activePlanPendingChange.toPlanKey }) }}
          </div>
          <Button
            v-if="canCancelPendingChange"
            :label="t('billing.manage.pendingCancellation.action')"
            :disabled="cancellationSubmitting"
            severity="secondary"
            outlined
            size="small"
            data-testid="cancel-pending-change"
            @click="cancelPendingChange"
          />
          <div v-if="canManagePriceChange" class="flex items-center gap-2">
            <Button
              :label="t('billing.manage.planChange.title')"
              severity="secondary"
              outlined
              size="small"
              data-testid="billing-change-plan"
              @click="openPlanChange(activePlan)"
            />
            <Button
              v-if="canManage"
              :label="t('billing.manage.cancelCta')"
              severity="danger"
              outlined
              size="small"
              data-testid="billing-cancel-plan"
              @click="openCancel(activePlan)"
            />
          </div>
          <BillingContractPaymentMethod
            v-if="canManage && scopeKind !== 'USER' && portalScopeId && activePlan.contractId && (activePlan.priceJpySnapshot ?? 0) > 0"
            :key="activePlan.contractId"
            :contract-id="activePlan.contractId"
            :scope-kind="scopeKind"
            :scope-id="portalScopeId"
            class="basis-full"
          />
        </div>
        <p v-else class="text-sm text-surface-500">
          {{ t('billing.manage.noContract') }}
        </p>
        <p v-if="cancellationStatus" role="status" data-testid="pending-cancellation-status" class="mt-3 text-sm">
          {{ t(`billing.manage.pendingCancellation.status.${cancellationStatus}`) }}
        </p>
        <p v-if="!canManage && !activePlan?.pendingChange?.canCancelPendingChange" class="mt-3 text-xs text-surface-400">
          {{ t('billing.manage.adminOnlyNotice') }}
        </p>
      </SectionCard>

      <!-- アドオン -->
      <SectionCard :title="t('billing.manage.addons')">
        <p v-if="activeAddons.length === 0" class="text-sm text-surface-500">
          {{ t('billing.manage.noAddons') }}
        </p>
        <ul v-else class="divide-y divide-surface-200 dark:divide-surface-700">
          <li v-for="addon in activeAddons" :key="addon.contractId" class="flex flex-wrap items-center justify-between gap-3 py-2.5">
            <div class="flex items-center gap-2">
              <span class="text-sm font-medium">{{ addon.featureKey }}</span>
              <Tag :value="sourceBadgeLabel('ADDON')" severity="secondary" />
            </div>
            <Button
              v-if="canManage"
              :label="t('billing.manage.cancelCta')"
              severity="danger"
              outlined
              size="small"
              @click="openCancel(addon)"
            />
            <BillingContractPaymentMethod
              v-if="canManage && scopeKind !== 'USER' && portalScopeId && addon.contractId && (addon.priceJpySnapshot ?? 0) > 0"
              :contract-id="addon.contractId"
              :scope-kind="scopeKind"
              :scope-id="portalScopeId"
              class="basis-full"
            />
          </li>
        </ul>
      </SectionCard>

      <!-- 利用できる機能 -->
      <SectionCard :title="t('billing.manage.entitledFeatures')">
        <ul v-if="entitledFeatures.length > 0" class="space-y-1.5">
          <li v-for="f in entitledFeatures" :key="f.featureKey" class="flex flex-wrap items-center justify-between gap-2 text-sm">
            <span class="flex items-center gap-2">
              <i class="pi pi-check text-primary" />
              {{ t(`billing.features.${(f.featureKey ?? '').replace(/\./g, '_')}.name`, f.featureKey ?? '') }}
            </span>
            <span class="flex items-center gap-2">
              <Tag :value="sourceBadgeLabel(f.sourceKind)" severity="secondary" class="text-xs" />
              <span class="text-xs text-surface-400">
                {{ f.validUntil ? t('billing.manage.validUntil', { date: formatDate(f.validUntil) }) : t('billing.manage.noExpiry') }}
              </span>
            </span>
          </li>
        </ul>
        <p v-else class="text-sm text-surface-500">
          {{ t('billing.manage.noEntitledFeatures') }}
        </p>
      </SectionCard>

      <BillingPayerHandoverAcceptance
        v-if="canManage && scopeKind !== 'USER' && portalScopeId && handoverRequestId"
        :scope-kind="scopeKind" :scope-id="portalScopeId" :request-id="handoverRequestId"
      />
      <SectionCard v-if="canManage && portalScopeId" :title="t('billing.manage.portal.title')">
        <p class="text-sm">{{ t('billing.manage.portal.description') }}</p>
        <Button :label="t('billing.manage.portal.action')" :disabled="portalBusy" data-testid="billing-open-portal" @click="preparePortal" />
      </SectionCard>

      <div class="text-right">
        <NuxtLink :to="plansLinkTo" class="inline-flex min-h-11 min-w-11 items-center gap-1 text-sm text-primary hover:underline">
          {{ t('billing.manage.viewPlansCta') }} <i class="pi pi-arrow-right text-xs" />
        </NuxtLink>
      </div>
    </template>

    <PurchaseReauthDialog
      stripe-notice
      :open="portalPrepared !== null" :organization="`${scopeKind}: ${portalScopeId}`"
      :item="t('billing.manage.portal.description')" :passkey-available="portalPasskeyAvailable" :email-available="true"
      :authenticate-passkey="portalPasskey" :send-email-code="portalEmailSend" :authenticate-email="portalEmailVerify"
      @cancel="cancelPortal" @authenticated="openPortal"
    />

    <PurchaseReauthDialog
      stripe-notice
      v-if="resumePrepared"
      :open="true"
      :organization="`${scopeKind}: ${scopeId}`"
      :item="reservationTarget?.planKey || reservationTarget?.featureKey || resumePrepared.contractId"
      :amount="resumeMoney(resumePrepared.quote.amountDue, resumePrepared.quote.currency)"
      :payment-method="`${resumePrepared.quote.cardBrand} •••• ${resumePrepared.quote.cardLast4}`"
      :passkey-available="resumeFlow.passkeyAvailable.value" :email-available="true"
      :authenticate-passkey="() => resumeFlow.passkey(resumePrepared!.transactionId)"
      :send-email-code="() => resumeFlow.sendEmail(resumePrepared!.transactionId)"
      :authenticate-email="code => resumeFlow.verifyEmail(resumePrepared!.transactionId, code)"
      @cancel="clearResumeApproval" @authenticated="confirmResumeApproval"
    >
      <p>{{ t('billing.manage.resumePaymentNotice') }}</p>
      <p>{{ t('payment.membership.subscription.nextBilling') }}: {{ formatDate(reservationTarget?.currentPeriodEnd) }}</p>
      <p>{{ t('billing.manage.planChange.amountExclTax') }}: {{ resumeMoney(resumePrepared.quote.amountExcludingTax, resumePrepared.quote.currency) }}</p>
      <p>{{ t('billing.manage.planChange.taxAmount') }}: {{ resumeMoney(resumePrepared.quote.taxAmount, resumePrepared.quote.currency) }}</p>
      <ul>
        <li v-for="(line, index) in resumePrepared.quote.lines" :key="index">
          {{ line.description || (reservationTarget?.planKey ?? '') }}: {{ resumeMoney(line.amount, line.currency) }}
          <span v-if="line.periodStart && line.periodEnd">{{ formatDate(new Date(line.periodStart * 1000).toISOString()) }} – {{ formatDate(new Date(line.periodEnd * 1000).toISOString()) }}</span>
        </li>
      </ul>
    </PurchaseReauthDialog>

    <!-- 解約確認・撤回ダイアログ（Billing Center PR6a・一画面一確認。AC-58/59/62/63/64） -->
    <BillingCancelReservationDialog
      v-if="reservationTarget"
      :open="reservationVisible"
      :contract-id="reservationTarget.contractId ?? ''"
      :contract-status="reservationTarget.status ?? 'ACTIVE'"
      :version="reservationVersion ?? 0"
      :current-period-end="reservationTarget.currentPeriodEnd ?? ''"
      :cancel="reservationCancelInfo"
      :can-cancel="reservationTarget.canCancel ?? false"
      :stripe-notice="(reservationTarget.priceJpySnapshot ?? 0) > 0"
      :can-resume="reservationTarget.canResume ?? false"
      :on-confirm="confirmCancelReservation"
      :on-resume="confirmResumeReservation"
      :on-refetch="refreshCancelReservationTarget"
      @cancel="closeCancelReservationDialog"
      @update:open="closeCancelReservationDialog"
    />

    <PurchaseReauthDialog
      stripe-notice
      v-if="displayedPlanChangeApproval"
      :open="true"
      :item="t('billing.manage.contractPaymentMethod.contract', { product: displayedPlanChangeApproval.fromPlan, id: displayedPlanChangeApproval.contractId })"
      :amount="planChangeAmount(displayedPlanChangeApproval.amount, displayedPlanChangeApproval.currency)"
      :passkey-available="displayedPlanChangeFlow.passkeyAvailable.value"
      :email-available="true"
      :authenticate-passkey="() => displayedPlanChangeFlow.passkey(displayedPlanChangeApproval!.transactionId)"
      :send-email-code="() => displayedPlanChangeFlow.sendEmail(displayedPlanChangeApproval!.transactionId)"
      :authenticate-email="(code) => displayedPlanChangeFlow.verifyEmail(displayedPlanChangeApproval!.transactionId, code)"
      @cancel="dismissPlanChangeApproval"
      @authenticated="confirmPlanChangeApproval"
    >
      <p>{{ t('billing.manage.planChange.targetPlanLabel') }} {{ displayedPlanChangeApproval.toPlan }}</p>
      <section v-for="group in planChangeApprovalBreakdown" :key="group.key" class="mt-3 text-sm">
        <h3 class="font-medium">{{ group.label }}</h3>
        <p v-if="group.key === 'next'">
          {{ formatDate(displayedPlanChangeApproval.nextAt) }} · {{ planChangeAmount(displayedPlanChangeApproval.nextAmount, displayedPlanChangeApproval.currency) }}
        </p>
        <ul v-if="group.lines.length" class="grid gap-2">
          <li v-for="(line, index) in group.lines" :key="index">
            <div class="flex justify-between gap-4">
              <span>{{ line.description || displayedPlanChangeApproval.toPlan }}</span>
              <span>{{ planChangeAmount(line.amount, line.currency) }}</span>
            </div>
            <div v-if="line.periodStart && line.periodEnd" class="text-surface-500">
              {{ formatDate(new Date(line.periodStart * 1000).toISOString()) }} – {{ formatDate(new Date(line.periodEnd * 1000).toISOString()) }}
            </div>
          </li>
        </ul>
      </section>
    </PurchaseReauthDialog>

    <!-- プラン変更確認ダイアログ（Billing Center PR6b-1・AC-125〜132） -->
    <BillingPlanChangeDialog
      v-if="planChangeTarget"
      :open="planChangeDialogOpen"
      :preview="planChangePreview"
      :current-plan-key="planChangeTarget.planKey ?? ''"
      :target-plan-key="planChangeTargetPlanKey"
      :plans="planChangePlans"
      :pending-change="planChangePending"
      :preview-error="planChangePreviewError"
      :change-error="planChangeError"
      :submitting="planChangeSubmitting || planChangePaymentActionRunning"
      :refetching="planChangeRefetching"
      :on-confirm="preparePlanChangeApproval"
      :on-resume-payment-action="resumePlanChangePayment"
      :on-recover-payment-action="recoverPlanChangePayment"
      :hosted-invoice-url="planChangeHostedInvoiceUrl"
      :on-open-hosted-invoice="openPlanChangeHostedInvoice"
      :on-check-hosted-invoice-status="checkPlanChangeInvoiceStatus"
      @update:target-plan-key="onPlanChangeTargetSelected"
      @cancel="closePlanChangeDialog"
      @update:open="closePlanChangeDialog"
    />
  </div>
</template>
