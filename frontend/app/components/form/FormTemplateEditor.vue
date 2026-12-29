<script setup lang="ts">
import { onBeforeRouteUpdate } from 'vue-router'
import { useFieldArray, useForm } from 'vee-validate'
import type {
  FormFieldRequest,
  FormFieldResponse,
  FormFieldType,
  FormTemplateResponse,
} from '~/types/form'
import { parseOptionsJson, serializeOptions } from '~/utils/formOptions'
import { focusFirstInvalid } from '~/utils/focusFirstInvalid'
import { getLoadErrorHttpStatus } from '~/utils/loadError'
import {
  createFormTemplateSchema, isChoiceType as isChoice,
  type FormTemplateFieldValues as EditorField, type FormTemplateValues,
} from '~/utils/formTemplateSchema'
import { toTypedSchema } from '~/utils/toTypedSchema'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: number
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
const errorReport = useErrorReport()
const idPrefix = useId()
const bodyRef = ref<HTMLElement | null>(null)
const { t } = useI18n()
const { invalid: deadlineInvalid, listeners: deadlineListeners, reset: resetDeadlineValidation }
  = useDatePickerManualValidation('yy/mm/dd', { showTime: true })

/** この画面で新しく作れる種類。これ以外の種類の既存項目は、そのまま保つ。 */
const CREATABLE_TYPES: FormFieldType[] = ['TEXT', 'TEXTAREA', 'NUMBER', 'DATE', 'SELECT', 'CHECKBOX', 'FILE']
/** 欄の下に表示できる、BE の fieldErrors の項目名。それ以外は一覧に出す。 */
const INLINE_FIELDS = ['name', 'description', 'deadline', 'targetCount', 'maxSubmissionsPerUser']
const FIELD_ERROR_PATH = /^fields\[(\d+)\]\.(fieldKey|fieldLabel|placeholder|optionsJson)$/

interface FieldErrors {
  fieldKey?: string
  fieldLabel?: string
  placeholder?: string
  options?: string
}

function initialValues(): FormTemplateValues {
  return {
    name: '',
    description: '',
    requiresApproval: false,
    allowEditAfterSubmit: false,
    maxSubmissionsPerUser: null,
    targetCount: null,
    deadline: null,
    fields: [],
  }
}

const { defineField, handleSubmit, errors, resetForm, values: formValues } = useForm({
  validationSchema: toTypedSchema(createFormTemplateSchema(t)),
  initialValues: initialValues(),
})
const [name] = defineField('name')
const [description] = defineField('description')
const [requiresApproval] = defineField('requiresApproval')
const [allowEditAfterSubmit] = defineField('allowEditAfterSubmit')
const [maxSubmissionsPerUser] = defineField('maxSubmissionsPerUser')
const [targetCount] = defineField('targetCount')
const [deadline] = defineField('deadline')
const { fields, push: pushField, remove } = useFieldArray<EditorField>('fields')

const hadDeadline = ref(false)
/** サーバーの fieldErrors。画面の検証（VeeValidate の errors）とは別に持ち、次の保存まで残す。 */
const serverErrors = ref<Record<string, string>>({})
const serverFieldErrors = ref<Record<number, FieldErrors>>({})
const otherServerErrors = ref<string[]>([])
/** 保存を押した時点の項目。画面の検証の案内はこれらにだけ出す。 */
const checkedUids = shallowRef<ReadonlySet<number>>(new Set())
const loading = ref(false)
const loadError = shallowRef<unknown>(null)
const submitting = ref(false)
const isEdit = computed(() => !!props.templateId)

/** 開き直し・閉じるたびに進める。古い応答を画面へ反映しないための番号。 */
let generation = 0
let nextUid = 0
/** 読み込んだ項目のキー。削除しても使い回さない（保存済みの回答が別の項目に紐づくのを防ぐ）。 */
let loadedKeys: string[] = []

function typeOptions(current: FormFieldType) {
  const values = CREATABLE_TYPES.includes(current) ? CREATABLE_TYPES : [...CREATABLE_TYPES, current]
  return values.map(value => ({ label: t(`forms.field_type.${value}`), value }))
}

function clearServerErrors() {
  serverErrors.value = {}
  serverFieldErrors.value = {}
  otherServerErrors.value = []
}

function setForm(values: FormTemplateValues) {
  // force は付けない。fields 全体が1つの欄として登録され、行ごとの案内がそこへまとめられる。
  resetForm({ values })
}

/** 未保存の変更を比べる基準を取り終えたか。読み込み直後は変更ありと見なさない。 */
const baselineReady = ref(false)
const guard = useUnsavedChangesGuard(() => formValues, {
  enabled: () => props.visible && baselineReady.value,
  deferInitialSnapshot: true,
})
// 同じ画面のまま行き先の値だけが変わる移動も確かめる。
onBeforeRouteUpdate((to, from) => to.path === from.path || guard.confirmLeave())

/** 画面に値が出そろってから基準を取る。 */
async function takeBaseline(request: number) {
  await nextTick()
  if (request !== generation || loadError.value) return
  guard.resetBaseline()
  baselineReady.value = true
}

function reset() {
  baselineReady.value = false
  resetDeadlineValidation()
  setForm(initialValues())
  hadDeadline.value = false
  loadedKeys = []
  clearServerErrors()
  checkedUids.value = new Set()
  loading.value = false
  loadError.value = null
  submitting.value = false
}

function toEditorField(field: FormFieldResponse): EditorField {
  const parsed = isChoice(field.fieldType) ? parseOptionsJson(field.optionsJson) : null
  return {
    uid: ++nextUid,
    fieldKey: field.fieldKey,
    fieldLabel: field.fieldLabel,
    fieldType: field.fieldType,
    isRequired: field.isRequired,
    sortOrder: field.sortOrder,
    autoFillKey: field.autoFillKey,
    placeholder: field.placeholder ?? '',
    options: parsed && !parsed.broken ? [...parsed.options] : [],
    optionsBroken: parsed?.broken ?? false,
    originalType: field.fieldType,
    originalOptionsJson: field.optionsJson,
  }
}

function apply(template: FormTemplateResponse) {
  hadDeadline.value = !!template.timeline.deadline
  loadedKeys = template.fields.map(f => f.fieldKey)
  setForm({
    name: template.content.name,
    description: template.content.description ?? '',
    requiresApproval: template.workflow.requiresApproval,
    allowEditAfterSubmit: template.editPolicy.allowEditAfterSubmit,
    // 0 は「無制限」「未設定」なので空欄で表示する。
    maxSubmissionsPerUser: template.editPolicy.maxSubmissionsPerUser || null,
    targetCount: template.stats.targetCount || null,
    deadline: template.timeline.deadline ? new Date(template.timeline.deadline) : null,
    fields: [...template.fields].sort((a, b) => a.sortOrder - b.sortOrder).map(toEditorField),
  })
}

async function load() {
  const templateId = props.templateId
  if (!templateId) return
  const request = ++generation
  loading.value = true
  loadError.value = null
  try {
    const res = await formApi.getTemplate(props.scopeType, props.scopeId, templateId)
    if (request === generation) apply(res.data)
  } catch (error) {
    if (request !== generation) return
    loadError.value = error
    handleApiError(error, 'form-template-load', t('forms.load_template_failed'))
  } finally {
    if (request === generation) loading.value = false
  }
  await takeBaseline(request)
}

watch(
  () => [props.visible, props.templateId] as const,
  ([visible]) => {
    generation++
    if (!visible) return
    reset()
    if (props.templateId) void load()
    else void takeBaseline(generation)
  },
  { immediate: true },
)

function nextFieldKey(): string {
  const used = new Set([...loadedKeys, ...fields.value.map(f => f.value.fieldKey.trim())])
  // 既存の番号の最大値は使わない（手入力の巨大な番号は +1 しても変わらず、探索が終わらない）。
  let number = 1
  while (used.has(`field_${number}`)) number++
  return `field_${number}`
}

function addField() {
  pushField({
    uid: ++nextUid,
    fieldKey: nextFieldKey(),
    fieldLabel: '',
    fieldType: 'TEXT',
    isRequired: false,
    sortOrder: Math.max(-1, ...fields.value.map(f => f.value.sortOrder)) + 1,
    autoFillKey: null,
    placeholder: '',
    options: [],
    optionsBroken: false,
    originalType: null,
    originalOptionsJson: null,
  })
}

function removeField(index: number) {
  remove(index)
  serverFieldErrors.value = {}
}

/** 項目の案内。足したばかりの項目は、保存を押すまで責めない。 */
function rowError(index: number, key: keyof FieldErrors): string | undefined {
  const all: Partial<Record<string, string>> = errors.value
  const uid = fields.value[index]?.value.uid
  const own = uid !== undefined && checkedUids.value.has(uid) ? all[`fields[${index}].${key}`] : undefined
  return own ?? serverFieldErrors.value[index]?.[key]
}

function toFieldRequest(field: EditorField): FormFieldRequest {
  let optionsJson: string | undefined
  if (isChoice(field.fieldType)) optionsJson = serializeOptions(field.options)
  else if (field.fieldType === field.originalType) optionsJson = field.originalOptionsJson ?? undefined
  return {
    fieldKey: field.fieldKey.trim(),
    fieldLabel: field.fieldLabel.trim(),
    fieldType: field.fieldType,
    isRequired: field.isRequired,
    sortOrder: field.sortOrder,
    autoFillKey: field.autoFillKey ?? undefined,
    optionsJson,
    placeholder: field.placeholder || undefined,
  }
}

function applyServerErrors(found: Record<string, string>) {
  const inline: Record<string, string> = {}
  const perField: Record<number, FieldErrors> = {}
  const others: string[] = []
  for (const [path, message] of Object.entries(found)) {
    const match = FIELD_ERROR_PATH.exec(path)
    if (match) {
      const index = Number(match[1])
      const key = (match[2] === 'optionsJson' ? 'options' : match[2]) as keyof FieldErrors
      perField[index] = { ...perField[index], [key]: message }
    } else if (INLINE_FIELDS.includes(path)) {
      inline[path] = message
    } else {
      others.push(message)
    }
  }
  serverErrors.value = inline
  serverFieldErrors.value = perField
  otherServerErrors.value = others
}

const submitValidated = handleSubmit(async (values) => {
  const request = generation
  const templateId = props.templateId

  const body = {
    name: values.name.trim(),
    requiresApproval: values.requiresApproval,
    allowEditAfterSubmit: values.allowEditAfterSubmit,
    maxSubmissionsPerUser: values.maxSubmissionsPerUser ?? 0,
    deadline: values.deadline ? values.deadline.toISOString() : undefined,
    targetCount: values.targetCount ?? 0,
    fields: values.fields.map(toFieldRequest),
  }

  try {
    if (templateId) {
      await formApi.updateTemplate(props.scopeType, props.scopeId, templateId, {
        ...body,
        description: values.description.trim(),
        clearDeadline: hadDeadline.value && !values.deadline ? true : undefined,
      })
      notification.success(t('forms.editor.updated'))
    } else {
      await formApi.createTemplate(props.scopeType, props.scopeId, {
        ...body,
        description: values.description.trim() || undefined,
      })
      notification.success(t('forms.editor.created'))
    }
    emit('saved')
    if (request === generation) {
      baselineReady.value = false
      close()
    }
  } catch (error) {
    const found = getFieldErrors(error)
    if (request === generation) applyServerErrors(found)
    if (Object.keys(found).length === 0 && getLoadErrorHttpStatus(error) === undefined) {
      errorReport.captureQuiet(error, { context: 'form-template-save' })
      notification.error(t('forms.network.title'), t('forms.network.detail'))
    } else if (Object.keys(found).length === 0) {
      handleApiError(error, templateId ? 'form-template-update' : 'form-template-create')
    }
  }
})

async function submit() {
  if (deadlineInvalid.value || submitting.value || loading.value || loadError.value) return
  const request = generation
  // 検証は非同期なので、その間の連打をここで止める。
  submitting.value = true
  clearServerErrors()
  checkedUids.value = new Set(fields.value.map(f => f.value.uid))
  try {
    await submitValidated()
  } finally {
    if (request === generation) submitting.value = false
  }
  // 画面の検証の案内は非同期に出るので、描画を待ってから焦点を移す。
  await new Promise(resolve => setTimeout(resolve, 0))
  await nextTick()
  if (request === generation && props.visible) focusFirstInvalid(bodyRef.value)
}

function close() {
  if (!guard.confirmLeave()) return
  emit('update:visible', false)
}
</script>

<template>
  <Dialog
    :visible="visible"
    :header="isEdit ? $t('forms.editor.edit_title') : $t('forms.editor.create_title')"
    :style="{ width: '700px', maxWidth: '95vw' }"
    modal
    @update:visible="close"
  >
    <PageLoading v-if="loading" />
    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="load" />
    <div v-else ref="bodyRef" class="flex flex-col gap-4">
      <div
        v-if="otherServerErrors.length > 0"
        class="rounded border border-red-300 p-3 text-sm text-red-600"
        role="alert"
        data-testid="form-editor-server-errors"
      >
        <ul>
          <li v-for="message in otherServerErrors" :key="message">{{ message }}</li>
        </ul>
      </div>

      <div :data-invalid="errors.name || serverErrors.name ? 'true' : undefined">
        <label :for="`${idPrefix}-name`" class="mb-1 block text-sm font-medium"
          >{{ $t('forms.column.name') }} <span class="text-red-500">*</span></label
        >
        <InputText
          :id="`${idPrefix}-name`"
          v-model="name"
          class="w-full"
          maxlength="100"
          data-testid="form-editor-name"
          :class="{ 'p-invalid': errors.name || serverErrors.name }"
          :placeholder="$t('forms.column.name')"
        />
        <small v-if="errors.name || serverErrors.name" class="text-red-500">{{ errors.name || serverErrors.name }}</small>
      </div>

      <div :data-invalid="errors.description || serverErrors.description ? 'true' : undefined">
        <label :for="`${idPrefix}-description`" class="mb-1 block text-sm font-medium">{{ $t('forms.column.description') }}</label>
        <Textarea
          :id="`${idPrefix}-description`"
          v-model="description"
          rows="2"
          class="w-full"
          maxlength="500"
          data-testid="form-editor-description"
          :placeholder="$t('forms.editor.description_placeholder')"
        />
        <small v-if="errors.description || serverErrors.description" class="text-red-500">{{ errors.description || serverErrors.description }}</small>
      </div>

      <div class="grid grid-cols-1 gap-3 sm:grid-cols-3">
        <div :data-invalid="deadlineInvalid || errors.deadline || serverErrors.deadline ? 'true' : undefined">
          <label :for="`${idPrefix}-deadline`" class="mb-1 block text-sm font-medium">{{ $t('forms.column.deadline') }}</label>
          <DatePicker
            v-model="deadline"
            :input-id="`${idPrefix}-deadline`"
            show-time
            date-format="yy/mm/dd"
            class="w-full"
            show-icon
            data-testid="form-editor-deadline"
            :invalid="deadlineInvalid"
            v-on="deadlineListeners"
          />
          <small v-if="deadlineInvalid" class="text-sm text-red-600" role="alert">{{ t('common.dateTimeInputInvalid') }}</small>
          <small v-else-if="errors.deadline || serverErrors.deadline" class="text-red-500">{{ errors.deadline || serverErrors.deadline }}</small>
        </div>
        <div :data-invalid="errors.targetCount || serverErrors.targetCount ? 'true' : undefined">
          <label :for="`${idPrefix}-target`" class="mb-1 block text-sm font-medium">{{ $t('forms.editor.target_count') }}</label>
          <InputNumber v-model="targetCount" :input-id="`${idPrefix}-target`" fluid class="w-full" :max-fraction-digits="0" data-testid="form-editor-target" />
          <small class="block text-surface-500">{{ $t('forms.editor.target_count_hint') }}</small>
          <small v-if="errors.targetCount || serverErrors.targetCount" class="text-red-500">{{ errors.targetCount || serverErrors.targetCount }}</small>
        </div>
        <div :data-invalid="errors.maxSubmissionsPerUser || serverErrors.maxSubmissionsPerUser ? 'true' : undefined">
          <label :for="`${idPrefix}-max`" class="mb-1 block text-sm font-medium">{{ $t('forms.editor.max_per_user') }}</label>
          <InputNumber v-model="maxSubmissionsPerUser" :input-id="`${idPrefix}-max`" fluid class="w-full" :max-fraction-digits="0" data-testid="form-editor-max" />
          <small class="block text-surface-500">{{ $t('forms.editor.max_per_user_hint') }}</small>
          <small v-if="errors.maxSubmissionsPerUser || serverErrors.maxSubmissionsPerUser" class="text-red-500">{{ errors.maxSubmissionsPerUser || serverErrors.maxSubmissionsPerUser }}</small>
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
          <span class="text-sm font-medium">{{ $t('forms.editor.fields') }}</span>
          <Button
            :label="$t('forms.editor.add_field')"
            icon="pi pi-plus"
            size="small"
            outlined
            @click="addField"
          />
        </div>
        <div
          v-for="({ value: field }, index) in fields"
          :key="field.uid"
          class="mb-2 rounded border p-3"
        >
          <div class="mb-2 flex items-center justify-between">
            <span class="text-sm font-medium">{{ $t('forms.editor.field_number', { number: index + 1 }) }}</span>
            <Button
              icon="pi pi-trash"
              text
              rounded
              size="small"
              severity="danger"
              :aria-label="$t('forms.editor.remove_field', { number: index + 1 })"
              :title="$t('forms.editor.remove_field', { number: index + 1 })"
              @click="removeField(index)"
            />
          </div>
          <div class="grid grid-cols-1 gap-2 sm:grid-cols-3">
            <div :data-invalid="rowError(index, 'fieldKey') ? 'true' : undefined">
              <InputText
                v-model="field.fieldKey"
                class="w-full"
                maxlength="50"
                :data-testid="`field-${index}-key`"
                :placeholder="$t('forms.editor.field_key')"
                :aria-label="$t('forms.editor.field_key')"
              />
              <small v-if="rowError(index, 'fieldKey')" class="text-red-500">{{ rowError(index, 'fieldKey') }}</small>
            </div>
            <div :data-invalid="rowError(index, 'fieldLabel') ? 'true' : undefined">
              <InputText
                v-model="field.fieldLabel"
                class="w-full"
                maxlength="100"
                :data-testid="`field-${index}-label`"
                :placeholder="$t('forms.editor.field_label')"
                :aria-label="$t('forms.editor.field_label')"
              />
              <small v-if="rowError(index, 'fieldLabel')" class="text-red-500">{{ rowError(index, 'fieldLabel') }}</small>
            </div>
            <div>
              <Select
                v-model="field.fieldType"
                :options="typeOptions(field.originalType ?? field.fieldType)"
                option-label="label"
                option-value="value"
                class="w-full"
                :aria-label="$t('forms.editor.field_type')"
                :data-testid="`field-${index}-type`"
              />
            </div>
          </div>

          <!-- 選択肢 -->
          <div
            v-if="isChoice(field.fieldType)"
            class="mt-2 space-y-2"
            :data-invalid="rowError(index, 'options') ? 'true' : undefined"
          >
            <span class="block text-sm font-medium">{{ $t('forms.editor.options') }}</span>
            <small v-if="field.optionsBroken && field.options.length === 0" class="block text-red-600" role="alert">
              {{ $t('forms.editor.options_broken') }}
            </small>
            <div v-for="(_, optionIndex) in field.options" :key="optionIndex" class="flex items-center gap-2">
              <InputText
                v-model="field.options[optionIndex]"
                class="min-w-0 flex-1"
                :data-testid="`field-${index}-option-${optionIndex}`"
                :aria-label="$t('forms.editor.option_label', { number: optionIndex + 1 })"
                :placeholder="$t('forms.editor.option_label', { number: optionIndex + 1 })"
              />
              <Button
                icon="pi pi-times"
                text
                rounded
                size="small"
                severity="danger"
                :aria-label="$t('forms.editor.remove_option', { number: optionIndex + 1 })"
                :title="$t('forms.editor.remove_option', { number: optionIndex + 1 })"
                @click="field.options.splice(optionIndex, 1)"
              />
            </div>
            <Button
              :label="$t('forms.editor.add_option')"
              icon="pi pi-plus"
              text
              severity="secondary"
              size="small"
              @click="field.options.push('')"
            />
            <small v-if="rowError(index, 'options')" class="block text-red-500">{{ rowError(index, 'options') }}</small>
          </div>

          <div class="mt-2 flex flex-wrap items-center gap-4">
            <div class="flex items-center gap-2">
              <Checkbox v-model="field.isRequired" :binary="true" :input-id="`reqField${field.uid}`" />
              <label :for="`reqField${field.uid}`" class="text-xs">{{ $t('forms.editor.required') }}</label>
            </div>
            <InputText
              v-model="field.placeholder"
              class="grow basis-40"
              maxlength="200"
              :placeholder="$t('forms.editor.placeholder')"
              :aria-label="$t('forms.editor.placeholder')"
            />
            <small v-if="rowError(index, 'placeholder')" class="text-red-500">{{ rowError(index, 'placeholder') }}</small>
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
        data-testid="form-editor-save"
        :loading="submitting"
        :disabled="loading || !!loadError"
        @click="submit"
      />
    </template>
  </Dialog>
</template>
