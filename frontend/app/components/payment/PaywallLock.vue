<script setup lang="ts">
/**
 * F08.9 P4b: ペイウォールロック UI コンポーネント。
 *
 * 設計書: docs/features/F08.9_membership_billing_paywall/
 *
 * 役割:
 *   - GateCheckResponse を受け取り、accessible=false のときにロック UI を表示する。
 *   - accessible=true のときは何も表示しない（slot コンテンツが通常表示される）。
 *   - titleHidden=true のときは「このコンテンツは閲覧できません」のシンプルなメッセージのみ表示
 *     （名称・金額・購入導線は一切露出しない — 存在秘匿・404相当）。
 *   - titleHidden=false のときは未払い項目の一覧を表示し、payable=true（閲覧者本人が受益者として購入できる）
 *     項目にだけ「お支払いして閲覧する」ボタンを出す（CMP-261203-1523）。
 *   - payable でない未払い項目があるときは、購入ボタンの代わりに案内文と、任意でスコープ（チーム/組織）の
 *     ページへのリンクを出す（非所属者・純SUPPORTER・非所属の保護者が加入ページで行き止まり／誤購入しないため）。
 *     payable が欠落した応答（旧 BE）は false 扱い（fail-closed）。
 *   - loading=true のときはスケルトンローダーを表示する。
 *
 * セキュリティ:
 *   - titleHidden=true 時は requiredItems を表示しない（BE の存在秘匿方針と整合）。
 *   - 購入ボタンは /payments/subscribe/{paymentItemId} への navigateTo を使用。
 *
 * 親への契約:
 *   - props.loading: ゲートチェック中フラグ（true のときはスケルトン表示）。
 *   - props.gateResult: GateCheckResponse（null の場合はゲートなし=閲覧可として扱う）。
 *   - props.scopeLink: 案内文に添えるスコープのページ URL（null/未指定ならリンクなし）。
 *   - props.scopeKind: scopeLink の種別（'TEAM' → 「チームのページを見る」、'ORGANIZATION' → 「組織のページを見る」）。
 */
import type { GateCheckResponse } from '~/types/payment'

const props = defineProps<{
  /** ゲートチェック中は true（スケルトン表示） */
  loading?: boolean
  /** ペイウォール判定結果（null = ゲートなし = 閲覧可） */
  gateResult: GateCheckResponse | null
  /** 購入できない閲覧者への案内に添えるスコープのページ URL（null = リンクなし） */
  scopeLink?: string | null
  /** scopeLink の種別（リンク文言の出し分け用） */
  scopeKind?: 'TEAM' | 'ORGANIZATION' | null
}>()

const { t } = useI18n()
const { isRouteAvailable, filterAvailable } = useRouteAvailability()

const isLocked = computed<boolean>(() => {
  if (props.loading) return false
  if (!props.gateResult) return false
  return !props.gateResult.accessible
})

const isTitleHidden = computed<boolean>(() => props.gateResult?.titleHidden ?? false)

const unsatisfiedItems = computed(() => {
  if (!props.gateResult) return []
  return props.gateResult.requiredItems.filter((item) => !item.satisfied)
})

// 購入ボタンは遷移先（/payments/subscribe/*）が出せるときだけ出す。閉鎖中（範囲外）は出さない（A4-2）
const payableItems = computed(() =>
  filterAvailable(
    unsatisfiedItems.value.filter((item) => item.payable === true),
    (item) => `/payments/subscribe/${item.paymentItemId}`,
  ),
)

// 購入できる項目があるのに遷移先が出せない（閉鎖中）とき、ボタンの代わりに案内を出す（行き止まりの無言を避ける）
const hasPurchaseClosedItem = computed<boolean>(
  () => unsatisfiedItems.value.some((item) => item.payable === true) && payableItems.value.length === 0,
)

const hasNotPayableItem = computed<boolean>(() =>
  unsatisfiedItems.value.some((item) => item.payable !== true),
)

const scopeLinkLabel = computed<string>(() =>
  props.scopeKind === 'ORGANIZATION'
    ? t('payment.paywall.goToOrganization')
    : t('payment.paywall.goToTeam'),
)

function goToSubscribe(paymentItemId: number) {
  if (!isRouteAvailable(`/payments/subscribe/${paymentItemId}`)) return
  navigateTo(`/payments/subscribe/${paymentItemId}`)
}

function formatAmount(amount: number): string {
  return new Intl.NumberFormat('ja-JP', { style: 'currency', currency: 'JPY' }).format(amount)
}
</script>

<template>
  <!-- ローディング中: スケルトン -->
  <div v-if="loading" class="rounded-lg border border-surface-200 bg-surface-50 p-6 dark:border-surface-700 dark:bg-surface-800">
    <div class="animate-pulse space-y-3">
      <div class="h-4 w-3/4 rounded bg-surface-200 dark:bg-surface-700" />
      <div class="h-4 w-1/2 rounded bg-surface-200 dark:bg-surface-700" />
      <div class="h-10 w-40 rounded bg-surface-200 dark:bg-surface-700" />
    </div>
    <p class="mt-3 text-sm text-surface-400">{{ t('payment.paywall.loading') }}</p>
  </div>

  <!-- ペイウォールロック UI -->
  <div
    v-else-if="isLocked"
    class="rounded-lg border border-amber-200 bg-amber-50 p-6 dark:border-amber-800 dark:bg-amber-950"
    role="region"
    :aria-label="t('payment.paywall.locked')"
  >
    <div class="flex items-start gap-4">
      <span class="text-3xl" aria-hidden="true">🔒</span>
      <div class="flex-1">
        <!-- titleHidden=true: 存在秘匿 — シンプルなメッセージのみ表示 -->
        <template v-if="isTitleHidden">
          <p class="font-semibold text-amber-800 dark:text-amber-200">
            {{ t('payment.paywall.hiddenContent') }}
          </p>
        </template>

        <!-- titleHidden=false: 必要な支払い項目一覧 + 購入ボタン -->
        <template v-else>
          <p class="font-semibold text-amber-800 dark:text-amber-200">
            {{ t('payment.paywall.locked') }}
          </p>

          <ul v-if="unsatisfiedItems.length > 0" class="mt-3 space-y-2">
            <li
              v-for="item in unsatisfiedItems"
              :key="item.paymentItemId"
              class="flex items-center justify-between rounded-md bg-white px-3 py-2 shadow-sm dark:bg-surface-800"
            >
              <span class="text-sm text-surface-700 dark:text-surface-300">
                {{ t('payment.paywall.requiredItem', { name: item.name }) }}
              </span>
              <span class="ml-4 shrink-0 text-sm font-semibold text-surface-900 dark:text-surface-100">
                {{ formatAmount(item.faceAmount) }}
              </span>
            </li>
          </ul>

          <div v-if="payableItems.length > 0" class="mt-4 flex flex-wrap gap-2">
            <Button
              v-for="item in payableItems"
              :key="`btn-${item.paymentItemId}`"
              :label="t('payment.paywall.unlock')"
              icon="pi pi-credit-card"
              class="p-button-warning min-h-11"
              data-testid="paywall-unlock"
              @click="goToSubscribe(item.paymentItemId)"
            />
          </div>

          <p
            v-if="hasPurchaseClosedItem"
            class="mt-4 text-sm text-surface-700 dark:text-surface-300"
            data-testid="paywall-purchase-unavailable"
          >
            {{ t('payment.paywall.purchaseUnavailable') }}
          </p>

          <!-- 購入できない項目がある: 案内文＋スコープのページへのリンク（購入ボタンは出さない） -->
          <div v-if="hasNotPayableItem" class="mt-4 space-y-2" data-testid="paywall-not-payable">
            <p class="text-sm text-surface-700 dark:text-surface-300">
              {{ t('payment.paywall.notPayable') }}
            </p>
            <!-- タップ領域を確保するため共通の Button をリンクとして使う（高さ 44px 以上・min-h-11） -->
            <Button
              v-if="scopeLink"
              as="router-link"
              :to="scopeLink"
              :label="scopeLinkLabel"
              icon="pi pi-arrow-right"
              icon-pos="right"
              severity="secondary"
              outlined
              class="min-h-11"
              data-testid="paywall-scope-link"
            />
          </div>
        </template>
      </div>
    </div>
  </div>

  <!-- 閲覧可（ゲートなし or accessible=true）: slot に委譲 -->
  <slot v-else />
</template>
