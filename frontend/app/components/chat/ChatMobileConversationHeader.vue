<script setup lang="ts">
import type { ChatChannelResponse } from '~/types/chat'
import { resolveChannelDisplayName } from '~/utils/chat/channelDisplayName'

/**
 * 狭い幅（768px 未満）の会話ビューの上に出す「一覧へ戻る」ボタンとチャンネル名の帯。
 * チャット領域固有の導線で、PageHeader の汎用戻るとは別物。
 */
const props = defineProps<{
  channel: ChatChannelResponse
}>()

const emit = defineEmits<{
  back: []
}>()

const { t } = useI18n()
const channelName = computed(() => resolveChannelDisplayName(props.channel, t('chat.unnamedChannel')))
</script>

<template>
  <div class="flex items-center gap-2 border-b border-surface-200 px-2 py-1.5 dark:border-surface-700">
    <Button
      icon="pi pi-arrow-left"
      :aria-label="$t('chat.mobile.backToList')"
      text
      rounded
      size="small"
      @click="emit('back')"
    />
    <span class="min-w-0 truncate text-sm font-semibold">{{ channelName }}</span>
  </div>
</template>
