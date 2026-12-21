<script setup lang="ts">
import StripeOperationNotice from '~/components/payment/StripeOperationNotice.vue'
import { useStripeOperationNotice } from '~/composables/useStripeOperationNotice'
import type {
  MembershipApprovalPreview,
  MembershipSubscriptionListItem,
  MembershipSubscriptionStatus,
} from '~/types/membershipSubscription'
import {
  isCancelInProgressError,
  isEndingAtPeriodEndError,
  isSubscriptionNotActiveError,
  isSubscriptionServerError,
  PAYMENT_ITEM_UNAVAILABLE_CODE,
  subscriptionErrorCode,
  subscriptionErrorStatus,
} from '~/utils/membershipSubscriptionErrors'

/**
 * F08.9 P5 継続課金管理画面（払い手向け・設計書 04 §2）。
 *
 * 一覧・解約（○月○日まで利用可・日割り返金なしを明示）・今月スキップ（次回課金日明示）・再開。
 * 加入（subscribe）UI は Stripe.js confirm フローを要するため本 PR の範囲外（次 PR・設計書 04 §2 参照）。
 */
definePageMeta({ middleware: 'auth' })

const { run: runStripeOperation } = useStripeOperationNotice()
const { t, locale } = useI18n()
const api = useMembershipSubscriptionApi()
const notification = useNotification()
const { formatDate } = useDatetime()

const subscriptions = ref<MembershipSubscriptionListItem[]>([])
const loading = ref(false)

// 確認ダイアログの種別。
type DialogAction = 'cancel' | 'skip' | 'resume'
const dialogVisible = ref(false)
const dialogAction = ref<Exclude<DialogAction, 'resume'> | null>(null)
const target = ref<MembershipSubscriptionListItem | null>(null)
const processing = ref(false)
const resumeQuote = ref<MembershipApprovalPreview | null>(null)
const resumeTarget = ref<MembershipSubscriptionListItem | null>(null)
const resumeApproval = usePaymentApprovalChallenges(
  () => `/api/v1/membership-subscriptions/${resumeTarget.value?.id}/resume/approvals`,
  () => ({}),
  'transactionId',
)
/**
 * 解約 API が 5xx・通信失敗で終わった契約の ID（CMP-261203-2043）。BE は Stripe の解約予約の後で DB の確定に
 * 失敗することがあり、そのときは解約が受け付けられている可能性がある。一覧で予約が確認できるまで案内を出す。
 */
const cancelUncertainIds = ref<Set<string>>(new Set())

async function load() {
  loading.value = true
  try {
    const res = await api.listMySubscriptions()
    subscriptions.value = res.data
  } catch {
    notification.error(t('payment.membership.subscription.loadError'))
  } finally {
    loading.value = false
  }
}

/** 状態バッジの色（色以外に記号併用のためアイコンも別途付与）。 */
function statusSeverity(
  status: MembershipSubscriptionStatus | null,
): 'success' | 'warn' | 'danger' | 'secondary' | 'info' {
  const map: Record<MembershipSubscriptionStatus, 'success' | 'warn' | 'danger' | 'secondary' | 'info'> = {
    PENDING: 'info',
    ACTIVE: 'success',
    PAST_DUE: 'danger',
    CANCELLED: 'secondary',
    EXPIRED: 'secondary',
  }
  return status ? map[status] : 'secondary'
}

/**
 * 所属終了（ELIGIBILITY_LOST）の注記。項目名を含め、保護者が見る場合（受益者≠払い手）は受益者名も含める。
 * 団体名はレスポンスに無い（scopeKind/scopeId のみ）ため、項目名（団体の会費項目名）で特定する。
 */
function eligibilityLostMessage(sub: MembershipSubscriptionListItem): string {
  const date = formatDate(sub.validUntil) || '-'
  const item = sub.itemName || t('payment.membership.subscription.unnamedItem')
  if (sub.beneficiaryUserId !== sub.payerUserId) {
    // 受益者が払い手と別人（保護者が見る場合）。名前が無ければ汎用の受益者向け文言（自分向けにしない）。
    if (sub.beneficiaryDisplayName) {
      return t('payment.membership.subscription.cancelScheduledEligibilityLostFor', {
        name: sub.beneficiaryDisplayName,
        item,
        date,
      })
    }
    return t('payment.membership.subscription.cancelScheduledEligibilityLostMember', { item, date })
  }
  return t('payment.membership.subscription.cancelScheduledEligibilityLost', { item, date })
}

/** 契約が有効（PENDING/ACTIVE/PAST_DUE。BE の ACTIVE_LIKE と同じ）。 */
function isActiveLike(sub: MembershipSubscriptionListItem): boolean {
  return sub.status === 'PENDING' || sub.status === 'ACTIVE' || sub.status === 'PAST_DUE'
}

/** 期末解約予約中の予告を出すか（終了済み＝CANCELLED/EXPIRED に未来形を出し続けない）。 */
function isEndingScheduled(sub: MembershipSubscriptionListItem): boolean {
  return sub.cancelAtPeriodEnd === true && isActiveLike(sub)
}

/** 課金周期ラベル。 */
function intervalLabel(sub: MembershipSubscriptionListItem): string {
  if (sub.billingInterval === 'YEARLY') return t('payment.membership.subscription.yearly')
  return t('payment.membership.subscription.monthly')
}

/** 額面表示（通貨記号は通貨コード併記で簡潔に）。 */
function amountLabel(sub: MembershipSubscriptionListItem): string {
  if (sub.faceAmount === null) return ''
  const currency = sub.currency ?? 'JPY'
  return new Intl.NumberFormat(undefined, { style: 'currency', currency }).format(sub.faceAmount)
}

function openDialog(action: DialogAction, sub: MembershipSubscriptionListItem) {
  if (action === 'resume') {
    void prepareResume(sub)
    return
  }
  dialogAction.value = action
  target.value = sub
  dialogVisible.value = true
}

/** ダイアログのタイトル。 */
const dialogTitle = computed(() => {
  switch (dialogAction.value) {
    case 'cancel':
      return t('payment.membership.subscription.cancelAtPeriodEnd')
    case 'skip':
      return t('payment.membership.subscription.skip')
    default:
      return ''
  }
})

/** ダイアログ本文（日付埋め込み）。 */
const dialogMessage = computed(() => {
  const sub = target.value
  if (!sub) return ''
  switch (dialogAction.value) {
    case 'cancel':
      return t('payment.membership.subscription.cancelConfirm', {
        date: formatDate(sub.validUntil) || '-',
      })
    case 'skip':
      return t('payment.membership.subscription.skipConfirm', {
        date: formatDate(sub.nextBillingDate) || '-',
      })
    default:
      return ''
  }
})

/**
 * 操作失敗をユーザー向け文言に写像する（汎用 actionError に潰さない）。
 * resume ゲート（CMP-261203-1520）: 404 PAYMENT_001=対象外 / 409 MEMBERSHIP_BILLING_016=ACTIVE でない / 409 MEMBERSHIP_BILLING_026=期末解約予約中。
 * skip・resume 共通（CMP-261203-2043）: 409 MEMBERSHIP_BILLING_027=解約の手続き中。
 */
function actionErrorMessage(action: DialogAction, err: unknown): string {
  if ((action === 'skip' || action === 'resume') && isCancelInProgressError(err)) {
    return t('payment.membership.subscription.cancelInProgress')
  }
  if (action === 'resume') {
    const status = subscriptionErrorStatus(err)
    if (status === 404 && subscriptionErrorCode(err) === PAYMENT_ITEM_UNAVAILABLE_CODE) {
      return t('payment.membership.subscription.resumeIneligible')
    }
    if (status === 409) {
      if (isSubscriptionNotActiveError(err)) return t('payment.membership.subscription.resumeNotActive')
      if (isEndingAtPeriodEndError(err)) return t('payment.membership.subscription.resumeEnding')
    }
  }
  return t('payment.membership.subscription.actionError')
}

async function confirmAction() {
  const sub = target.value
  const action = dialogAction.value
  if (!sub || !action || processing.value) return
  processing.value = true
  try {
    if (action === 'cancel') {
      await runStripeOperation(() => api.cancelSubscription(sub.id))
      notification.success(t('payment.membership.subscription.cancelSuccess'))
    } else if (action === 'skip') {
      await runStripeOperation(() => api.skipSubscription(sub.id))
      notification.success(t('payment.membership.subscription.skipSuccess'))
    }
    dialogVisible.value = false
    await load()
  } catch (err) {
    if (action === 'cancel' && (isSubscriptionServerError(err) || subscriptionErrorStatus(err) === undefined)) {
      // 5xx・通信失敗の解約は「失敗」と断定しない（Stripe は受け付け済みで DB の確定だけが遅れている場合がある）。
      // 5xx のトーストは useApi が出すため、ここではトーストを重ねず、契約の行に案内を出して一覧を読み直す。
      cancelUncertainIds.value = new Set([...cancelUncertainIds.value, sub.id])
      dialogVisible.value = false
      await load()
    } else if (!isSubscriptionServerError(err)) {
      // 5xx は useApi の共通ハンドラがトーストを 1 枚出し、エラー報告も送っている（CMP-261125-1951）。重ねて出さない。
      notification.error(actionErrorMessage(action, err))
    }
  } finally {
    processing.value = false
  }
}

async function prepareResume(sub: MembershipSubscriptionListItem) {
  if (processing.value || resumeQuote.value) return
  resumeTarget.value = sub
  processing.value = true
  try {
    resumeQuote.value = (await resumeApproval.prepare<MembershipApprovalPreview>()).data
  } catch (err) {
    resumeTarget.value = null
    if (!isSubscriptionServerError(err)) notification.error(actionErrorMessage('resume', err))
  } finally {
    processing.value = false
  }
}

function closeResume() {
  resumeQuote.value = null
  resumeTarget.value = null
}

async function executeResume() {
  const sub = resumeTarget.value
  const quote = resumeQuote.value
  if (!sub || !quote || processing.value) return
  processing.value = true
  try {
    await runStripeOperation(() => api.resumeSubscription(sub.id, quote.transactionId))
    notification.success(t('payment.membership.subscription.resumeSuccess'))
  } catch (err) {
    if (!isSubscriptionServerError(err)) notification.error(actionErrorMessage('resume', err))
  } finally {
    closeResume()
    await load()
    processing.value = false
  }
}

onMounted(() => load())
</script>

<template>
  <div class="container mx-auto max-w-3xl p-4">
    <PageHeader :title="$t('payment.membership.subscription.title')" class="mb-4" />

    <div v-if="loading" class="flex justify-center p-8">
      <LoadingBounce />
    </div>

    <template v-else>
      <div
        v-if="subscriptions.length === 0"
        class="rounded border border-dashed p-8 text-center text-surface-400"
      >
        {{ $t('payment.membership.subscription.empty') }}
      </div>

      <div v-else class="flex flex-col gap-3">
        <div
          v-for="sub in subscriptions"
          :key="sub.id"
          class="rounded-lg border border-surface-200 p-4 dark:border-surface-700"
        >
          <div class="flex items-start justify-between gap-2">
            <div>
              <div class="font-semibold">
                {{ sub.itemName || $t('payment.membership.subscription.unnamedItem') }}
              </div>
              <div class="mt-1 flex flex-wrap items-center gap-2 text-sm text-surface-500">
                <span>{{ intervalLabel(sub) }}</span>
                <span aria-hidden="true">·</span>
                <span>{{ amountLabel(sub) }}</span>
                <template v-if="sub.beneficiaryDisplayName">
                  <span aria-hidden="true">·</span>
                  <span>
                    {{ $t('payment.membership.subscription.beneficiary') }}:
                    {{ sub.beneficiaryDisplayName }}
                  </span>
                </template>
              </div>
            </div>
            <Tag
              :value="$t(`payment.membership.subscription.status.${sub.status}`)"
              :severity="statusSeverity(sub.status)"
              rounded
            />
          </div>

          <!-- 次回課金日・利用期限（常時表示） -->
          <div class="mt-3 grid grid-cols-1 gap-1 text-sm text-surface-600 dark:text-surface-300 sm:grid-cols-2">
            <div v-if="sub.nextBillingDate && !sub.cancelAtPeriodEnd">
              <i class="pi pi-calendar mr-1" aria-hidden="true" />
              {{ $t('payment.membership.subscription.nextBilling') }}:
              {{ formatDate(sub.nextBillingDate) }}
            </div>
            <div v-if="sub.validUntil">
              <i class="pi pi-clock mr-1" aria-hidden="true" />
              {{ $t('payment.membership.subscription.validUntil') }}:
              {{ formatDate(sub.validUntil) }}
            </div>
          </div>

          <!-- スキップ中の案内（再開予定日） -->
          <Message
            v-if="sub.skipUntil && !sub.cancelAtPeriodEnd"
            severity="info"
            :closable="false"
            class="mt-3"
          >
            {{ $t('payment.membership.subscription.skipped', { date: formatDate(sub.skipUntil) }) }}
          </Message>

          <!-- 期末解約予約中の案内（○月○日まで利用可）。理由ごとに文言を分ける -->
          <Message
            v-if="isEndingScheduled(sub) && sub.cancelReason === 'ELIGIBILITY_LOST'"
            severity="warn"
            :closable="false"
            class="mt-3"
            data-testid="subscription-ending-eligibility-lost"
          >
            {{ eligibilityLostMessage(sub) }}
          </Message>
          <Message
            v-else-if="isEndingScheduled(sub) && sub.cancelReason === 'PAYER_WITHDRAWAL'"
            severity="warn"
            :closable="false"
            class="mt-3"
            data-testid="subscription-ending-payer-withdrawal"
          >
            {{ $t('payment.membership.subscription.cancelScheduledPayerWithdrawal', { date: formatDate(sub.validUntil) || '-' }) }}
          </Message>
          <Message
            v-else-if="isEndingScheduled(sub)"
            severity="warn"
            :closable="false"
            class="mt-3"
            data-testid="subscription-ending-user"
          >
            {{ $t('payment.membership.subscription.cancelScheduled', { date: formatDate(sub.validUntil) || '-' }) }}
          </Message>

          <!-- 解約 API が 5xx・通信失敗だった契約: 受け付け済みの可能性を案内する（予約が一覧に出たら消える） -->
          <Message
            v-if="cancelUncertainIds.has(sub.id) && !sub.cancelAtPeriodEnd"
            severity="warn"
            :closable="false"
            class="mt-3"
            data-testid="subscription-cancel-uncertain"
          >
            {{ $t('payment.membership.subscription.cancelUncertain') }}
          </Message>

          <!-- 支払い失敗（PAST_DUE）の警告＋カード更新導線（文言のみ） -->
          <Message
            v-if="sub.status === 'PAST_DUE'"
            severity="error"
            :closable="false"
            class="mt-3"
          >
            <div>{{ $t('payment.membership.subscription.pastDue') }}</div>
            <div class="mt-1 text-sm">
              {{ $t('payment.membership.subscription.pastDueGuide') }}
            </div>
          </Message>

          <!-- 操作ボタン -->
          <div class="mt-3 flex flex-wrap gap-2">
            <!-- 再開（スキップ中のみ・期末解約予約中は出さない: BE も 409 で拒否） -->
            <Button
              v-if="sub.skipUntil && !sub.cancelAtPeriodEnd"
              data-testid="subscription-resume"
              :label="$t('payment.membership.subscription.resume')"
              icon="pi pi-play"
              size="small"
              @click="openDialog('resume', sub)"
            />
            <!-- 今月スキップ（スキップ中・解約予約中・終了状態でない場合） -->
            <Button
              v-else-if="
                !sub.cancelAtPeriodEnd &&
                sub.status !== 'CANCELLED' &&
                sub.status !== 'EXPIRED'
              "
              :label="$t('payment.membership.subscription.skip')"
              icon="pi pi-pause"
              size="small"
              severity="secondary"
              @click="openDialog('skip', sub)"
            />
            <!-- 解約（解約予約中・終了状態でない場合） -->
            <Button
              v-if="
                !sub.cancelAtPeriodEnd &&
                sub.status !== 'CANCELLED' &&
                sub.status !== 'EXPIRED'
              "
              :label="$t('payment.membership.subscription.cancel')"
              icon="pi pi-times"
              size="small"
              severity="danger"
              outlined
              @click="openDialog('cancel', sub)"
            />
          </div>
        </div>
      </div>
    </template>

    <PurchaseReauthDialog
      stripe-notice
      v-if="resumeQuote"
      :open="true"
      :item="resumeQuote.itemName"
      :organization="resumeQuote.payeeName || undefined"
      :amount="new Intl.NumberFormat(locale, { style: 'currency', currency: 'JPY' }).format(resumeQuote.amount)"
      :passkey-available="resumeApproval.passkeyAvailable.value"
      :email-available="true"
      :authenticate-passkey="() => resumeApproval.passkey(resumeQuote!.transactionId)"
      :send-email-code="() => resumeApproval.sendEmail(resumeQuote!.transactionId)"
      :authenticate-email="(code) => resumeApproval.verifyEmail(resumeQuote!.transactionId, code)"
      @cancel="closeResume"
      @authenticated="executeResume"
    >
      <MembershipApprovalTerms :quote="resumeQuote" />
    </PurchaseReauthDialog>

    <!-- 解約とスキップの確認 -->

    <Dialog
      v-model:visible="dialogVisible"
      :header="dialogTitle"
      modal
      :style="{ width: '420px' }"
    >
      <p class="whitespace-pre-line text-sm text-surface-600 dark:text-surface-400">
        {{ dialogMessage }}
      </p>
      <StripeOperationNotice phase="before" />
      <template #footer>
        <Button
          :label="$t('button.cancel')"
          severity="secondary"
          @click="dialogVisible = false"
        />
        <Button
          :label="$t('payment.membership.subscription.confirmAction')"
          :severity="dialogAction === 'cancel' ? 'danger' : 'primary'"
          :loading="processing"
          @click="confirmAction"
        />
      </template>
    </Dialog>
  </div>
</template>
