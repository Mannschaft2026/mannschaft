<script setup lang="ts">
const props = defineProps<{
  visible: boolean
  scopeType: string
  scopeId: string
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  triggered: []
}>()

const safetyApi = useSafetyCheckApi()
const notification = useNotification()
const { t } = useI18n()

const submitting = ref(false)
const form = ref({
  title: '',
  description: '',
  isDrill: false,
})

async function submit() {
  if (!form.value.title.trim()) return
  submitting.value = true
  try {
    await safetyApi.triggerSafetyCheck({
      title: form.value.title.trim(),
      message: form.value.description.trim() || undefined,
      scopeType: props.scopeType,
      scopeId: props.scopeId,
      isDrill: form.value.isDrill,
    })
    notification.success(
      form.value.isDrill ? t('safetyCheck.trigger.started_drill') : t('safetyCheck.trigger.started'),
    )
    emit('triggered')
    close()
  } catch {
    notification.error(t('safetyCheck.trigger.failed'))
  } finally {
    submitting.value = false
  }
}

function close() {
  emit('update:visible', false)
  form.value = { title: '', description: '', isDrill: false }
}
</script>

<template>
  <Dialog
    :visible="visible"
    :header="$t('safetyCheck.start')"
    :style="{ width: '450px' }"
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
        <label class="mb-1 block text-sm font-medium"
          >{{ $t('safetyCheck.trigger.name') }} <span class="text-red-500">*</span></label
        >
        <InputText v-model="form.title" class="w-full" :placeholder="$t('safetyCheck.trigger.name_placeholder')" />
      </div>
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('safetyCheck.trigger.details') }}</label>
        <Textarea
          v-model="form.description"
          rows="3"
          class="w-full"
          :placeholder="$t('safetyCheck.trigger.details_placeholder')"
        />
      </div>
      <div class="flex items-center gap-2">
        <ToggleSwitch v-model="form.isDrill" />
        <label class="text-sm">{{ $t('safetyCheck.trigger.drill_mode') }}</label>
      </div>
    </div>
    <template #footer>
      <Button :label="$t('button.cancel')" text @click="close" />
      <Button
        :label="form.isDrill ? $t('safetyCheck.trigger.submit_drill') : $t('safetyCheck.trigger.submit')"
        icon="pi pi-exclamation-triangle"
        severity="danger"
        :loading="submitting"
        @click="submit"
      />
    </template>
  </Dialog>
</template>
