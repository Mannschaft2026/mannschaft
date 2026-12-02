<script setup lang="ts">
import dayjs from 'dayjs'
import type { QuickMemoResponse, ConvertToTodoRequest } from '~/types/quickMemo'

const props = defineProps<{
  memo: QuickMemoResponse
}>()

const visible = defineModel<boolean>('visible', { required: true })
const emit = defineEmits<{ converted: [todoId: number] }>()

const { t } = useI18n()
const notification = useNotification()
const memoApi = useQuickMemoApi()
const { userTimezone } = useDatetime()

const form = ref<ConvertToTodoRequest>({
  priority: 'MEDIUM',
  dueDate: undefined,
  projectId: undefined,
})
const loading = ref(false)
const dueDateObj = ref<Date | null>(null)
const dueDateValidation = useDatePickerManualValidation('yy-mm-dd')

const priorityOptions = [
  { label: t('todo.priorityValue.URGENT'), value: 'URGENT' },
  { label: t('todo.priorityValue.HIGH'), value: 'HIGH' },
  { label: t('todo.priorityValue.MEDIUM'), value: 'MEDIUM' },
  { label: t('todo.priorityValue.LOW'), value: 'LOW' },
]

function toLocalDateStr(d: Date): string {
  return dayjs(d).tz(userTimezone.value).format('YYYY-MM-DD')
}

async function submit() {
  if (loading.value || dueDateValidation.invalid.value) return
  loading.value = true
  try {
    const body: ConvertToTodoRequest = {
      priority: form.value.priority,
      dueDate: dueDateObj.value ? toLocalDateStr(dueDateObj.value) : undefined,
    }
    const res = await memoApi.convertToTodo(props.memo.id, body)
    visible.value = false
    notification.success(t('quick_memo.convert_modal.success'))
    emit('converted', res.data.todoId)
  } catch {
    notification.error(t('quick_memo.convert_modal.error'))
  } finally {
    loading.value = false
  }
}

function resetForm() {
  form.value = { priority: 'MEDIUM', dueDate: undefined, projectId: undefined }
  dueDateObj.value = null
  dueDateValidation.reset()
}
</script>

<template>
  <Dialog
    v-model:visible="visible"
    :header="t('quick_memo.convert_modal.title')"
    modal
    class="w-full max-w-lg"
    @hide="resetForm"
  >
    <!-- メモ内容プレビュー（タイトル・本文はそのまま継承） -->
    <div class="mb-4 rounded-lg bg-surface-100 p-3 text-sm dark:bg-surface-700">
      <p class="font-medium">{{ memo.title }}</p>
      <p v-if="memo.body" class="mt-1 line-clamp-2 text-surface-500">{{ memo.body }}</p>
    </div>

    <div class="space-y-4">
      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('quick_memo.convert_modal.priority') }}</label>
        <Select
          v-model="form.priority"
          :options="priorityOptions"
          option-label="label"
          option-value="value"
          class="w-full"
        />
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('quick_memo.convert_modal.due_date') }}</label>
        <DatePicker
          v-model="dueDateObj"
          :min-date="new Date()"
          date-format="yy-mm-dd"
          class="w-full"
          :invalid="dueDateValidation.invalid.value"
          v-on="dueDateValidation.listeners"
        />
        <small v-if="dueDateValidation.invalid.value" class="mt-1 block text-sm text-red-600" role="alert">
          {{ t('common.dateInputInvalid') }}
        </small>
      </div>
    </div>

    <template #footer>
      <Button :label="t('button.cancel')" severity="secondary" @click="visible = false" />
      <Button
        :label="t('quick_memo.convert_modal.submit')"
        :loading="loading"
        @click="submit"
      />
    </template>
  </Dialog>
</template>
