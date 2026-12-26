<script setup lang="ts">
import { parseDatePickerDate, toLocalDateString } from '~/utils/localDate'
import { z } from 'zod'
import type { FormFieldResponse, FormTemplateResponse, SubmissionValueRequest } from '~/types/form'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  templateId: number
  submissionId?: number
  visible: boolean
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  saved: []
}>()

const formApi = useFormApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { t } = useI18n()
const dateValidations = new Map<string, ReturnType<typeof useDatePickerManualValidation>>()
function dateValidation(key: string) {
  let validation = dateValidations.get(key)
  if (!validation) {
    validation = useDatePickerManualValidation('yy-mm-dd')
    dateValidations.set(key, validation)
  }
  return validation
}

const template = ref<FormTemplateResponse | null>(null)
const submitting = ref(false)
const loading = ref(false)
const submitImmediately = ref(false)
const fieldErrors = ref<Record<string, string>>({})

// フィールド値
const fieldValues = ref<
  Record<string, { textValue: string; numberValue: number | null; dateValue: Date | null }>
>({})

const isEdit = computed(() => !!props.submissionId)

function buildValidationSchema(fields: FormFieldResponse[]) {
  const shape: Record<string, z.ZodTypeAny> = {}
  for (const field of fields) {
    const label = field.fieldLabel || field.fieldKey
    if (field.fieldType === 'NUMBER') {
      shape[field.fieldKey] = field.isRequired
        ? z.number({ error: (issue) => issue.input == null ? t('forms.answer.required', { label }) : undefined }).min(0, t('forms.answer.required', { label }))
        : z.number().nullable()
    } else if (field.fieldType === 'DATE') {
      shape[field.fieldKey] = field.isRequired
        ? z.date({ error: (issue) => issue.input == null ? t('forms.answer.required', { label }) : undefined })
        : z.date().nullable()
    } else {
      shape[field.fieldKey] = field.isRequired
        ? z.string().min(1, t('forms.answer.required', { label }))
        : z.string()
    }
  }
  return z.object(shape)
}

function validateFields(): boolean {
  if (!template.value) return false
  fieldErrors.value = {}
  for (const field of template.value.fields ?? []) {
    if (field.fieldType === 'DATE' && dateValidation(field.fieldKey).invalid.value) {
      fieldErrors.value[field.fieldKey] = t('common.dateInputInvalid')
    }
  }
  if (Object.keys(fieldErrors.value).length) return false

  const schema = buildValidationSchema(template.value.fields ?? [])
  const data: Record<string, string | number | Date | null> = {}
  for (const field of template.value.fields ?? []) {
    const val = fieldValues.value[field.fieldKey]
    if (field.fieldType === 'NUMBER') {
      data[field.fieldKey] = val?.numberValue ?? null
    } else if (field.fieldType === 'DATE') {
      data[field.fieldKey] = val?.dateValue ?? null
    } else {
      data[field.fieldKey] = val?.textValue ?? ''
    }
  }

  const result = schema.safeParse(data)
  if (!result.success) {
    for (const issue of result.error.issues) {
      const key = issue.path[0]
      if (typeof key === 'string') {
        fieldErrors.value[key] = issue.message
      }
    }
    return false
  }
  return true
}

/** 後から始めた読み込みだけを反映する（閉じて別のテンプレートを開いた直後の、遅い応答の上書きを防ぐ）。 */
let loadSeq = 0

watch(
  () => [props.visible, props.templateId] as const,
  async ([visible]) => {
    if (!visible) return
    const seq = ++loadSeq
    // 取得に失敗しても前のテンプレートを出したままにしない
    template.value = null
    loading.value = true
    try {
      const res = await formApi.getTemplate(props.scopeType, props.scopeId, props.templateId)
      if (seq !== loadSeq) return
      template.value = res.data
      initFieldValues(res.data.fields ?? [])

      if (props.submissionId) {
        const subRes = await formApi.getSubmission(
          props.scopeType,
          props.scopeId,
          props.submissionId,
        )
        if (seq !== loadSeq) return
        for (const val of subRes.data.values) {
          fieldValues.value[val.fieldKey] = {
            textValue: val.textValue ?? '',
            numberValue: val.numberValue ?? null,
            dateValue: parseDatePickerDate(val.dateValue),
          }
        }
      }
    } catch {
      if (seq === loadSeq) notification.error(t('forms.load_template_failed'))
    } finally {
      if (seq === loadSeq) loading.value = false
    }
  },
  // 画面はカードを押した時点で visible=true のまま新規マウントするため、初回も読み込む
  { immediate: true },
)

function initFieldValues(fields: FormFieldResponse[]) {
  dateValidations.clear()
  fieldValues.value = {}
  fieldErrors.value = {}
  for (const field of fields) {
    fieldValues.value[field.fieldKey] = { textValue: '', numberValue: null, dateValue: null }
  }
}

function getFieldValue(fieldKey: string) {
  if (!fieldValues.value[fieldKey]) {
    fieldValues.value[fieldKey] = { textValue: '', numberValue: null, dateValue: null }
  }
  return fieldValues.value[fieldKey]!
}

async function submit() {
  if (!template.value) return
  if (!validateFields()) return

  submitting.value = true

  const values: SubmissionValueRequest[] = (template.value.fields ?? []).map((field) => {
    const val = fieldValues.value[field.fieldKey] ?? { textValue: '', numberValue: null, dateValue: null }
    return {
      fieldKey: field.fieldKey,
      fieldType: field.fieldType ?? 'TEXT',
      textValue: val.textValue,
      numberValue: val.numberValue ?? undefined,
      dateValue: val.dateValue ? toLocalDateString(val.dateValue) : undefined,
    }
  })

  try {
    if (isEdit.value && props.submissionId) {
      await formApi.updateSubmission(props.scopeType, props.scopeId, props.submissionId, {
        submitImmediately: submitImmediately.value,
        values,
      })
      notification.success(t('forms.answer.updated'))
    } else {
      await formApi.createSubmission(props.scopeType, props.scopeId, {
        templateId: props.templateId,
        submitImmediately: submitImmediately.value,
        values,
      })
      notification.success(t('forms.answer.submitted'))
    }
    emit('saved')
    close()
  } catch (error) {
    handleApiError(error, isEdit.value ? 'フォーム回答更新' : 'フォーム回答送信')
  } finally {
    submitting.value = false
  }
}

function close() {
  dateValidations.clear()
  emit('update:visible', false)
  fieldValues.value = {}
  fieldErrors.value = {}
  submitImmediately.value = false
}
</script>

<template>
  <Dialog
    :visible="visible"
    :header="isEdit ? $t('forms.answer.edit_title') : $t('forms.answer.submit_title')"
    :style="{ width: '600px' }"
    modal
    @update:visible="close"
  >
    <div v-if="loading" class="flex items-center justify-center py-8">
      <LoadingBounce />
    </div>

    <div v-else-if="template" class="flex flex-col gap-4">
      <div
        v-if="template.content?.description"
        class="rounded bg-surface-100 p-3 text-sm dark:bg-surface-800"
      >
        {{ template.content.description }}
      </div>

      <div v-for="field in template.fields ?? []" :key="field.id">
        <label class="mb-1 block text-sm font-medium">
          {{ field.fieldLabel || field.fieldKey }}
          <span v-if="field.isRequired" class="text-red-500">*</span>
        </label>

        <!-- テキスト -->
        <InputText
          v-if="field.fieldType === 'TEXT'"
          v-model="getFieldValue(field.fieldKey).textValue"
          class="w-full"
          :class="{ 'p-invalid': fieldErrors[field.fieldKey] }"
          :placeholder="field.placeholder || ''"
        />

        <!-- テキストエリア -->
        <Textarea
          v-else-if="field.fieldType === 'TEXTAREA'"
          v-model="getFieldValue(field.fieldKey).textValue"
          rows="3"
          class="w-full"
          :class="{ 'p-invalid': fieldErrors[field.fieldKey] }"
          :placeholder="field.placeholder || ''"
        />

        <!-- 数値 -->
        <InputNumber
          v-else-if="field.fieldType === 'NUMBER'"
          v-model="getFieldValue(field.fieldKey).numberValue"
          class="w-full"
          :class="{ 'p-invalid': fieldErrors[field.fieldKey] }"
          :placeholder="field.placeholder || ''"
        />

        <!-- 日付 -->
        <DatePicker
          v-else-if="field.fieldType === 'DATE'"
          v-model="getFieldValue(field.fieldKey).dateValue"
          date-format="yy-mm-dd"
          class="w-full"
          :class="{ 'p-invalid': fieldErrors[field.fieldKey] }"
          show-icon
          :invalid="dateValidation(field.fieldKey).invalid.value"
          v-on="dateValidation(field.fieldKey).listeners"
        />
        <small v-if="field.fieldType === 'DATE' && dateValidation(field.fieldKey).invalid.value && !fieldErrors[field.fieldKey]" class="text-sm text-red-600" role="alert">{{ t('common.dateInputInvalid') }}</small>

        <!-- 選択 -->
        <Select
          v-else-if="field.fieldType === 'SELECT'"
          v-model="getFieldValue(field.fieldKey).textValue"
          :options="field.optionsJson ? JSON.parse(field.optionsJson) : []"
          class="w-full"
          :class="{ 'p-invalid': fieldErrors[field.fieldKey] }"
          :placeholder="field.placeholder || $t('forms.answer.select')"
        />

        <!-- チェックボックス -->
        <div v-else-if="field.fieldType === 'CHECKBOX'" class="flex items-center gap-2">
          <Checkbox
            v-model="getFieldValue(field.fieldKey).textValue"
            true-value="true"
            false-value="false"
            :binary="false"
          />
        </div>

        <!-- デフォルト (テキスト) -->
        <InputText
          v-else
          v-model="getFieldValue(field.fieldKey).textValue"
          class="w-full"
          :class="{ 'p-invalid': fieldErrors[field.fieldKey] }"
          :placeholder="field.placeholder || ''"
        />

        <small v-if="fieldErrors[field.fieldKey]" class="text-red-500" role="alert">{{ fieldErrors[field.fieldKey] }}</small>
      </div>

      <div class="flex items-center gap-2">
        <Checkbox v-model="submitImmediately" :binary="true" input-id="submitNow" />
        <label for="submitNow" class="text-sm">{{ $t('forms.answer.submit_now') }}</label>
      </div>
    </div>

    <template #footer>
      <Button :label="$t('button.cancel')" text @click="close" />
      <Button
        :label="isEdit ? $t('button.update') : $t('forms.answer.submit')"
        icon="pi pi-check"
        :loading="submitting"
        @click="submit"
      />
    </template>
  </Dialog>
</template>
