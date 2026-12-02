<script setup lang="ts">
import dayjs from 'dayjs'
const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  todoId?: number // 編集時
  visible: boolean
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  saved: []
}>()

const todoApi = useTodoApi()
const notification = useNotification()
const { userTimezone } = useDatetime()
const { handleApiError, getFieldErrors } = useErrorHandler()

const submitting = ref(false)
const fieldErrors = ref<Record<string, string>>({})
const isEdit = computed(() => !!props.todoId)
const dueDateValidation = useDatePickerManualValidation('yy/mm/dd')
const editLoaded = ref(false)

const form = ref({
  title: '',
  description: '',
  priority: 'MEDIUM' as string,
  dueDate: null as Date | null,
  startDate: null as string | null,
  dueTime: null as string | null,
  assigneeIds: [] as number[],
})

const priorityOptions = [
  { label: '低', value: 'LOW' },
  { label: '中', value: 'MEDIUM' },
  { label: '高', value: 'HIGH' },
  { label: '緊急', value: 'URGENT' },
]

// 編集時にデータ読み込み
watch(
  () => [props.visible, props.todoId, props.scopeType, props.scopeId] as const,
  async ([visible, todoId, scopeType, scopeId], _, onCleanup) => {
    editLoaded.value = false
    resetForm()
    if (visible && todoId) {
      let current = true
      onCleanup(() => { current = false })
      try {
        const res = await todoApi.getTodo(scopeType, scopeId, todoId)
        if (!current) return
        form.value.title = res.data.content?.title ?? ''
        form.value.description = res.data.content?.description ?? ''
        form.value.priority = res.data.priority ?? 'MEDIUM'
        form.value.dueDate = res.data.schedule?.dueDate ? new Date(res.data.schedule.dueDate) : null
        form.value.startDate = res.data.content?.startDate ?? null
        form.value.dueTime = res.data.schedule?.dueTime ?? null
        form.value.assigneeIds = res.data.assignees.map((a: { userId: number }) => a.userId)
        editLoaded.value = true
      } catch {
        if (current) notification.error('TODO情報の取得に失敗しました')
      }
    }
  },
  { immediate: true },
)

async function submit() {
  if (submitting.value || dueDateValidation.invalid.value || (isEdit.value && !editLoaded.value)) return
  if (!form.value.title.trim()) {
    fieldErrors.value = { title: 'タイトルは必須です' }
    return
  }

  submitting.value = true
  fieldErrors.value = {}

  const body: Record<string, unknown> = {
    title: form.value.title.trim(),
    description: form.value.description.trim() || undefined,
    priority: form.value.priority,
    dueDate: form.value.dueDate ? dayjs(form.value.dueDate).tz(userTimezone.value).format('YYYY-MM-DD') : undefined,
    assigneeIds: form.value.assigneeIds.length > 0 ? form.value.assigneeIds : undefined,
  }

  try {
    if (isEdit.value && props.todoId) {
      await todoApi.updateTodo(props.scopeType, props.scopeId, props.todoId, {
        ...body,
        startDate: form.value.startDate,
        dueTime: form.value.dueTime,
      })
      notification.success('TODOを更新しました')
    } else {
      await todoApi.createTodo(props.scopeType, props.scopeId, body)
      notification.success('TODOを作成しました')
    }
    emit('saved')
    close()
  } catch (error) {
    fieldErrors.value = getFieldErrors(error)
    if (Object.keys(fieldErrors.value).length === 0) {
      handleApiError(error, isEdit.value ? 'TODO更新' : 'TODO作成')
    }
  } finally {
    submitting.value = false
  }
}

function resetForm() {
  form.value = { title: '', description: '', priority: 'MEDIUM', dueDate: null, startDate: null, dueTime: null, assigneeIds: [] }
  dueDateValidation.reset()
  fieldErrors.value = {}
}

function close() {
  emit('update:visible', false)
  resetForm()
}
</script>

<template>
  <Dialog
    :visible="visible"
    :header="isEdit ? 'TODOを編集' : 'TODOを作成'"
    :style="{ width: '500px' }"
    modal
    @update:visible="close"
  >
    <div class="flex flex-col gap-4">
      <div>
        <label class="mb-1 block text-sm font-medium"
          >タイトル <span class="text-red-500">*</span></label
        >
        <InputText
          v-model="form.title"
          class="w-full"
          :class="{ 'p-invalid': fieldErrors.title }"
          placeholder="TODOのタイトル"
        />
        <small v-if="fieldErrors.title" class="text-red-500">{{ fieldErrors.title }}</small>
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">説明</label>
        <Textarea
          v-model="form.description"
          rows="3"
          class="w-full"
          placeholder="詳細な説明（任意）"
        />
      </div>

      <div class="grid grid-cols-2 gap-3">
        <div>
          <label class="mb-1 block text-sm font-medium">優先度</label>
          <Select
            v-model="form.priority"
            :options="priorityOptions"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>
        <div>
          <label for="todo-due-date" class="mb-1 block text-sm font-medium">期限</label>
          <DatePicker
            v-model="form.dueDate"
            input-id="todo-due-date"
            date-format="yy/mm/dd"
            class="w-full"
            show-icon
            :invalid="dueDateValidation.invalid.value"
            v-on="dueDateValidation.listeners"
          />
          <small v-if="dueDateValidation.invalid.value" class="mt-1 block text-sm text-red-600" role="alert">
            {{ $t('common.dateInputInvalid') }}
          </small>
        </div>
      </div>
    </div>

    <template #footer>
      <Button label="キャンセル" text @click="close" />
      <Button
        :label="isEdit ? '更新' : '作成'"
        icon="pi pi-check"
        :loading="submitting"
        :disabled="isEdit && !editLoaded"
        data-testid="team-todo-form-submit"
        @click="submit"
      />
    </template>
  </Dialog>
</template>
