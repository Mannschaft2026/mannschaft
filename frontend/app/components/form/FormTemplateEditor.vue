<script setup lang="ts">
import { useForm } from 'vee-validate'
import { toTypedSchema } from '~/utils/toTypedSchema'
import { z } from 'zod'
import type { FormFieldRequest } from '~/types/form'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  templateId?: number
  visible: boolean
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  saved: []
}>()

const formApi = useFormApi()
const notification = useNotification()
const { handleApiError, getFieldErrors } = useErrorHandler()
const { t } = useI18n()
const { invalid: deadlineInvalid, listeners: deadlineListeners, reset: resetDeadlineValidation }
  = useDatePickerManualValidation('yy/mm/dd', { showTime: true })

const submitting = ref(false)
const serverErrors = ref<Record<string, string>>({})
const isEdit = computed(() => !!props.templateId)

const schema = toTypedSchema(
  z.object({
    name: z.string().min(1, { error: () => t('forms.editor.name_required') }),
    description: z.string().default(''),
    requiresApproval: z.boolean().default(false),
    allowEditAfterSubmit: z.boolean().default(false),
    maxSubmissionsPerUser: z.number().min(1, { error: () => t('forms.editor.min_one') }).nullable().default(null),
    deadline: z.date().nullable().default(null),
    targetCount: z.number().min(1, { error: () => t('forms.editor.min_one') }).nullable().default(null),
  }),
)

const { defineField, handleSubmit, errors, resetForm: resetValidation, setValues } = useForm({
  validationSchema: schema,
  initialValues: {
    name: '',
    description: '',
    requiresApproval: false,
    allowEditAfterSubmit: false,
    maxSubmissionsPerUser: null,
    deadline: null,
    targetCount: null,
  },
})

const [name] = defineField('name')
const [description] = defineField('description')
const [requiresApproval] = defineField('requiresApproval')
const [allowEditAfterSubmit] = defineField('allowEditAfterSubmit')
const [maxSubmissionsPerUser] = defineField('maxSubmissionsPerUser')
const [deadline] = defineField('deadline')
const [targetCount] = defineField('targetCount')

const fields = ref<FormFieldRequest[]>([])

const FIELD_TYPES = ['TEXT', 'TEXTAREA', 'NUMBER', 'DATE', 'SELECT', 'CHECKBOX', 'FILE']
const fieldTypeOptions = computed(() => FIELD_TYPES.map(value => ({ label: t(`forms.field_type.${value}`), value })))

watch(
  () => [props.visible, props.templateId],
  async ([visible, templateId]) => {
    if (visible) resetDeadlineValidation()
    if (visible && templateId) {
      try {
        const res = await formApi.getTemplate(props.scopeType, props.scopeId, templateId as number)
        const d = res.data
        setValues({
          name: d.content?.name ?? '',
          description: d.content?.description ?? '',
          requiresApproval: d.workflow?.requiresApproval ?? false,
          allowEditAfterSubmit: d.editPolicy?.allowEditAfterSubmit ?? false,
          maxSubmissionsPerUser: d.editPolicy?.maxSubmissionsPerUser ?? null,
          deadline: d.timeline?.deadline ? new Date(d.timeline.deadline) : null,
          targetCount: d.stats?.targetCount ?? null,
        })
        fields.value = d.fields?.map((f) => ({
          fieldKey: f.fieldKey,
          fieldLabel: f.fieldLabel ?? '',
          fieldType: f.fieldType ?? 'TEXT',
          isRequired: f.isRequired,
          sortOrder: f.sortOrder,
          placeholder: f.placeholder ?? '',
          optionsJson: f.optionsJson ?? '',
        }))
      } catch {
        notification.error(t('forms.load_template_failed'))
      }
    } else if (visible && !templateId) {
      resetForm()
    }
  },
)

function addField() {
  fields.value.push({
    fieldKey: `field_${fields.value.length + 1}`,
    fieldLabel: '',
    fieldType: 'TEXT',
    isRequired: false,
    sortOrder: fields.value.length,
    placeholder: '',
  })
}

function removeField(index: number) {
  fields.value.splice(index, 1)
  fields.value.forEach((f, i) => {
    f.sortOrder = i
  })
}

const submitValidated = handleSubmit(async (values) => {
  if (deadlineInvalid.value) return
  submitting.value = true
  serverErrors.value = {}

  const body = {
    name: values.name.trim(),
    description: values.description.trim() || undefined,
    requiresApproval: values.requiresApproval,
    allowEditAfterSubmit: values.allowEditAfterSubmit,
    maxSubmissionsPerUser: values.maxSubmissionsPerUser || undefined,
    deadline: values.deadline ? values.deadline.toISOString() : undefined,
    targetCount: values.targetCount || undefined,
    fields: fields.value.map((f) => ({
      ...f,
      optionsJson: f.optionsJson || undefined,
      placeholder: f.placeholder || undefined,
    })),
  }

  try {
    if (isEdit.value && props.templateId) {
      await formApi.updateTemplate(props.scopeType, props.scopeId, props.templateId, body)
      notification.success(t('forms.editor.updated'))
    } else {
      await formApi.createTemplate(props.scopeType, props.scopeId, body)
      notification.success(t('forms.editor.created'))
    }
    emit('saved')
    close()
  } catch (error) {
    serverErrors.value = getFieldErrors(error)
    if (Object.keys(serverErrors.value).length === 0) {
      handleApiError(error, isEdit.value ? 'フォームテンプレート更新' : 'フォームテンプレート作成')
    }
  } finally {
    submitting.value = false
  }
})

function submit(event?: Event) {
  if (deadlineInvalid.value) return
  return submitValidated(event)
}

function resetForm() {
  resetDeadlineValidation()
  resetValidation({
    values: {
      name: '',
      description: '',
      requiresApproval: false,
      allowEditAfterSubmit: false,
      maxSubmissionsPerUser: null,
      deadline: null,
      targetCount: null,
    },
  })
  fields.value = []
  serverErrors.value = {}
}

function close() {
  emit('update:visible', false)
  resetForm()
}
</script>

<template>
  <Dialog
    :visible="visible"
    :header="isEdit ? $t('forms.editor.edit_title') : $t('forms.editor.create_title')"
    :style="{ width: '700px' }"
    modal
    @update:visible="close"
  >
    <div class="flex flex-col gap-4">
      <div>
        <label class="mb-1 block text-sm font-medium"
          >{{ $t('forms.column.name') }} <span class="text-red-500">*</span></label
        >
        <InputText
          v-model="name"
          class="w-full"
          :class="{ 'p-invalid': errors.name || serverErrors.name }"
          :placeholder="$t('forms.column.name')"
        />
        <small v-if="errors.name || serverErrors.name" class="text-red-500">{{ errors.name || serverErrors.name }}</small>
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('forms.column.description') }}</label>
        <Textarea v-model="description" rows="2" class="w-full" :placeholder="$t('forms.editor.description_placeholder')" />
      </div>

      <div class="grid grid-cols-1 gap-3 sm:grid-cols-3">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('forms.column.deadline') }}</label>
          <DatePicker
            v-model="deadline"
            show-time
            date-format="yy/mm/dd"
            class="w-full"
            show-icon
            :invalid="deadlineInvalid"
            v-on="deadlineListeners"
          />
          <small v-if="deadlineInvalid" class="text-sm text-red-600" role="alert">{{ t('common.dateTimeInputInvalid') }}</small>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('forms.editor.target_count') }}</label>
          <InputNumber v-model="targetCount" fluid class="w-full" :min="1" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('forms.editor.max_per_user') }}</label>
          <InputNumber v-model="maxSubmissionsPerUser" fluid class="w-full" :min="1" />
        </div>
      </div>

      <div class="flex flex-wrap gap-4">
        <div class="flex items-center gap-2">
          <Checkbox v-model="requiresApproval" :binary="true" input-id="reqApproval" />
          <label for="reqApproval" class="text-sm">{{ $t('forms.editor.requires_approval') }}</label>
        </div>
        <div class="flex items-center gap-2">
          <Checkbox v-model="allowEditAfterSubmit" :binary="true" input-id="allowEdit" />
          <label for="allowEdit" class="text-sm">{{ $t('forms.editor.allow_edit') }}</label>
        </div>
      </div>

      <!-- フィールド定義 -->
      <div>
        <div class="mb-2 flex items-center justify-between">
          <label class="text-sm font-medium">{{ $t('forms.editor.fields') }}</label>
          <Button
            :label="$t('forms.editor.add_field')"
            icon="pi pi-plus"
            size="small"
            outlined
            @click="addField"
          />
        </div>
        <div v-for="(field, index) in fields" :key="index" class="mb-2 rounded border p-3">
          <div class="mb-2 flex items-center justify-between">
            <span class="text-sm font-medium">{{ $t('forms.editor.field_number', { number: index + 1 }) }}</span>
            <Button
              icon="pi pi-trash"
              text
              rounded
              size="small"
              severity="danger"
              @click="removeField(index)"
            />
          </div>
          <div class="grid grid-cols-1 gap-2 sm:grid-cols-3">
            <div>
              <InputText v-model="field.fieldKey" class="w-full" :placeholder="$t('forms.editor.field_key')" />
            </div>
            <div>
              <InputText v-model="field.fieldLabel" class="w-full" :placeholder="$t('forms.editor.field_label')" />
            </div>
            <div>
              <Select
                v-model="field.fieldType"
                :options="fieldTypeOptions"
                option-label="label"
                option-value="value"
                class="w-full"
              />
            </div>
          </div>
          <div class="mt-2 flex flex-wrap items-center gap-4">
            <div class="flex items-center gap-2">
              <Checkbox v-model="field.isRequired" :binary="true" :input-id="`reqField${index}`" />
              <label :for="`reqField${index}`" class="text-xs">{{ $t('forms.editor.required') }}</label>
            </div>
            <InputText v-model="field.placeholder" class="grow basis-40" :placeholder="$t('forms.editor.placeholder')" />
          </div>
        </div>
        <p v-if="fields.length === 0" class="text-sm text-surface-400">
          {{ $t('forms.editor.no_fields') }}
        </p>
      </div>
    </div>

    <template #footer>
      <Button :label="$t('button.cancel')" text @click="close" />
      <Button
        :label="isEdit ? $t('button.update') : $t('button.create')"
        icon="pi pi-check"
        :loading="submitting"
        @click="submit"
      />
    </template>
  </Dialog>
</template>
