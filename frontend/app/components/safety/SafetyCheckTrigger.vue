<script setup lang="ts">
const props = defineProps<{
  visible: boolean
  scopeType: 'TEAM' | 'ORGANIZATION'
  /** 数値の内部 ID（BE は slug を受け付けない）。 */
  scopeId: number
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  /** 発動した安否確認の ID。 */
  triggered: [checkId: number]
}>()

const safetyApi = useSafetyCheckApi()
const notification = useNotification()
const { t } = useI18n()
const { notifyFailure } = useSafetyCheckFailure()

const submitting = ref(false)
const titleMissing = ref(false)
const form = ref({
  title: '',
  description: '',
  isDrill: false,
})

async function submit() {
  titleMissing.value = !form.value.title.trim()
  if (titleMissing.value || submitting.value) return
  submitting.value = true
  try {
    const { data } = await safetyApi.triggerSafetyCheck({
      title: form.value.title.trim(),
      message: form.value.description.trim() || undefined,
      scopeType: props.scopeType,
      scopeId: props.scopeId,
      isDrill: form.value.isDrill,
    })
    notification.success(
      form.value.isDrill ? t('safetyCheck.trigger.started_drill') : t('safetyCheck.trigger.started'),
    )
    emit('triggered', data.id)
    close()
  } catch (error) {
    // 緊急時に書き直しを強いないよう、入力は残したままダイアログを開いておく
    notifyFailure(error, 'safetyCheck.trigger.failed')
  } finally {
    submitting.value = false
  }
}

function close() {
  emit('update:visible', false)
  form.value = { title: '', description: '', isDrill: false }
  titleMissing.value = false
}
</script>

<template>
  <Dialog
    :visible="visible"
    :header="$t('safetyCheck.start')"
    :style="{ width: '450px', maxWidth: 'calc(100vw - 2rem)' }"
    :closable="!submitting"
    :close-on-escape="!submitting"
    modal
    @update:visible="close"
  >
    <div class="flex flex-col gap-4">
      <div
        class="rounded-lg border border-red-200 bg-red-50 p-3 dark:border-red-800 dark:bg-red-900/20"
      >
        <p class="text-sm font-medium text-red-700 dark:text-red-300">
          <i class="pi pi-exclamation-triangle mr-1" />
          {{ $t('safetyCheck.trigger.warning') }}
        </p>
      </div>
      <div>
        <label for="safety-trigger-title" class="mb-1 block text-sm font-medium"
          >{{ $t('safetyCheck.trigger.name') }} <span class="text-red-500">*</span></label
        >
        <InputText
          id="safety-trigger-title"
          v-model="form.title"
          class="w-full"
          maxlength="200"
          :invalid="titleMissing"
          :aria-describedby="titleMissing ? 'safety-trigger-title-error' : undefined"
          :placeholder="$t('safetyCheck.trigger.name_placeholder')"
          data-testid="safety-trigger-title"
          @update:model-value="titleMissing = false"
        />
        <small
          v-if="titleMissing"
          id="safety-trigger-title-error"
          class="mt-1 block text-red-600 dark:text-red-400"
          role="alert"
          data-testid="safety-trigger-title-error"
        >{{ $t('safetyCheck.trigger.title_required') }}</small>
      </div>
      <div>
        <label for="safety-trigger-message" class="mb-1 block text-sm font-medium">{{ $t('safetyCheck.trigger.details') }}</label>
        <Textarea
          id="safety-trigger-message"
          v-model="form.description"
          rows="3"
          class="w-full"
          maxlength="1000"
          :placeholder="$t('safetyCheck.trigger.details_placeholder')"
          data-testid="safety-trigger-message"
        />
      </div>
      <div class="flex items-center gap-2">
        <ToggleSwitch v-model="form.isDrill" input-id="safety-trigger-drill" data-testid="safety-trigger-drill" />
        <label for="safety-trigger-drill" class="text-sm">{{ $t('safetyCheck.trigger.drill_mode') }}</label>
      </div>
    </div>
    <template #footer>
      <Button :label="$t('button.cancel')" text :disabled="submitting" @click="close" />
      <Button
        :label="form.isDrill ? $t('safetyCheck.trigger.submit_drill') : $t('safetyCheck.trigger.submit')"
        icon="pi pi-exclamation-triangle"
        severity="danger"
        :loading="submitting"
        data-testid="safety-trigger-submit"
        @click="submit"
      />
    </template>
  </Dialog>
</template>
