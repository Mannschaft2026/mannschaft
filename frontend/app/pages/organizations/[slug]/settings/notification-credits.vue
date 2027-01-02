<script setup lang="ts">
import Button from 'primevue/button'
import Tag from 'primevue/tag'
import type {
  NotificationCreditBalance,
  NotificationCreditPurchase, NotificationCreditSavedCard,
} from '~/types/notification-credit'
import { parseApiError } from '~/utils/apiError'

definePageMeta({
  layout: 'organization',
  middleware: ['auth', 'org-role-guard'],
  requiresOrgScopeAdmin: true,
})

/**
 * F09.13 通知クレジット管理画面。
 *
 * 先行リリース（戦役 CMP-261201-2347 陣 A3-2・マスター裁可 3）: 決済が閉じている（範囲外の閉鎖中）間は購入導線を出さない
 * （パッケージ一覧 API を呼ばず、購入カード・ボタンを描画しない。BE もパッケージ一覧・Checkout を閉鎖キーで閉じている）。
 * 無料枠（組織ごと月 10,000 通）の残量と、上限に近い／上限到達（72 時間の猶予後に送信停止）の予告は
 * {@link NotificationCreditQuotaNotice} で常に出す。
 *
 * API の組織 ID は slug ではなく数値 ID（slug から組織を引いて解決する。確認通知設定ページと同じ作法）。
 */
const { t } = useI18n()
const { formatDate: formatDateBase } = useDatetime()
const route = useRoute()
const toast = useToast()
const orgSlug = computed(() => String(route.params.slug))
const orgName = ref('')

const creditApi = useNotificationCreditApi()
const orgApi = useOrganizationApi()
const { isOpen: purchasable, ensureLoaded } = useExtendedScope()
/** 組織の数値 ID（文字列）。slug から解決する。 */
const orgId = ref('')

// ─── 状態 ───────────────────────────────────────────────────
const balance = ref<NotificationCreditBalance | null>(null)
const packages = ref<Awaited<ReturnType<typeof creditApi.listPackages>> extends { data: infer T } ? T : never[]>([])
const purchases = ref<NotificationCreditPurchase[]>([])
const loading = ref(false)
const paymentMode = ref<'hosted' | 'embedded' | 'unavailable'>('unavailable')
const savedCards = ref<NotificationCreditSavedCard[]>([])
const savedCardRegistrationEnabled = ref(false)
const returningSetupId = ref<string | null>(null)
const returningPurchaseId = ref<number | null>(null)
const paymentHeading = ref<HTMLElement | null>(null)
let loadGeneration = 0
let savedCardsGeneration = 0

async function loadPaymentMode(id: string) {
  try {
    const { data } = await creditApi.paymentConfiguration(id)
    if (id !== orgId.value) return
    paymentMode.value = data.enabled ? 'embedded' : 'hosted'
    savedCardRegistrationEnabled.value = data.savedCardRegistrationEnabled === true
  } catch (error) {
    if (id !== orgId.value) return
    paymentMode.value = parseApiError(error).status === 404 ? 'hosted' : 'unavailable'
    savedCardRegistrationEnabled.value = false
  }
  if (paymentMode.value === 'embedded') await reloadSavedCards(id)
}

async function reloadSavedCards(id = orgId.value) {
  const current = ++savedCardsGeneration
  try {
    const { data } = await creditApi.listSavedCards(id)
    if (id === orgId.value && current === savedCardsGeneration) savedCards.value = data
  } catch {
    if (id === orgId.value && current === savedCardsGeneration) {
      savedCards.value = []
      toast.add({ severity: 'error', summary: t('notificationCredit.savedCardOperationFailed'), life: 3000 })
    }
  }
}

// ─── 初期ロード ─────────────────────────────────────────────
async function resolveOrgId(): Promise<string> {
  if (orgId.value) return orgId.value
  const slug = orgSlug.value
  const response = await orgApi.getOrganization(slug)
  if (slug !== orgSlug.value) return ''
  const numericId = Number(response.data.numericId)
  if (!Number.isSafeInteger(numericId) || numericId <= 0) throw new Error('organization_numeric_id_missing')
  orgName.value = response.data.basicInfo?.name ?? orgSlug.value
  orgId.value = String(numericId)
  return orgId.value
}

async function fetchAll() {
  const current = ++loadGeneration
  loading.value = true
  try {
    const [id] = await Promise.all([resolveOrgId(), ensureLoaded()])
    if (!id || current !== loadGeneration) return
    const [balanceRes, purchasesRes] = await Promise.all([
      creditApi.getBalance(id),
      creditApi.listPurchases(id),
    ])
    // 閉鎖中は購入のパッケージ一覧も呼ばない。
    const availablePackages = purchasable.value ? (await creditApi.listPackages()).data : []
    if (current !== loadGeneration) return
    balance.value = balanceRes.data
    purchases.value = purchasesRes.data
    packages.value = availablePackages
    if (purchasable.value) await loadPaymentMode(id)
  } catch (e) {
    if (current === loadGeneration) console.error('通知クレジット情報の取得失敗', e)
  } finally {
    if (current === loadGeneration) loading.value = false
  }
}

onMounted(async () => {
  const { payment, purchaseId, savedCardSetup } = route.query
  if (payment === 'verify' && typeof purchaseId === 'string' && /^\d+$/.test(purchaseId)) {
    const id = Number(purchaseId)
    if (Number.isSafeInteger(id) && id > 0) returningPurchaseId.value = id
  }
  if (typeof savedCardSetup === 'string' && /^[a-f\d]{8}(?:-[a-f\d]{4}){3}-[a-f\d]{12}$/i.test(savedCardSetup)) {
    returningSetupId.value = savedCardSetup
  }
  if (payment === 'verify' || savedCardSetup !== undefined) {
    const id = returningPurchaseId.value
    // Stripe の値を除去し、アプリの購入IDを結果確認まで残す。
    await navigateTo({
      path: route.path,
      query: id === null ? {} : { payment: 'verify', purchaseId: String(id) },
    }, { replace: true })
  }
  await fetchAll()
  if (payment === 'verify') {
    if (returningPurchaseId.value !== null) await resumeReturnedPurchase()
    return
  }

  // ?payment=success のクエリパラメータを検知して決済完了トースト表示
  if (route.query.payment === 'success') {
    toast.add({
      severity: 'success',
      summary: t('notificationCredit.purchaseSuccess'),
      life: 3000,
    })
    // クレジット残高を再取得
    await fetchAll()
    // クエリパラメータを除去
    navigateTo(
      { path: route.path, query: {} },
      { replace: true },
    )
  } else if (route.query.payment === 'cancelled') {
    toast.add({
      severity: 'warn',
      summary: t('notificationCredit.purchaseCancelled'),
      life: 3000,
    })
    navigateTo(
      { path: route.path, query: {} },
      { replace: true },
    )
  }
})

// ─── 残高パネル計算値 ────────────────────────────────────────
const freeProgressPercent = computed(() => {
  if (!balance.value) return 0
  return Math.min(100, Math.round((balance.value.freeUsedThisMonth / balance.value.freeQuota) * 100))
})

const progressColor = computed(() => {
  if (freeProgressPercent.value >= 90) return 'red'
  if (freeProgressPercent.value >= 70) return 'orange'
  return 'green'
})

const {
  prepared, purchasingId, cardElement, cardReady, selectedCardId, checkingPurchaseId,
  finishingPayment, paymentNeedsRetry, preparingPurchase, confirmedCards,
  payingPackage, selectedPaymentMethod, passkeyAvailable, selectedPackage,
  invalidatePurchase, handlePurchase, preparePurchase, authenticatePasskey,
  sendEmailCode, authenticateEmail, finishPurchase, retryPayment, resumePurchase, checkoutStarted,
} = useNotificationCreditPurchase({ orgId, paymentMode, savedCards, packages, reload: fetchAll })

async function openPurchase(packageId: number) {
  handlePurchase(packageId)
  if (paymentMode.value === 'embedded') {
    await nextTick()
    paymentHeading.value?.focus()
  }
}
async function resumeReturnedPurchase() {
  const id = returningPurchaseId.value
  if (id === null) return
  await resumePurchase(id)
  if (returningPurchaseId.value === id && checkingPurchaseId.value === null) {
    returningPurchaseId.value = null
    await navigateTo({ path: route.path, query: {} }, { replace: true })
  }
}

async function retryPendingPayment() {
  if (returningPurchaseId.value === null) return retryPayment()
  if (!orgId.value) await fetchAll()
  await resumeReturnedPurchase()
}

watch(() => route.params.slug, () => {
  invalidatePurchase()
  orgId.value = ''
  orgName.value = ''
  paymentMode.value = 'unavailable'
  savedCardRegistrationEnabled.value = false
  savedCards.value = []
  balance.value = null
  purchases.value = []
  packages.value = []
  returningSetupId.value = null
  returningPurchaseId.value = null
  void fetchAll()
}, { flush: 'sync' })

// ─── 購入ステータス表示用ヘルパー ────────────────────────────
function statusLabel(status: NotificationCreditPurchase['paymentStatus']): string {
  const map: Record<string, string> = {
    PENDING: t('notificationCredit.status.pending'),
    PAID: t('notificationCredit.status.paid'),
    CANCELLED: t('notificationCredit.status.cancelled'),
    REFUNDED: t('notificationCredit.status.refunded'),
  }
  return map[status] ?? status
}

function statusSeverity(status: NotificationCreditPurchase['paymentStatus']): string {
  const map: Record<string, string> = {
    PENDING: 'warn',
    PAID: 'success',
    CANCELLED: 'secondary',
    REFUNDED: 'info',
  }
  return map[status] ?? 'secondary'
}

function formatDate(dateStr: string | null): string {
  if (!dateStr) return '—'
  return formatDateBase(dateStr)
}

function formatNumber(n: number): string {
  return n.toLocaleString('ja-JP')
}
</script>

<template>
  <div class="space-y-8 p-6">
    <PageHeader :title="$t('notificationCredit.title')" />
    <PurchaseReauthDialog
      stripe-notice
      :open="!!prepared && !checkoutStarted" :organization="orgName" :item="selectedPackage?.name ?? ''"
      :payment-method="selectedPaymentMethod"
      :amount="`¥${formatNumber(prepared?.amount ?? 0)}`" :passkey-available="passkeyAvailable" :email-available="true"
      :authenticate-passkey="authenticatePasskey" :send-email-code="sendEmailCode" :authenticate-email="authenticateEmail"
      @cancel="invalidatePurchase" @authenticated="finishPurchase"
    />

    <!-- ローディング中 -->
    <div v-if="loading" class="flex justify-center py-12">
      <i class="pi pi-spin pi-spinner text-2xl text-gray-400" aria-hidden="true" />
    </div>

    <template v-else>
      <!-- ─── セクション1: 残高パネル ─────────────────────────────── -->
      <section class="bg-white dark:bg-gray-900 rounded-xl shadow p-6 space-y-4">
        <h2 class="text-lg font-semibold text-gray-800 dark:text-gray-100">
          {{ $t('notificationCredit.balanceTitle') }}
        </h2>

        <!-- 残量と、上限に近い／上限到達（72 時間の猶予後に送信停止）の予告（陣 A3-2） -->
        <NotificationCreditQuotaNotice v-if="balance" :balance="balance" :purchasable="purchasable" />

        <!-- 無料枠プログレスバー -->
        <div class="space-y-2">
          <div class="flex justify-between text-sm text-gray-600 dark:text-gray-400">
            <span>{{ $t('notificationCredit.freeUsage') }}</span>
            <span>
              {{ formatNumber(balance?.freeUsedThisMonth ?? 0) }}
              / {{ formatNumber(balance?.freeQuota ?? 10000) }} {{ $t('notificationCredit.unit') }}
            </span>
          </div>
          <UProgress
            :value="freeProgressPercent"
            :color="progressColor"
            size="md"
          />
        </div>

        <!-- クレジット残高 -->
        <div class="flex items-center gap-3 pt-2">
          <i class="pi pi-credit-card text-primary-500" aria-hidden="true" />
          <div>
            <p class="text-sm text-gray-500 dark:text-gray-400">{{ $t('notificationCredit.creditBalance') }}</p>
            <p
              class="text-2xl font-bold"
              :class="(balance?.creditBalance ?? 0) < 0 ? 'text-red-600' : 'text-gray-900 dark:text-gray-100'"
            >
              {{ formatNumber(balance?.creditBalance ?? 0) }} {{ $t('notificationCredit.unit') }}
            </p>
          </div>
        </div>
      </section>

      <!-- ─── セクション2: パッケージ購入カード（閉鎖中＝決済無効は出さない。陣 A3-2） ─── -->
      <section v-if="purchasable" class="space-y-4" data-testid="credit-packages">
        <h2 class="text-lg font-semibold text-gray-800 dark:text-gray-100">
          {{ $t('notificationCredit.packageTitle') }}
        </h2>
        <p v-if="paymentMode === 'unavailable'" role="alert">{{ t('notificationCredit.cardFormFailed') }}</p>

        <div class="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4">
          <div
            v-for="pkg in packages"
            :key="pkg.id"
            class="bg-white dark:bg-gray-900 rounded-xl shadow p-5 space-y-3 flex flex-col"
          >
            <h3 class="font-semibold text-gray-800 dark:text-gray-100">{{ pkg.name }}</h3>
            <div class="space-y-1">
              <p class="text-sm text-gray-500">{{ $t('notificationCredit.credits') }}</p>
              <p class="text-xl font-bold text-primary-600">
                {{ formatNumber(pkg.credits) }} {{ $t('notificationCredit.unit') }}
              </p>
            </div>
            <div class="space-y-1">
              <p class="text-sm text-gray-500">{{ $t('notificationCredit.price') }}</p>
              <p class="text-lg font-semibold text-gray-800 dark:text-gray-100">
                ¥{{ formatNumber(pkg.priceJpy) }}
              </p>
            </div>
            <div class="mt-auto pt-2">
              <Button
                class="w-full"
                type="button"
                data-testid="credit-purchase-button"
                :loading="purchasingId === pkg.id"
                :disabled="purchasingId !== null || checkingPurchaseId !== null || paymentMode === 'unavailable'"
                @click="openPurchase(pkg.id)"
              >
                {{ $t('notificationCredit.purchaseButton') }}
              </Button>
            </div>
          </div>
        </div>
      </section>

      <section v-if="(paymentMode === 'embedded' && payingPackage) || paymentNeedsRetry || finishingPayment" class="bg-white dark:bg-gray-900 rounded-xl shadow p-6 space-y-4">
        <h2 ref="paymentHeading" tabindex="-1" class="text-lg font-semibold">{{ t('notificationCredit.paymentMethod') }}</h2>
        <template v-if="paymentMode === 'embedded' && payingPackage && !prepared && !paymentNeedsRetry">
          <fieldset :disabled="preparingPurchase || finishingPayment" class="space-y-3">
            <legend class="sr-only">{{ t('notificationCredit.paymentMethod') }}</legend>
            <label class="flex items-center gap-2">
              <input v-model="selectedCardId" type="radio" name="notification-credit-payment-method" :value="undefined">
              {{ t('notificationCredit.oneTimeCard') }}
            </label>
            <label v-for="card in confirmedCards" :key="card.id" class="flex items-center gap-2">
              <input
                v-model="selectedCardId" type="radio" name="notification-credit-payment-method" :value="card.id"
                :data-testid="`credit-saved-card-${card.id}`"
              >
              {{ t('notificationCredit.maskedCard', { brand: card.brand ?? '', last4: card.last4 ?? '' }) }}
            </label>
          </fieldset>
        </template>
        <NotificationCreditCardElement
          v-if="paymentMode === 'embedded' && payingPackage && !selectedCardId" v-show="!prepared && !paymentNeedsRetry"
          ref="cardElement" :amount="payingPackage.priceJpy" @ready="cardReady = $event"
        />
        <div v-if="paymentMode === 'embedded' && payingPackage && !prepared && !paymentNeedsRetry" class="flex flex-wrap gap-2">
          <Button
            type="button" data-testid="credit-verify-purchase" :loading="preparingPurchase"
            :disabled="(!selectedCardId && !cardReady) || finishingPayment"
            @click="preparePurchase(payingPackage.id)"
          >
            {{ t('notificationCredit.verifyPurchase') }}
          </Button>
          <Button type="button" severity="secondary" outlined :disabled="finishingPayment" @click="invalidatePurchase">
            {{ t('payment.purchaseReauth.cancel') }}
          </Button>
        </div>
        <div v-if="paymentNeedsRetry" class="space-y-2">
          <p role="status">{{ t('notificationCredit.paymentCheckNeeded') }}</p>
          <Button type="button" data-testid="credit-retry-payment" :loading="finishingPayment" @click="retryPendingPayment">
            {{ t(checkingPurchaseId === null ? 'notificationCredit.retrySamePurchase' : 'notificationCredit.checkPayment') }}
          </Button>
        </div>
      </section>

      <NotificationCreditSavedCards
        v-if="paymentMode === 'embedded' && purchasingId === null && !paymentNeedsRetry && (savedCardRegistrationEnabled || savedCards.length)"
        :key="orgId" :org-id="orgId" :cards="savedCards" :returning-setup-id="returningSetupId"
        :registration-enabled="savedCardRegistrationEnabled"
        @changed="returningSetupId = null; reloadSavedCards()"
      />

      <!-- ─── セクション3: 購入履歴テーブル ───────────────────────── -->
      <section class="bg-white dark:bg-gray-900 rounded-xl shadow p-6 space-y-4">
        <h2 class="text-lg font-semibold text-gray-800 dark:text-gray-100">
          {{ $t('notificationCredit.historyTitle') }}
        </h2>

        <div v-if="purchases.length === 0" class="py-8 text-center text-gray-400">
          {{ $t('notificationCredit.noHistory') }}
        </div>

        <div v-else class="overflow-x-auto">
          <table class="w-full text-left text-sm">
            <caption class="sr-only">{{ t('notificationCredit.historyTitle') }}</caption>
            <thead class="border-b border-gray-200 dark:border-gray-700">
              <tr>
                <th scope="col" class="p-3">{{ t('notificationCredit.table.paidAt') }}</th>
                <th scope="col" class="p-3">{{ t('notificationCredit.table.packageName') }}</th>
                <th scope="col" class="p-3">{{ t('notificationCredit.table.priceJpy') }}</th>
                <th scope="col" class="p-3">{{ t('notificationCredit.table.credits') }}</th>
                <th scope="col" class="p-3">{{ t('notificationCredit.table.expiresAt') }}</th>
                <th scope="col" class="p-3">{{ t('notificationCredit.table.status') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="purchase in purchases" :key="purchase.id" class="border-b border-gray-200 dark:border-gray-700">
                <td class="p-3 whitespace-nowrap">{{ formatDate(purchase.paidAt) }}</td>
                <td class="p-3">{{ purchase.packageName }}</td>
                <td class="p-3 whitespace-nowrap">¥{{ formatNumber(purchase.priceJpy) }}</td>
                <td class="p-3 whitespace-nowrap">{{ formatNumber(purchase.creditsGranted) }} {{ t('notificationCredit.unit') }}</td>
                <td class="p-3 whitespace-nowrap">{{ formatDate(purchase.expiresAt) }}</td>
                <td class="p-3 whitespace-nowrap">
                  <Tag :severity="statusSeverity(purchase.paymentStatus)" :value="statusLabel(purchase.paymentStatus)" />
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>
  </div>
</template>
