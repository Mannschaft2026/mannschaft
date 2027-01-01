<script setup lang="ts">
const props = defineProps<{
  visible: boolean
  periodText: string
  subject: string
  reason: string
  cancelReservations: boolean
  /** 送信中（応答待ち）。true の間は送信・キャンセル・×・Esc・外側クリックのいずれでも閉じない。 */
  sending?: boolean
  /** 同一日付・時刻の休業を送信済み。追加の送信は禁止せず注意を示す。 */
  duplicatePeriod?: boolean
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  'confirm': []
}>()

const visibleModel = computed({
  get: () => props.visible,
  set: (v: boolean) => {
    // 送信中は閉じさせない（応答が返るまで開いたまま・親が完了後に閉じる）
    if (!v && props.sending) return
    emit('update:visible', v)
  },
})
</script>

<template>
  <Dialog
    v-model:visible="visibleModel"
    :header="$t('emergency_closure.dialog.title')"
    :style="{ width: '420px' }"
    :closable="!sending"
    :close-on-escape="!sending"
    :dismissable-mask="false"
    modal
  >
    <div class="space-y-2 text-sm">
      <p v-if="duplicatePeriod" role="alert" class="rounded-md bg-orange-50 p-3 text-orange-700 dark:bg-orange-900/20 dark:text-orange-400">
        {{ $t('emergency_closure.dialog.duplicate_period_warning') }}
      </p>
      <p>{{ $t('emergency_closure.dialog.confirm_message') }}</p>
      <ul class="mt-2 space-y-1 rounded-md bg-surface-50 p-3 dark:bg-surface-800">
        <li><span class="font-medium">{{ $t('emergency_closure.dialog.label_period') }}:</span> {{ periodText }}</li>
        <li><span class="font-medium">{{ $t('emergency_closure.dialog.label_subject') }}:</span> {{ subject }}</li>
        <li><span class="font-medium">{{ $t('emergency_closure.dialog.label_reason') }}:</span> {{ reason }}</li>
        <li v-if="cancelReservations" class="text-orange-600 dark:text-orange-400">
          {{ $t('emergency_closure.dialog.cancel_warning') }}
        </li>
      </ul>
    </div>
    <template #footer>
      <Button :label="$t('button.cancel')" text :disabled="sending" @click="visibleModel = false" />
      <Button
        :label="$t('emergency_closure.button.send_confirm')"
        icon="pi pi-send"
        severity="danger"
        :loading="sending"
        :disabled="sending"
        @click="emit('confirm')"
      />
    </template>
  </Dialog>
</template>
