<script setup lang="ts">
import { extractApiFieldErrors } from '~/utils/apiFieldErrors'
import type { WorkflowTemplateResponse } from '~/types/workflow'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  visible: boolean
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  saved: []
}>()

const { t } = useI18n()
const workflowApi = useWorkflowApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()

const templates = ref<WorkflowTemplateResponse[]>([])
const submitting = ref(false)
const fieldErrors = ref<Record<string, string>>({})
const loadingTemplates = ref(false)
const templateError = ref<unknown>(null)
const templateId = useId()
const titleId = useId()
const valuesId = useId()
const TITLE_MAX = 200
const FORM_FIELDS = ['templateId', 'title', 'fieldValues']

const form = ref({
  templateId: null as number | null,
  title: '',
  fieldValues: '',
})

watch(
  () => props.visible,
  async (visible) => {
    if (visible) {
      resetForm()
      await loadTemplates()
    }
  },
)

async function loadTemplates() {
  loadingTemplates.value = true
  templateError.value = null
  try {
    const res = await workflowApi.listTemplates(props.scopeType, props.scopeId, { size: 100 })
    templates.value = res.data.filter((t) => t.isActive)
  } catch (error) {
    templates.value = []
    templateError.value = error
    handleApiError(error, 'ワークフローテンプレート一覧の取得')
  } finally {
    loadingTemplates.value = false
  }
}

async function submit() {
  // 連打と、保存後に閉じるアニメーション中の再押下で二重に作らない
  if (submitting.value || !props.visible) return
  const errors: Record<string, string> = {}
  const title = form.value.title.trim()
  if (!form.value.templateId) errors.templateId = t('workflow.form.template_required')
  if (!title) errors.title = t('workflow.form.title_required')
  else if (title.length > TITLE_MAX) errors.title = t('workflow.form.title_too_long')
  fieldErrors.value = errors
  if (!form.value.templateId || Object.keys(errors).length > 0) return

  submitting.value = true
  fieldErrors.value = {}

  try {
    await workflowApi.createRequest(props.scopeType, props.scopeId, {
      templateId: form.value.templateId,
      title,
      fieldValues: form.value.fieldValues.trim() || undefined,
    })
    notification.success(t('workflow.form.created'))
    emit('saved')
    close()
  } catch (error) {
    const errors = extractApiFieldErrors(error)
    fieldErrors.value = Object.fromEntries(errors.map((e) => [e.field, e.message]))
    // 欄に出せないエラーは、共通のエラー処理で BE のメッセージを出す
    if (errors.length === 0 || errors.some((e) => !FORM_FIELDS.includes(e.field))) {
      handleApiError(error, 'ワークフロー申請作成')
    }
  } finally {
    submitting.value = false
  }
}

function resetForm() {
  form.value = { templateId: null, title: '', fieldValues: '' }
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
    :header="$t('workflow.common.new_request')"
    :style="{ width: 'min(500px, 95vw)' }"
    modal
    @update:visible="close"
  >
    <div class="flex flex-col gap-4">
      <div>
        <label :for="templateId" class="mb-1 block text-sm font-medium"
          >{{ $t('workflow.form.template') }} <span class="text-red-500">*</span></label
        >
        <Select
          v-model="form.templateId"
          :label-id="templateId"
          :options="templates"
          option-label="name"
          option-value="id"
          overlay-class="w-min max-w-[calc(100vw-2rem)]"
          class="w-full"
          :class="{ 'p-invalid': fieldErrors.templateId }"
          :placeholder="$t('workflow.form.template_placeholder')"
          :loading="loadingTemplates"
        >
          <template #option="{ option }">
            <span class="min-w-0 whitespace-normal [overflow-wrap:anywhere]">{{ option.name }}</span>
          </template>
        </Select>
        <small v-if="fieldErrors.templateId" class="text-red-500">{{
          fieldErrors.templateId
        }}</small>
        <DashboardErrorState v-if="templateError" :error="templateError" show-retry @retry="loadTemplates" />
      </div>

      <div>
        <label :for="titleId" class="mb-1 block text-sm font-medium"
          >{{ $t('workflow.common.title') }} <span class="text-red-500">*</span></label
        >
        <InputText
          :id="titleId"
          v-model="form.title"
          class="w-full"
          :maxlength="TITLE_MAX"
          :invalid="!!fieldErrors.title"
          :placeholder="$t('workflow.form.title_placeholder')"
        />
        <small v-if="fieldErrors.title" class="text-red-500">{{ fieldErrors.title }}</small>
      </div>

      <div>
        <label :for="valuesId" class="mb-1 block text-sm font-medium">{{ $t('workflow.form.values') }}</label>
        <Textarea
          :id="valuesId"
          v-model="form.fieldValues"
          rows="5"
          class="w-full"
          :placeholder="$t('workflow.form.values_placeholder')"
          :invalid="!!fieldErrors.fieldValues"
        />
        <small v-if="fieldErrors.fieldValues" class="text-red-500">{{ fieldErrors.fieldValues }}</small>
      </div>
    </div>

    <template #footer>
      <Button :label="$t('button.cancel')" text @click="close" />
      <Button :label="$t('button.create')" icon="pi pi-check" :loading="submitting" @click="submit" />
    </template>
  </Dialog>
</template>
