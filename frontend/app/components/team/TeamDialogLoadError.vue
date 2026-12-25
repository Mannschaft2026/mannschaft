<script setup lang="ts">
/**
 * 権限グループのダイアログ内の取得失敗の表示。不変条件: 失敗の表示には、入力を保ったまま再試行できる操作を必ず出す
 * （「閉じるしかない」状態を作らない）。
 */
withDefaults(defineProps<{
  message: string
  testid: string
  retryTestid: string
  severity?: 'error' | 'warn'
}>(), { severity: 'error' })

const emit = defineEmits<{ retry: [] }>()

const { t } = useI18n()
</script>

<template>
  <div class="space-y-2">
    <Message :severity="severity" :data-testid="testid">
      {{ message }}
    </Message>
    <Button type="button" :label="t('loadErrorState.retry')" size="small" outlined :data-testid="retryTestid" @click="emit('retry')" />
  </div>
</template>
