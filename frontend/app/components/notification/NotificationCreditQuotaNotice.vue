<script setup lang="ts">
import type { NotificationCreditBalance } from '~/types/notification-credit'

/**
 * 通知クレジットの無料枠の残量と、上限に近い／上限到達（72 時間の猶予後に送信停止）の予告
 * （戦役 CMP-261201-2347 陣 A3-2・マスター裁可 3）。
 *
 * 先行リリースでは決済（クレジット購入）を閉じ、無料枠（組織ごと月 10,000 通）で止める運用にする。
 * 閾値は BE の既存アラート（9,000 通＝90%。`NotificationCreditService`）に合わせる。
 * `purchasable=false`（決済が閉じている）の間は購入を促さず、翌月 1 日に無料枠が戻ることを伝える。
 */
const props = defineProps<{
  balance: NotificationCreditBalance
  /** クレジットを購入できるか（範囲外の閉鎖キーが開いているか）。 */
  purchasable: boolean
}>()

/** 「上限に近い」の閾値（BE の FREE_ALERT_THRESHOLD 9,000 / 10,000 と同じ 90%）。 */
const NEAR_LIMIT_RATIO = 0.9

const { formatDateTime } = useDatetime()
const { locale } = useI18n()

function formatNumber(n: number): string {
  // 桁区切りは表示中のロケールに合わせる。
  return n.toLocaleString(locale.value)
}

const remaining = computed(() => Math.max(0, props.balance.freeQuota - props.balance.freeUsedThisMonth))
const reachedFree = computed(() => props.balance.freeUsedThisMonth >= props.balance.freeQuota)
const nearLimit = computed(() =>
  !reachedFree.value && props.balance.freeUsedThisMonth >= props.balance.freeQuota * NEAR_LIMIT_RATIO,
)
/** 猶予期間（72 時間）を過ぎて送信が止まっているか。 */
const blocked = computed(() => {
  const endsAt = props.balance.gracePeriodEndsAt
  return props.balance.inGracePeriod && endsAt !== null && new Date(endsAt).getTime() <= Date.now()
})
const inGrace = computed(() => props.balance.inGracePeriod && !blocked.value)
/** 無料枠は使い切ったが、クレジット残高で賄えている（送信は止まらない）。 */
const creditsInUse = computed(() => reachedFree.value && !props.balance.inGracePeriod && props.balance.creditBalance > 0)
/** 無料枠を使い切り、次の送信で猶予期間が始まる。 */
const reachedBeforeGrace = computed(() => reachedFree.value && !props.balance.inGracePeriod && props.balance.creditBalance <= 0)

const quotaText = computed(() => formatNumber(props.balance.freeQuota))
const endsAtText = computed(() => props.balance.gracePeriodEndsAt ? formatDateTime(props.balance.gracePeriodEndsAt) : '—')
</script>

<template>
  <div class="space-y-3">
    <p data-testid="quota-remaining" class="text-sm text-surface-600 dark:text-surface-400">
      {{ $t('notificationCredit.quota.remaining', { remaining: formatNumber(remaining), quota: quotaText }) }}
    </p>

    <Message v-if="nearLimit" data-testid="quota-near-limit" severity="warn" :closable="false">
      <p class="font-semibold">{{ $t('notificationCredit.quota.nearLimitTitle') }}</p>
      <p class="text-sm">
        {{ purchasable
          ? $t('notificationCredit.quota.nearLimitBodyPurchasable', { quota: quotaText })
          : $t('notificationCredit.quota.nearLimitBody', { quota: quotaText }) }}
      </p>
    </Message>

    <Message v-if="reachedBeforeGrace" data-testid="quota-reached" severity="error" :closable="false">
      <p class="font-semibold">{{ $t('notificationCredit.quota.reachedTitle') }}</p>
      <p class="text-sm">
        {{ purchasable
          ? $t('notificationCredit.quota.reachedBodyPurchasable')
          : $t('notificationCredit.quota.reachedBody') }}
      </p>
    </Message>

    <Message v-if="creditsInUse" data-testid="quota-credits-in-use" severity="info" :closable="false">
      {{ $t('notificationCredit.quota.creditsInUse') }}
    </Message>

    <Message v-if="inGrace" data-testid="quota-grace" severity="error" :closable="false">
      <p class="font-semibold">{{ $t('notificationCredit.quota.graceTitle') }}</p>
      <p class="text-sm">
        {{ purchasable
          ? $t('notificationCredit.quota.graceBodyPurchasable', { endsAt: endsAtText })
          : $t('notificationCredit.quota.graceBody', { endsAt: endsAtText }) }}
      </p>
    </Message>

    <Message v-if="blocked" data-testid="quota-blocked" severity="error" :closable="false">
      <p class="font-semibold">{{ $t('notificationCredit.quota.blockedTitle') }}</p>
      <p class="text-sm">
        {{ purchasable
          ? $t('notificationCredit.quota.blockedBodyPurchasable')
          : $t('notificationCredit.quota.blockedBody') }}
      </p>
    </Message>
  </div>
</template>
