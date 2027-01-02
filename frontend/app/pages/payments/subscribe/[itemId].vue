<script setup lang="ts">
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'
import type { SwitchableChild } from '~/types/guardianship'
import type { MembershipApprovalPreview, SubscribeRequest } from '~/types/membershipSubscription'
import type { PaymentItemResponse } from '~/types/payment'
import { formatLocalDateOnly } from '~/utils/localDate'
import { isEndingAtPeriodEndError } from '~/utils/membershipSubscriptionErrors'

/**
 * F08.9 P5/P6 継続課金・期別課金 加入ページ（専用ページ方式・殿裁定 / 設計書 04 §2）。
 *
 * フロー（多段）:
 *   ①受益者選択（既定=自分／後見下の子は switchable-children から）
 *     ↳ TERM 型の場合は有効期間を表示する（P6 対応）
 *   ②カード入力（StripePaymentForm: SetupIntent を confirmSetup）
 *   ③確認・実行（confirmPaymentMethod で attach → subscribe）
 *   ④完了（subscriptions 一覧への導線）
 *
 * TERM 型（P6）:
 *   type=TERM の項目は期別課金（有効期限つき単発）。有効期間（termStartsOn〜termEndsOn）を
 *   受益者選択ステップに表示する。決済フローはカード/継続と同様（checkout エンドポイントを使用）。
 *
 * 3DS 復帰（同一ページで完結）:
 *   3DS が必要なカードは confirmSetup がブラウザを returnUrl へ遷移させる。
 *   returnUrl には beneficiaryUserId のみを載せ、clientSecret は URL/storage に置かない。
 *   Stripe が付与する setup_intent_client_secret を onMounted で検出して続行する。
 *
 * セキュリティ:
 *   - clientSecret は ref 上のみ保持し、URL/localStorage/sessionStorage に保存しない。
 *   - 復帰後はクエリを router.replace で即座に除去する。
 */
definePageMeta({ middleware: 'auth' })

const { run: runStripeOperation } = useStripeOperationNotice()
const { t, locale } = useI18n()
const { formatDate } = useDatetime()
const route = useRoute()
const router = useRouter()
const authStore = useAuthStore()
const subscriptionApi = useMembershipSubscriptionApi()
const guardianshipApi = useGuardianshipApi()
const paymentApi = usePaymentApi()
const { retrieveSetupIntent } = useStripeSetup()
const cardApproval = usePaymentApprovalChallenges('/api/v1/me/payment-methods/setup-intent/approvals', () => ({}))
const cardApprovalId = ref<string | null>(null)
const activeSetupIntentId = ref<string | null>(null)
const subscriptionQuote = ref<MembershipApprovalPreview | null>(null)
const pendingSubscription = ref<SubscribeRequest | null>(null)
const approvedSubscriptionId = ref<string | null>(null)
const subscriptionApproval = usePaymentApprovalChallenges(
  () => `/api/v1/payment-items/${itemId.value}/subscribe/approvals`,
  () => ({
    beneficiaryUserId: pendingSubscription.value?.beneficiaryUserId,
    billingAnchorDay: pendingSubscription.value?.billingAnchorDay,
  }),
  'transactionId',
)

// ── 支払い項目情報（TERM 型の有効期間表示に使用） ────────────────
const paymentItem = ref<PaymentItemResponse | null>(null)

/** 項目が TERM 型か。null（未取得）の場合は false を返す。 */
const isTermType = computed(() => paymentItem.value?.meta.type === 'TERM')

/** TERM 有効期間開始日（ロケールに合わせてフォーマット）。 */
const termStartsOnFormatted = computed<string | null>(() => {
  const d = paymentItem.value?.term?.termStartsOn
  if (!d) return null
  return formatLocalDateOnly(d, locale.value)
})

/** TERM 有効期間終了日（ロケールに合わせてフォーマット）。 */
const termEndsOnFormatted = computed<string | null>(() => {
  const d = paymentItem.value?.term?.termEndsOn
  if (!d) return null
  return formatLocalDateOnly(d, locale.value)
})

/** 項目取得中フラグ。取得が終わるまで受益者選択・子一覧取得を始めない。 */
const itemLoading = ref(false)
/**
 * 加入フローを止めるか（項目を取得できない）。
 * BE は受益者スコープ所属を fail-closed で検証し、非適格・不在はどちらも 404 PAYMENT_001 で応答する
 * （保護者が所属の子のために開く場合は取得できる）。したがって GET が 404/403 なら加入対象外として停止する。
 * ただし GET 可否と購入可否は完全には一致しない: BE の GET は SYSTEM_ADMIN・スコープ ADMIN も通すが、
 * 非所属の管理者は購入時に 404 になる。その場合は subscribe 応答の PAYMENT_001 を
 * itemUnavailable で表示する（mapSubscribeError）。
 */
const itemBlocked = ref(false)
/** 停止理由が一時失敗（5xx・通信断）で、再試行すれば進める可能性があるか。 */
const itemRetryable = ref(false)
/** 期末解約予約中の契約があるため止めている状態（受益者を選び直せる）。 */
const endingBlocked = ref(false)

/** ofetch 由来のエラーから HTTP ステータスを取り出す。 */
function errorStatus(err: unknown): number | undefined {
  const e = err as { statusCode?: number, status?: number, response?: { status?: number } } | null
  return e?.response?.status ?? e?.statusCode ?? e?.status
}

/** BE 共通エラー形（data.error.code）からエラーコードを取り出す。 */
function errorCode(err: unknown): string | undefined {
  return (err as { data?: { error?: { code?: string } } } | null)?.data?.error?.code
}

/**
 * 支払い項目を取得する（TERM 型の有効期間表示と、加入資格の確認を兼ねる）。
 * Issue #2657 で BE エンドポイント（GET /api/v1/payment-items/{itemId}）を実装済み。
 * 取得できない場合は加入フローを止める（成功時のみ true を返す）:
 *   - 404（PAYMENT_001）/ 403: 加入対象外 → itemUnavailable を表示
 *   - それ以外（5xx・通信断など）: 握りつぶさず genericError を表示（再読み込みで再試行できる）
 */
async function loadPaymentItem(): Promise<boolean> {
  if (itemId.value === null) return false
  itemLoading.value = true
  try {
    const res = await paymentApi.getPaymentItemById(itemId.value)
    paymentItem.value = res.data
    return true
  } catch (err) {
    itemBlocked.value = true
    const status = errorStatus(err)
    if (status === 404 || status === 403) {
      pageError.value = t('payment.membership.subscribe.itemUnavailable')
    } else {
      console.warn('[subscribe] 支払い項目の取得に失敗したため加入フローを停止', { itemId: itemId.value, status, err })
      pageError.value = t('payment.membership.subscribe.genericError')
      itemRetryable.value = true
    }
    return false
  } finally {
    itemLoading.value = false
  }
}

/** 会費項目 ID（数値）。不正な場合は後続フローを止めてエラー表示する。 */
const itemId = computed(() => {
  const raw = route.params.itemId
  const id = Number(Array.isArray(raw) ? raw[0] : raw)
  return Number.isFinite(id) && id > 0 ? id : null
})

/** ステップ識別子。 */
type Step = 'beneficiary' | 'card' | 'confirm' | 'done'
const commerceModalVisible = ref(false)
const step = ref<Step>('beneficiary')

// ── 受益者選択 ─────────────────────────────────────────────
/** 自分自身を表す受益者選択肢の番兵値。 */
const SELF_VALUE = 'self'
const beneficiaryChoice = ref<string>(SELF_VALUE)
const switchableChildren = ref<SwitchableChild[]>([])
const childrenLoading = ref(false)

/** 選択された受益者ユーザー ID（自分 or 後見下の子）。 */
const beneficiaryUserId = computed<number | null>(() => {
  if (beneficiaryChoice.value === SELF_VALUE) {
    return authStore.user?.id ?? null
  }
  const id = Number(beneficiaryChoice.value)
  return Number.isFinite(id) ? id : null
})

// ── Stripe フロー状態 ──────────────────────────────────────
const clientSecret = ref<string | null>(null)
/** confirm→subscribe の二重送信防止フラグ（finalizeSubscription が管理）。 */
const processing = ref(false)
/** 3DS 復帰時の SetupIntent 取得中フラグ（processing と分離し二重送信ガードと衝突させない）。 */
const retrieving = ref(false)
const pageError = ref<string | null>(null)

/** StripePaymentForm の 3DS リダイレクト復帰先 URL（secret は載せない・ID のみ）。 */
const returnUrl = computed(() => {
  if (typeof window === 'undefined' || itemId.value === null) return ''
  const url = new URL(`/payments/subscribe/${itemId.value}`, window.location.origin)
  if (beneficiaryUserId.value !== null) {
    url.searchParams.set('beneficiaryUserId', String(beneficiaryUserId.value))
  }
  return url.toString()
})

/**
 * 受益者・項目が同じで期末解約予約中の契約を契約一覧から探す。取得失敗は null（BE の 409 が最後の砦）。
 * 期末日はエラー応答に構造化して載らないため、ここ（一覧の validUntil）から取る。
 */
async function findEndingContract(): Promise<{ validUntil: string | null } | null> {
  try {
    const res = await subscriptionApi.listMySubscriptions()
    const found = res.data.find(
      (s) =>
        s.paymentItemId === itemId.value
        && s.beneficiaryUserId === beneficiaryUserId.value
        && s.cancelAtPeriodEnd === true
        // 期末を過ぎた CANCELLED にも cancelAtPeriodEnd=true が残るため、有効な契約（BE の ACTIVE_LIKE）だけを対象にする。
        && (s.status === 'PENDING' || s.status === 'ACTIVE' || s.status === 'PAST_DUE'),
    )
    return found ? { validUntil: found.validUntil } : null
  } catch (listErr) {
    console.warn('[subscribe] 契約一覧の取得に失敗したため事前検知をスキップ', listErr)
    return null
  }
}

/** 期末解約予約中の案内文言（期末日が取れなければ日付なし）。 */
function endingMessage(validUntil: string | null | undefined): string {
  const date = formatDate(validUntil)
  return date
    ? t('payment.membership.subscribe.errorEndingAtPeriodEnd', { date })
    : t('payment.membership.subscribe.errorEndingAtPeriodEndNoDate')
}

/** 期末解約予約中のため加入できない状態にし、契約一覧への導線のみ出す。 */
function blockForEnding(message: string) {
  endingBlocked.value = true
  clientSecret.value = null
  pageError.value = message
  itemBlocked.value = true
  itemRetryable.value = false
}

async function endingAtPeriodEndMessage(): Promise<string> {
  const found = await findEndingContract()
  return endingMessage(found?.validUntil)
}

/**
 * BE の継続課金 409 エラーコードをユーザー向け文言にマップする。
 * 未知コードは genericError にフォールバックする（症状を隠さず一般文言で表示）。
 */
function mapSubscribeError(err: unknown): string {
  const code = errorCode(err)
  switch (code) {
    case 'PAYMENT_001':
      return t('payment.membership.subscribe.itemUnavailable')
    case 'MEMBERSHIP_BILLING_001':
      return t('payment.membership.subscribe.errorPayerNotAuthorized')
    case 'MEMBERSHIP_BILLING_019':
      return t('payment.membership.subscribe.errorNotRecurring')
    case 'MEMBERSHIP_BILLING_020':
      return t('payment.membership.subscribe.errorPmNotSaved')
    case 'MEMBERSHIP_BILLING_021':
      return t('payment.membership.subscribe.errorAlreadyExists')
    default:
      return t('payment.membership.subscribe.genericError')
  }
}

/** crypto.randomUUID があれば使い、無い環境はフォールバックで冪等キーを生成する。 */
function newIdempotencyKey(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  const rnd = () => Math.floor(Math.random() * 0xffff).toString(16).padStart(4, '0')
  return `${rnd()}${rnd()}-${rnd()}-4${rnd().slice(1)}-${((Math.random() * 0x4) | 0x8).toString(16)}${rnd().slice(1)}-${rnd()}${rnd()}${rnd()}`
}

/** 後見下の切替可能な子を取得し、受益者の選択肢に加える。 */
async function loadSwitchableChildren() {
  childrenLoading.value = true
  try {
    const res = await guardianshipApi.listSwitchableChildren()
    switchableChildren.value = res.data.children.filter((c) => c.switchAllowed)
  } catch {
    // 子一覧の取得失敗は致命的ではない（自分への加入は継続可能）。選択肢を空にするのみ。
    switchableChildren.value = []
  } finally {
    childrenLoading.value = false
  }
}

/**
 * SetupIntent を作成し clientSecret を取得してカード入力ステップへ進む。
 * 受益者未確定（自分の ID も取れない）の場合は明示エラーにする（症状を隠さない）。
 */
async function startCardStep() {
  if (processing.value || cardApprovalId.value) return
  if (itemId.value === null) {
    pageError.value = t('payment.membership.subscribe.invalidItem')
    return
  }
  if (beneficiaryUserId.value === null) {
    pageError.value = t('payment.membership.subscribe.beneficiaryRequired')
    return
  }
  processing.value = true
  pageError.value = null
  try {
    // カード入力・SetupIntent 作成の前に、期末解約予約中の契約を検知する（ALC-5）。
    const ending = await findEndingContract()
    if (ending) {
      blockForEnding(endingMessage(ending.validUntil))
      return
    }
    cardApprovalId.value = (await cardApproval.prepare<{ approvalId: string }>()).data.approvalId
  } catch {
    pageError.value = t('payment.membership.subscribe.genericError')
  } finally {
    processing.value = false
  }
}

async function completeCardApproval() {
  const id = cardApprovalId.value
  if (!id || processing.value) return
  processing.value = true
  try {
    const { data } = await runStripeOperation(() => subscriptionApi.createSetupIntent(id))
    if (!data.clientSecret || !data.setupIntentId) {
      pageError.value = t('payment.membership.subscribe.genericError')
      return
    }
    activeSetupIntentId.value = data.setupIntentId
    clientSecret.value = data.clientSecret
    step.value = 'card'
  } catch {
    pageError.value = t('payment.membership.subscribe.genericError')
  } finally {
    cardApprovalId.value = null
    processing.value = false
  }
}

/** Stripeで確認済みのカードを保存してから、サーバーの加入内容を確認する。 */
async function finalizeSubscription(setupIntentId: string) {
  if (processing.value || itemId.value === null || beneficiaryUserId.value === null) return
  processing.value = true
  pageError.value = null
  step.value = 'confirm'
  try {
    const beneficiary = beneficiaryUserId.value
    await runStripeOperation(() => subscriptionApi.confirmPaymentMethod({ setupIntentId }))
    pendingSubscription.value = { beneficiaryUserId: beneficiary, idempotencyKey: newIdempotencyKey() }
    await prepareSubscriptionApproval()
  } catch (err) {
    pageError.value = mapSubscribeError(err)
    if (!pendingSubscription.value) restartCardStep()
  } finally {
    processing.value = false
  }
}

async function prepareSubscriptionApproval() {
  if (!pendingSubscription.value) return
  subscriptionQuote.value = (await subscriptionApproval.prepare<MembershipApprovalPreview>()).data
}

async function confirmSubscriptionApproval() {
  const quote = subscriptionQuote.value
  if (!quote) return
  approvedSubscriptionId.value = quote.transactionId
  subscriptionQuote.value = null
  await executeSubscription()
}

async function executeSubscription() {
  const pending = pendingSubscription.value
  const id = approvedSubscriptionId.value
  const targetItemId = itemId.value
  if (!pending || !id || targetItemId === null || processing.value) return
  processing.value = true
  pageError.value = null
  try {
    await runStripeOperation(() => subscriptionApi.subscribe(targetItemId, { ...pending, transactionId: id }))
    approvedSubscriptionId.value = null
    pendingSubscription.value = null
    step.value = 'done'
  } catch (err) {
    if (isEndingAtPeriodEndError(err)) {
      blockForEnding(await endingAtPeriodEndMessage())
      return
    }
    if (errorCode(err) === 'PAYMENT_APPROVAL_001') approvedSubscriptionId.value = null
    pageError.value = mapSubscribeError(err)
  } finally {
    processing.value = false
  }
}

async function retrySubscription() {
  if (approvedSubscriptionId.value) {
    await executeSubscription()
    return
  }
  if (processing.value) return
  processing.value = true
  pageError.value = null
  try {
    await prepareSubscriptionApproval()
  } catch (err) {
    pageError.value = mapSubscribeError(err)
  } finally {
    processing.value = false
  }
}

/** 再試行では、もう一度カード登録の本人確認から始める。 */
function restartCardStep() {
  clientSecret.value = null
  activeSetupIntentId.value = null
  cardApprovalId.value = null
  step.value = 'beneficiary'
}

// ── StripePaymentForm のイベント ──────────────────────────
function onCardSuccess() {
  const setupIntentId = activeSetupIntentId.value
  if (setupIntentId) void finalizeSubscription(setupIntentId)
}

/** カードフォームのエラー（読み込み失敗・決済拒否）はそのまま表示する。 */
function onCardError(message: string) {
  pageError.value = message
}

// ── 3DS 復帰処理（同一ページで完結） ─────────────────────
/**
 * Stripe が returnUrl に付与する setup_intent_client_secret を検出し、
 * SetupIntent の状態に応じて続行・エラー表示する。クエリは即座に除去する。
 */
async function handleRedirectReturn() {
  const secretParam = route.query.setup_intent_client_secret
  const secret = Array.isArray(secretParam) ? secretParam[0] : secretParam
  if (!secret) return

  // 受益者 ID は returnUrl に載せた beneficiaryUserId クエリから復元する。
  // セキュリティ二重防御（BE 権原検証が最終防衛）: FE でもホワイトリスト照合し、
  // 「自分の userId」または「switchableChildren の childUserId」以外は SELF にフォールバックする。
  // ※ loadSwitchableChildren はまだ未実行（3DS 復帰時は beneficiary ステップを経由しない）ため、
  //   ここで await してから判定する。
  await loadSwitchableChildren()
  const benParam = route.query.beneficiaryUserId
  const ben = Array.isArray(benParam) ? benParam[0] : benParam
  if (ben) {
    const benNum = Number(ben)
    const isSelf = benNum === authStore.user?.id
    const isKnownChild = switchableChildren.value.some((c) => c.childUserId === benNum)
    if (isSelf) {
      beneficiaryChoice.value = SELF_VALUE
    } else if (isKnownChild) {
      // 後見下の子として選択を復元する。
      beneficiaryChoice.value = String(benNum)
    } else {
      // ホワイトリスト不一致（攻撃改竄 or loadSwitchableChildren API 失敗で空配列）:
      // SELF にフォールバックして finalizeSubscription を自動実行すると、
      // 後見人が子のために加入したつもりが自分への課金に化ける（SELF化け）。
      // 安全側に倒し、自動課金を中断して受益者選択ステップへ戻す。
      // client_secret 値はログに含めない。
      console.warn('[subscribe] 3DS 復帰: beneficiaryUserId がホワイトリスト外のため自動課金を中断', {
        path: route.path,
        receivedBeneficiaryUserId: benNum,
        childrenLoaded: switchableChildren.value.length,
      })
      pageError.value = t('payment.membership.subscribe.beneficiaryUnverified')
      step.value = 'beneficiary'
      return
    }
  }

  // クエリ（secret 含む）を URL から即座に除去する（履歴・共有リンクに secret を残さない）。
  // 症状を隠さない（CLAUDE.md 障害対応の原則）: replace 失敗は WARN で可視化する。
  // secret は URL に残留し得るため WARN で開発者に通知する（加入フロー自体は継続する）。
  // client_secret 値そのものはログに絶対に含めない。
  try {
    await router.replace({ path: route.path })
  } catch (replaceErr) {
    console.warn('[subscribe] secret クエリの URL 除去に失敗した（加入フローは継続）', {
      path: route.path,
      reason: replaceErr instanceof Error ? replaceErr.message : String(replaceErr),
    })
  }

  // retrieve フェーズは専用フラグ retrieving で管理する。
  // 共有 processing は finalizeSubscription が自前で立てる（二重送信ガードとの衝突回避）。
  retrieving.value = true
  pageError.value = null
  step.value = 'confirm'
  try {
    const result = await retrieveSetupIntent(secret)
    if (result.status === 'error') {
      pageError.value = result.message
      restartCardStep()
      return
    }
    const si = result.setupIntent
    if (si.status === 'succeeded') {
      const pm = si.payment_method
      const paymentMethodId = typeof pm === 'string' ? pm : (pm?.id ?? null)
      if (!paymentMethodId) {
        pageError.value = t('payment.membership.subscribe.noPaymentMethod')
        restartCardStep()
        return
      }
      // retrieving を解除してから confirm→subscribe へ（finalizeSubscription の processing ガードと衝突させない）。
      retrieving.value = false
      await finalizeSubscription(si.id)
    } else {
      // canceled / requires_payment_method 等は再試行できるようカード入力へ戻す。
      pageError.value = t('payment.membership.subscribe.authFailed')
      restartCardStep()
    }
  } catch {
    pageError.value = t('payment.membership.subscribe.genericError')
    restartCardStep()
  } finally {
    retrieving.value = false
  }
}

/** 初期化（項目取得 → 3DS 復帰 or 子一覧取得）。再試行ボタンからも呼ぶ。 */
async function initialize() {
  if (itemId.value === null) {
    pageError.value = t('payment.membership.subscribe.invalidItem')
    return
  }
  // 項目を先に取得する。取得できない（加入対象外）場合は子一覧取得も含め以降のフローを始めない。
  if (!(await loadPaymentItem())) return
  // 3DS 復帰クエリがある場合は復帰処理を優先する。
  if (route.query.setup_intent_client_secret) {
    await handleRedirectReturn()
    return
  }
  await loadSwitchableChildren()
}

/** 一時失敗（5xx・通信断）後の再試行。項目取得からやり直す（3DS 復帰クエリは未除去のため復帰も続行できる）。 */
/** 期末解約予約中で止まったとき、受益者の選択に戻る（別の子を選び直せる）。 */
function reselectBeneficiary() {
  endingBlocked.value = false
  itemBlocked.value = false
  pageError.value = null
  clientSecret.value = null
  step.value = 'beneficiary'
}

async function retryInitialize() {
  itemBlocked.value = false
  itemRetryable.value = false
  pageError.value = null
  await initialize()
}

onMounted(initialize)
</script>

<template>
  <div class="container mx-auto max-w-2xl p-4">
    <PageHeader :title="$t('payment.membership.subscribe.pageTitle')" class="mb-4" />

    <!-- ステップ表示（記号併用でアクセシビリティ配慮） -->
    <ol v-if="!itemBlocked" class="mb-6 flex flex-wrap gap-2 text-sm text-surface-500" aria-label="steps">
      <li :class="{ 'font-semibold text-primary': step === 'beneficiary' }">
        1. {{ $t('payment.membership.subscribe.stepBeneficiary') }}
      </li>
      <li aria-hidden="true">›</li>
      <li :class="{ 'font-semibold text-primary': step === 'card' }">
        2. {{ $t('payment.membership.subscribe.stepCard') }}
      </li>
      <li aria-hidden="true">›</li>
      <li :class="{ 'font-semibold text-primary': step === 'confirm' }">
        3. {{ $t('payment.membership.subscribe.stepConfirm') }}
      </li>
      <li aria-hidden="true">›</li>
      <li :class="{ 'font-semibold text-primary': step === 'done' }">
        4. {{ $t('payment.membership.subscribe.stepDone') }}
      </li>
    </ol>

    <!-- ページ全体のエラー表示（握り潰さず表示） -->
    <Message
      v-if="pageError"
      severity="error"
      :closable="false"
      class="mb-4"
      role="alert"
      data-testid="subscribe-error"
    >
      {{ pageError }}
    </Message>

    <!-- 加入対象外（項目を取得できない）のときは所属団体へ戻る導線のみ出す -->
    <div v-if="itemBlocked" class="flex flex-wrap justify-start gap-2">
      <Button
        v-if="itemRetryable"
        :label="$t('payment.membership.subscribe.retry')"
        icon="pi pi-refresh"
        data-testid="subscribe-retry"
        @click="retryInitialize"
      />
      <Button
        v-if="endingBlocked"
        :label="$t('payment.membership.subscribe.reselectBeneficiary')"
        icon="pi pi-users"
        severity="secondary"
        data-testid="subscribe-reselect"
        @click="reselectBeneficiary"
      />
      <NuxtLink v-if="!itemRetryable" to="/me/payments/subscriptions" data-testid="subscribe-subscriptions-link">
        <Button
          :label="$t('payment.membership.subscribe.toSubscriptionsList')"
          icon="pi pi-list"
          severity="secondary"
        />
      </NuxtLink>
      <NuxtLink to="/dashboard" data-testid="subscribe-back-link">
        <Button
          :label="$t('payment.membership.subscribe.backToDashboard')"
          icon="pi pi-arrow-left"
          severity="secondary"
          outlined
        />
      </NuxtLink>
    </div>

    <!-- 項目取得中 -->
    <div v-else-if="itemLoading" class="flex justify-center p-4">
      <LoadingBounce />
    </div>

    <!-- 不正な itemId のときは以降のフォームを描画しない -->
    <template v-else-if="itemId !== null">
      <!-- ① 受益者選択 -->
      <section v-if="step === 'beneficiary'" class="flex flex-col gap-4">
        <h2 class="text-lg font-semibold">
          {{ $t('payment.membership.subscribe.stepBeneficiary') }}
        </h2>

        <!-- F08.9 P6: TERM 型の有効期間表示 -->
        <div
          v-if="isTermType && (termStartsOnFormatted || termEndsOnFormatted)"
          class="flex items-center gap-2 rounded-lg border border-blue-200 bg-blue-50 px-4 py-3 text-sm"
          role="note"
          :aria-label="$t('payment.term.periodLabel')"
        >
          <i class="pi pi-calendar text-blue-500" aria-hidden="true" />
          <span class="font-medium text-blue-700">{{ $t('payment.term.periodLabel') }}:</span>
          <span class="text-blue-900">
            <template v-if="termStartsOnFormatted && termEndsOnFormatted">
              {{ termStartsOnFormatted }} 〜 {{ termEndsOnFormatted }}
            </template>
            <template v-else-if="termStartsOnFormatted">
              {{ $t('payment.term.from') }} {{ termStartsOnFormatted }}
            </template>
            <template v-else-if="termEndsOnFormatted">
              {{ $t('payment.term.until') }} {{ termEndsOnFormatted }}
            </template>
          </span>
        </div>

        <p class="text-sm text-surface-500">
          {{ $t('payment.membership.subscribe.beneficiaryHelp') }}
        </p>

        <div v-if="childrenLoading" class="flex justify-center p-4">
          <LoadingBounce />
        </div>

        <div v-else class="flex flex-col gap-2">
          <!-- 自分（既定） -->
          <label class="flex items-center gap-2">
            <RadioButton v-model="beneficiaryChoice" :value="SELF_VALUE" />
            <span>
              {{ $t('payment.membership.subscribe.beneficiarySelf') }}
              <span v-if="authStore.user?.fullName" class="text-surface-500">
                （{{ authStore.user.fullName }}）
              </span>
            </span>
          </label>

          <!-- 後見下の子（switchAllowed=true のみ） -->
          <label
            v-for="child in switchableChildren"
            :key="child.childUserId"
            class="flex items-center gap-2"
          >
            <RadioButton
              v-model="beneficiaryChoice"
              :value="String(child.childUserId)"
            />
            <span>
              {{ child.displayName || $t('payment.membership.subscribe.unnamedChild') }}
            </span>
          </label>
        </div>

        <div class="mt-2 flex justify-end">
          <Button
            :label="$t('payment.membership.subscribe.next')"
            :loading="processing"
            :disabled="processing || beneficiaryUserId === null"
            data-testid="subscribe-next"
            @click="startCardStep"
          />
        </div>
      </section>

      <!-- ② カード入力 -->
      <section v-else-if="step === 'card'" class="flex flex-col gap-4">
        <h2 class="text-lg font-semibold">
          {{ $t('payment.membership.subscribe.stepCard') }}
        </h2>
        <button
          type="button"
          class="self-start text-xs text-surface-400 hover:text-primary hover:underline"
          @click="commerceModalVisible = true"
        >
          {{ $t('landing.layout.footer_commerce') }}
        </button>
        <StripePaymentForm
          v-if="clientSecret"
          :key="clientSecret"
          :client-secret="clientSecret"
          :return-url="returnUrl"
          @success="onCardSuccess"
          @error="onCardError"
        />
        <div v-else class="flex justify-center p-4">
          <LoadingBounce />
        </div>
      </section>

      <!-- ③ 確認・実行（confirm → subscribe 処理中） -->
      <section v-else-if="step === 'confirm'" class="flex flex-col items-center gap-4 py-8">
        <LoadingBounce v-if="processing || retrieving" />
        <p v-if="processing || retrieving" class="text-surface-500">
          {{ $t('payment.membership.subscribe.finalizing') }}
        </p>
        <Button
          v-else
          :disabled="!!subscriptionQuote"
          :label="$t('payment.membership.subscribe.retry')"
          @click="retrySubscription"
        />
      </section>

      <!-- ④ 完了 -->
      <section v-else-if="step === 'done'" data-testid="subscribe-done" class="flex flex-col items-center gap-4 py-8 text-center">
        <i class="pi pi-check-circle text-5xl text-green-500" aria-hidden="true" />
        <h2 class="text-lg font-semibold">
          {{ $t('payment.membership.subscribe.doneTitle') }}
        </h2>
        <p class="text-surface-500">
          {{ $t('payment.membership.subscribe.doneMessage') }}
        </p>
        <NuxtLink to="/me/payments/subscriptions">
          <Button
            :label="$t('payment.membership.subscribe.toSubscriptions')"
            icon="pi pi-list"
          />
        </NuxtLink>
      </section>
    </template>
    <PurchaseReauthDialog
      stripe-notice
      v-if="cardApprovalId"
      :open="true"
      :item="$t('payment.membership.subscribe.stepCard')"
      :passkey-available="cardApproval.passkeyAvailable.value"
      :email-available="true"
      :authenticate-passkey="() => cardApproval.passkey(cardApprovalId!)"
      :send-email-code="() => cardApproval.sendEmail(cardApprovalId!)"
      :authenticate-email="(code) => cardApproval.verifyEmail(cardApprovalId!, code)"
      @cancel="cardApprovalId = null"
      @authenticated="completeCardApproval"
    />
    <PurchaseReauthDialog
      stripe-notice
      v-if="subscriptionQuote"
      :open="true"
      :organization="subscriptionQuote.payeeName || undefined"
      :item="subscriptionQuote.itemName"
      :amount="new Intl.NumberFormat(locale, { style: 'currency', currency: 'JPY' }).format(subscriptionQuote.amount)"
      :passkey-available="subscriptionApproval.passkeyAvailable.value"
      :email-available="true"
      :authenticate-passkey="() => subscriptionApproval.passkey(subscriptionQuote!.transactionId)"
      :send-email-code="() => subscriptionApproval.sendEmail(subscriptionQuote!.transactionId)"
      :authenticate-email="(code) => subscriptionApproval.verifyEmail(subscriptionQuote!.transactionId, code)"
      @cancel="subscriptionQuote = null"
      @authenticated="confirmSubscriptionApproval"
    >
      <MembershipApprovalTerms :quote="subscriptionQuote" />
    </PurchaseReauthDialog>
    <CommerceDisclosureModal v-model:visible="commerceModalVisible" />
  </div>
</template>
