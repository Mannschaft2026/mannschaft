<script setup lang="ts">
import type { NotificationCreditBalance } from '~/types/notification-credit'

/**
 * 通知を送る画面（確認通知の送信など）に置く、組織の通知クレジット残量と停止予告のパネル
 * （戦役 CMP-261201-2347 陣 A3-2・マスター裁可 3）。
 *
 * 残高 API（`GET /api/v1/organizations/{orgId}/notification-credits/balance`）は組織 ADMIN 専用のため、
 * 呼び出し側が ADMIN のときだけ描画すること。表示は {@link NotificationCreditQuotaNotice} に委ねる。
 * 取得に失敗したときは握りつぶさず、取得できなかった旨を表示する。
 */
const props = defineProps<{
  /** 組織の数値 ID（文字列）。 */
  organizationId: string
}>()

const creditApi = useNotificationCreditApi()
const { isOpen, ensureLoaded } = useExtendedScope()

const balance = ref<NotificationCreditBalance | null>(null)
const failed = ref(false)

async function load() {
  failed.value = false
  try {
    await ensureLoaded()
    const res = await creditApi.getBalance(props.organizationId)
    balance.value = res.data
  } catch (e) {
    console.error('通知クレジット残高の取得に失敗しました', e)
    failed.value = true
  }
}

watch(() => props.organizationId, () => { void load() }, { immediate: true })
</script>

<template>
  <section class="rounded-lg border border-surface-200 p-4 dark:border-surface-700" data-testid="credit-quota-panel">
    <h3 class="mb-2 text-sm font-semibold">{{ $t('notificationCredit.quota.panelTitle') }}</h3>
    <p v-if="failed" class="text-sm text-red-600" data-testid="credit-quota-failed">
      {{ $t('notificationCredit.quota.loadFailed') }}
    </p>
    <NotificationCreditQuotaNotice v-else-if="balance" :balance="balance" :purchasable="isOpen" />
  </section>
</template>
