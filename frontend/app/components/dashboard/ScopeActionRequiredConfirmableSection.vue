<script setup lang="ts">
/**
 * チーム／組織パネルの「要対応」の確認通知の区分（CMP-261002-1602 AC2-9）。
 *
 * 受信者向けの一覧画面は無いので、区分の見出しは遷移しない。
 * 項目を押すと受信者の確認画面 /confirmations/{id} へ移る（AC2-4）。確認するとそこで消え、
 * ダッシュボードへ戻ったときの再取得で件数も減る。
 * BE が返す項目は先頭の数件だけなので、残りがあるときは統合インボックス（/inbox）への導線を出す。
 */
import type { ConfirmableActionItem } from '~/types/dashboard-scope'
import { ACTION_REQUIRED_KIND_ICON, confirmationDetailPath } from '~/utils/confirmableReceiver'

const props = defineProps<{
  unconfirmedCount: number
  items: ConfirmableActionItem[]
}>()

const hasMore = computed(() => props.unconfirmedCount > props.items.length)
</script>

<template>
  <div>
    <p class="flex w-full items-center justify-between text-sm font-medium">
      <span><i :class="ACTION_REQUIRED_KIND_ICON.CONFIRMABLE" class="mr-2" />{{ $t('swipeWidgets.actionRequired.confirmable') }}</span>
      <span class="text-surface-500">
        {{ $t('swipeWidgets.actionRequired.unconfirmed', { count: unconfirmedCount }) }}
      </span>
    </p>
    <ul class="mt-1 ml-6 list-none text-xs text-surface-500">
      <li v-for="item in items" :key="item.id">
        <button
          type="button"
          class="w-full truncate text-left hover:text-primary"
          :data-testid="`action-required-confirmable-${item.id}`"
          @click="navigateTo(confirmationDetailPath(item.id))"
        >
          {{ item.title }}
        </button>
      </li>
    </ul>
    <button
      v-if="hasMore"
      type="button"
      class="mt-1 ml-6 text-xs text-primary hover:underline"
      data-testid="action-required-confirmable-view-all"
      @click="navigateTo('/inbox')"
    >
      {{ $t('swipeWidgets.actionRequired.confirmableViewAll') }}
      <i class="pi pi-chevron-right ml-1 text-xs" />
    </button>
  </div>
</template>
