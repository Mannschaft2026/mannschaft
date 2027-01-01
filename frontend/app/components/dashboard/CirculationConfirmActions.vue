<script setup lang="ts">
/**
 * 回覧の確認モーダルの操作ボタン（footer）。スキップ確認の往復で入れ替わるボタンへフォーカスを移す。
 */
defineProps<{
  canAct: boolean
  /** 押印もスキップもできないと決まった。 */
  dismissOnly: boolean
  confirmingSkip: boolean
  hasSeal: boolean
  busy: boolean
  stamping: boolean
  skipping: boolean
  /** 押印だけ不可（順番待ち・印鑑の取得中）。 */
  stampBlocked: boolean
}>()

const emit = defineEmits<{
  close: []
  stamp: []
  openSkip: []
  cancelSkip: []
  skip: []
}>()

const root = ref<HTMLElement | null>(null)
const skipMessageId = useId()

async function focusButton(testId: string) {
  await nextTick()
  root.value?.querySelector<HTMLElement>(`[data-testid="${testId}"]`)?.focus()
}

async function onOpenSkip() {
  emit('openSkip')
  await focusButton('circulation-skip-cancel')
}

async function onCancelSkip() {
  emit('cancelSkip')
  await focusButton('circulation-skip-self')
}
</script>

<template>
  <div ref="root" class="flex w-full flex-wrap justify-end gap-2">
    <template v-if="confirmingSkip && canAct">
      <!-- 本文が長くても隠れないよう、確認文はスクロールしない footer に出す。 -->
      <p :id="skipMessageId" data-testid="circulation-skip-message" class="w-full text-left text-sm">
        {{ $t('circulation.detail.skip.confirm_self') }}
      </p>
      <Button
        data-testid="circulation-skip-cancel"
        :aria-describedby="skipMessageId"
        :label="$t('circulation.detail.cancel')"
        severity="secondary"
        :disabled="skipping"
        @click="onCancelSkip"
      />
      <Button
        data-testid="circulation-skip-confirm"
        :aria-describedby="skipMessageId"
        :label="$t('circulation.detail.skip.confirm')"
        :loading="skipping"
        :disabled="busy"
        @click="emit('skip')"
      />
    </template>
    <template v-else>
      <Button
        :label="dismissOnly ? $t('button.close') : $t('button.cancel')"
        severity="secondary"
        :disabled="stamping || skipping"
        @click="emit('close')"
      />
      <Button
        v-if="canAct"
        data-testid="circulation-skip-self"
        :label="$t('circulation.detail.skip.button')"
        severity="secondary"
        :disabled="busy"
        @click="onOpenSkip"
      />
      <Button
        v-if="canAct && hasSeal"
        data-testid="circulation-confirm-submit"
        :label="$t('swipeWidgets.actionRequired.circulationModal.confirm')"
        :loading="stamping"
        :disabled="busy || stampBlocked"
        icon="pi pi-verified"
        @click="emit('stamp')"
      />
    </template>
  </div>
</template>
