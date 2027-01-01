<script setup lang="ts">
import { parseDatePickerDate, toLocalDateString } from '~/utils/localDate'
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
const { t } = useI18n()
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
  projectId: null as number | null,
  milestoneId: null as number | null,
})

const PRIORITIES = ['LOW', 'MEDIUM', 'HIGH', 'URGENT']
const priorityOptions = computed(() => PRIORITIES.map(value => ({ label: t(`todo.priorityValue.${value}`), value })))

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
        form.value.dueDate = parseDatePickerDate(res.data.schedule?.dueDate)
        form.value.startDate = res.data.content?.startDate ?? null
        form.value.dueTime = res.data.schedule?.dueTime ?? null
        form.value.assigneeIds = res.data.assignees.map((a: { userId: number }) => a.userId)
        form.value.projectId = res.data.scope?.projectId ?? null
        form.value.milestoneId = res.data.scope?.milestoneId ?? null
        editLoaded.value = true
      } catch {
        if (current) notification.error(t('todo_page.notice.load_failed'))
      }
    }
  },
  { immediate: true },
)

async function submit() {
  if (submitting.value || dueDateValidation.invalid.value || (isEdit.value && !editLoaded.value)) return
  if (!form.value.title.trim()) {
    fieldErrors.value = { title: t('todo_page.title_required') }
    return
  }

  submitting.value = true
  fieldErrors.value = {}

  const body: Record<string, unknown> = {
    title: form.value.title.trim(),
    description: form.value.description.trim() || undefined,
    priority: form.value.priority,
    dueDate: form.value.dueDate ? toLocalDateString(form.value.dueDate) : undefined,
    assigneeIds: form.value.assigneeIds.length > 0 ? form.value.assigneeIds : undefined,
  }

  try {
    if (isEdit.value && props.todoId) {
      await todoApi.updateTodo(props.scopeType, props.scopeId, props.todoId, {
        ...body,
        // PUT は全項目の置き換え。画面に欄の無い項目も現在値を送り返す
        projectId: form.value.projectId,
        milestoneId: form.value.milestoneId,
        startDate: form.value.startDate,
        dueTime: form.value.dueTime,
      })
      notification.success(t('todo_page.notice.updated'))
    } else {
      await todoApi.createTodo(props.scopeType, props.scopeId, body)
      notification.success(t('todo_page.notice.created'))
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
  form.value = { title: '', description: '', priority: 'MEDIUM', dueDate: null, startDate: null, dueTime: null, assigneeIds: [], projectId: null, milestoneId: null }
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
    :header="isEdit ? $t('todo_page.edit_title') : $t('todo_page.create_title')"
    :style="{ width: '500px' }"
    modal
    @update:visible="close"
  >
    <div class="flex flex-col gap-4">
      <div>
        <label class="mb-1 block text-sm font-medium"
          >{{ $t('todo.field.title') }} <span class="text-red-500">*</span></label
        >
        <InputText
          v-model="form.title"
          class="w-full"
          :class="{ 'p-invalid': fieldErrors.title }"
          :placeholder="$t('todo_page.title_placeholder')"
        />
        <small v-if="fieldErrors.title" class="text-red-500">{{ fieldErrors.title }}</small>
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('todo.field.description') }}</label>
        <Textarea
          v-model="form.description"
          rows="3"
          class="w-full"
          :placeholder="$t('todo_page.description_placeholder')"
        />
      </div>

      <div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('todo.field.priority') }}</label>
          <Select
            v-model="form.priority"
            :options="priorityOptions"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>
        <div>
          <label for="todo-due-date" class="mb-1 block text-sm font-medium">{{ $t('todo.field.dueDate') }}</label>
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
      <Button :label="$t('button.cancel')" text @click="close" />
      <Button
        :label="isEdit ? $t('button.update') : $t('button.create')"
        icon="pi pi-check"
        :loading="submitting"
        :disabled="isEdit && !editLoaded"
        data-testid="team-todo-form-submit"
        @click="submit"
      />
    </template>
  </Dialog>
</template>
