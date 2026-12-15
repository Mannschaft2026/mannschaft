<script setup lang="ts">
import type { NotificationCreditBalance, NotificationCreditPurchase } from '~/types/notification-credit'
import { b64urlToBuf, bufToB64url } from '~/utils/webauthn'
import { parseApiError } from '~/utils/apiError'

definePageMeta({ layout: 'organization', middleware: ['auth', 'org-role-guard'] })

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
const purchasingId = ref<number | null>(null)
const loading = ref(false)

// ─── 初期ロード ─────────────────────────────────────────────
async function resolveOrgId(): Promise<string> {
  if (orgId.value) return orgId.value
  const response = await orgApi.getOrganization(orgSlug.value)
  const numericId = Number(response.data.numericId)
  if (!Number.isSafeInteger(numericId) || numericId <= 0) throw new Error('organization_numeric_id_missing')
  orgName.value = response.data.basicInfo?.name ?? orgSlug.value
  orgId.value = String(numericId)
  return orgId.value
}

async function fetchAll() {
  loading.value = true
  try {
    const [id] = await Promise.all([resolveOrgId(), ensureLoaded()])
    const [balanceRes, purchasesRes] = await Promise.all([
      creditApi.getBalance(id),
      creditApi.listPurchases(id),
    ])
    balance.value = balanceRes.data
    purchases.value = purchasesRes.data
    // 閉鎖中（決済無効）は購入導線を出さないため、パッケージ一覧を呼ばない（BE も 403 FEATURE_GATE_001 で閉じている）。
    packages.value = purchasable.value ? (await creditApi.listPackages()).data : []
  } catch (e) {
    console.error('通知クレジット情報の取得失敗', e)
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  await fetchAll()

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

// ─── 購入処理 ────────────────────────────────────────────────
type Prepared = Awaited<ReturnType<typeof creditApi.prepare>>['data']
const prepared = ref<Prepared | null>(null)
let generation = 0
let checkoutStarted = false
const passkeyAvailable = computed(() => import.meta.client && !!window.PublicKeyCredential && !!navigator.credentials)
const selectedPackage = computed(() => packages.value.find(pkg => pkg.id === prepared.value?.packageId))
function invalidatePurchase() {
  generation++
  prepared.value = null
  purchasingId.value = null
  checkoutStarted = false
}
watch(() => route.params.slug, () => { invalidatePurchase(); orgId.value = ''; orgName.value = '' }, { flush: 'sync' })
onBeforeUnmount(invalidatePurchase)
function transaction() {
  const p = prepared.value
  if (!p) throw new Error('purchase_not_prepared')
  return { packageId: p.packageId, transactionId: p.transactionId }
}
function purchaseErrorMessage(error: unknown): string {
  const apiError = parseApiError(error)
  return apiError.code === 'PAYMENT_APPROVAL_001' && apiError.message
    ? apiError.message
    : t('notificationCredit.checkoutFailed')
}
async function handlePurchase(packageId: number) {
  if (purchasingId.value !== null || !orgId.value) return
  purchasingId.value = packageId
  const current = ++generation
  const id = orgId.value
  try {
    const res = await creditApi.prepare(id, packageId)
    if (current !== generation || id !== orgId.value) return
    const p = res.data
    if (String(p.organizationId) !== id || p.packageId !== packageId || p.currency !== 'JPY' || !Number.isSafeInteger(p.amount) || p.amount < 0 || !p.transactionId) throw new Error('invalid_purchase_snapshot')
    prepared.value = p
  } catch (e) {
    if (current !== generation) return
    console.error('購入準備失敗', e)
    toast.add({ severity: 'error', summary: purchaseErrorMessage(e), life: 3000 })
    invalidatePurchase()
  }
}
async function authenticatePasskey(): Promise<boolean> {
  const current = generation
  const id = orgId.value
  const tx = transaction()
  const begin = (await creditApi.passkeyBegin(id, tx)).data
  if (current !== generation) return false
  const credential = await navigator.credentials.get({ publicKey: {
    challenge: b64urlToBuf(begin.challenge), rpId: begin.rpId, timeout: begin.timeout,
    userVerification: 'required',
    allowCredentials: begin.allowCredentials.map(id => ({ type: 'public-key' as const, id: b64urlToBuf(id) })),
  } }) as PublicKeyCredential | null
  if (!credential || current !== generation) return false
  const assertion = credential.response as AuthenticatorAssertionResponse
  await creditApi.passkeyComplete(id, tx, {
    credentialId: bufToB64url(credential.rawId), authenticatorData: bufToB64url(assertion.authenticatorData),
    clientDataJson: bufToB64url(assertion.clientDataJSON), signature: bufToB64url(assertion.signature),
    signCount: new DataView(assertion.authenticatorData).getUint32(33, false),
  })
  return current === generation
}
async function sendEmailCode() { await creditApi.emailSend(orgId.value, transaction()) }
async function authenticateEmail(code: string) {
  const current = generation
  await creditApi.emailVerify(orgId.value, transaction(), code)
  return current === generation
}
async function finishPurchase() {
  if (!prepared.value || checkoutStarted) return
  checkoutStarted = true
  const current = generation
  const id = orgId.value
  const tx = transaction()
  try {
    const res = await creditApi.createCheckout(id, tx.packageId, tx.transactionId)
    if (current === generation && id === orgId.value) window.location.href = res.data.checkoutUrl
  } catch (e) {
    if (current !== generation) return
    console.error('Checkout 作成失敗', e)
    toast.add({ severity: 'error', summary: purchaseErrorMessage(e), life: 3000 })
    invalidatePurchase()
  }
}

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

function statusColor(status: NotificationCreditPurchase['paymentStatus']): string {
  const map: Record<string, string> = {
    PENDING: 'yellow',
    PAID: 'green',
    CANCELLED: 'gray',
    REFUNDED: 'orange',
  }
  return map[status] ?? 'gray'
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
      :open="!!prepared" :organization="orgName" :item="selectedPackage?.name ?? ''"
      :amount="`¥${formatNumber(prepared?.amount ?? 0)}`" :passkey-available="passkeyAvailable" :email-available="true"
      :authenticate-passkey="authenticatePasskey" :send-email-code="sendEmailCode" :authenticate-email="authenticateEmail"
      @cancel="invalidatePurchase" @authenticated="finishPurchase"
    />

    <!-- ローディング中 -->
    <div v-if="loading" class="flex justify-center py-12">
      <UIcon name="i-heroicons-arrow-path" class="animate-spin w-8 h-8 text-gray-400" />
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
          <UIcon name="i-heroicons-credit-card" class="w-5 h-5 text-primary-500" />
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
              <UButton
                block
                data-testid="credit-purchase-button"
                color="primary"
                :loading="purchasingId === pkg.id"
                :disabled="purchasingId !== null"
                @click="handlePurchase(pkg.id)"
              >
                {{ $t('notificationCredit.purchaseButton') }}
              </UButton>
            </div>
          </div>
        </div>
      </section>

      <!-- ─── セクション3: 購入履歴テーブル ───────────────────────── -->
      <section class="bg-white dark:bg-gray-900 rounded-xl shadow p-6 space-y-4">
        <h2 class="text-lg font-semibold text-gray-800 dark:text-gray-100">
          {{ $t('notificationCredit.historyTitle') }}
        </h2>

        <div v-if="purchases.length === 0" class="py-8 text-center text-gray-400">
          {{ $t('notificationCredit.noHistory') }}
        </div>

        <UTable
          v-else
          :rows="purchases"
          :columns="[
            { key: 'paidAt', label: $t('notificationCredit.table.paidAt') },
            { key: 'packageName', label: $t('notificationCredit.table.packageName') },
            { key: 'priceJpy', label: $t('notificationCredit.table.priceJpy') },
            { key: 'creditsGranted', label: $t('notificationCredit.table.credits') },
            { key: 'expiresAt', label: $t('notificationCredit.table.expiresAt') },
            { key: 'paymentStatus', label: $t('notificationCredit.table.status') },
          ]"
        >
          <template #paidAt-data="{ row }">
            {{ formatDate(row.paidAt) }}
          </template>
          <template #priceJpy-data="{ row }">
            ¥{{ formatNumber(row.priceJpy) }}
          </template>
          <template #creditsGranted-data="{ row }">
            {{ formatNumber(row.creditsGranted) }} {{ $t('notificationCredit.unit') }}
          </template>
          <template #expiresAt-data="{ row }">
            {{ formatDate(row.expiresAt) }}
          </template>
          <template #paymentStatus-data="{ row }">
            <UBadge :color="statusColor(row.paymentStatus)" size="sm">
              {{ statusLabel(row.paymentStatus) }}
            </UBadge>
          </template>
        </UTable>
      </section>
    </template>
  </div>
</template>
