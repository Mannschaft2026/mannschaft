<script setup lang="ts">
import type { MemberResponse } from '~/types/member'
import type { TemplateFieldRequest, WorkflowTemplateResponse } from '~/types/workflow'
import { MAX_STEPS, newStepDraft, toStepDraft, toStepRequest, type StepDraft, type StepErrors } from '~/utils/workflowStepDraft'

/** テンプレートの作成・編集ダイアログ（template が null なら作成）。 */
const visible = defineModel<boolean>('visible', { required: true })

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  template: WorkflowTemplateResponse | null
}>()

const emit = defineEmits<{ saved: [] }>()

const { t } = useI18n()
const workflowApi = useWorkflowApi()
const teamApi = useTeamApi()
const organizationApi = useOrganizationApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const uid = useId()

const form = ref({ name: '', description: '', isSealRequired: false })
const steps = ref<StepDraft[]>([])
const nameError = ref('')
const countError = ref('')
const stepErrors = ref<Record<number, StepErrors>>({})
const submitting = ref(false)

const members = ref<MemberResponse[] | null>(null)
const loadingMembers = ref(false)
const membersError = ref<unknown>(null)

async function loadMembers() {
  loadingMembers.value = true
  membersError.value = null
  members.value = null
  try {
    const res = props.scopeType === 'team'
      ? await teamApi.getAllMembers(props.scopeId)
      : await organizationApi.getAllMembers(props.scopeId)
    members.value = res.data.filter((m) => m.roleName !== 'SUPPORTER' && m.roleName !== 'GUEST')
  } catch (error) {
    membersError.value = error
    handleApiError(error, 'ワークフローの承認者候補の取得')
  } finally {
    loadingMembers.value = false
  }
}

watch(visible, (open) => {
  if (!open) return
  const template = props.template
  form.value = {
    name: template?.name ?? '',
    description: template?.description ?? '',
    isSealRequired: template?.isSealRequired ?? false,
  }
  steps.value = template
    ? [...template.steps].sort((a, b) => a.stepOrder - b.stepOrder).map(toStepDraft)
    : [newStepDraft()]
  nameError.value = ''
  countError.value = ''
  stepErrors.value = {}
  loadMembers()
}, { immediate: true })

function validate(): boolean {
  nameError.value = form.value.name.trim() ? '' : t('workflow.template.name_required')
  countError.value = steps.value.length >= 1 && steps.value.length <= MAX_STEPS ? '' : t('workflow.step.count_error')
  const errors: Record<number, StepErrors> = {}
  for (const step of steps.value) {
    const error: StepErrors = {}
    if (!step.name.trim()) error.name = t('workflow.step.name_required')
    if (step.approverUserIds.length === 0) error.approvers = t('workflow.step.approvers_required')
    else if (step.approverUserIds.some((id) => !members.value?.some((m) => m.userId === id))) {
      error.approvers = t('workflow.step.absent_warning')
    }
    if (!step.approvalType) error.condition = t('workflow.step.condition_required')
    if (Object.keys(error).length > 0) errors[step.key] = error
  }
  stepErrors.value = errors
  return !nameError.value && !countError.value && Object.keys(errors).length === 0
}

/** 画面で編集しない項目欄は、そのまま送り返す（更新は全置換のため）。 */
function keptFields(template: WorkflowTemplateResponse): TemplateFieldRequest[] {
  return template.fields.map((f) => ({
    fieldKey: f.fieldKey,
    fieldLabel: f.fieldLabel ?? undefined,
    fieldType: f.fieldType ?? undefined,
    isRequired: f.isRequired,
    sortOrder: f.sortOrder,
    optionsJson: f.optionsJson ?? undefined,
  }))
}

async function submit() {
  // メンバーを取得できないと承認者が在籍しているか確かめられないため、保存しない
  if (!members.value || !validate()) return
  submitting.value = true
  const template = props.template
  const body = {
    name: form.value.name.trim(),
    description: form.value.description.trim() || undefined,
    isSealRequired: form.value.isSealRequired,
    steps: steps.value.map(toStepRequest),
  }
  try {
    if (template) {
      await workflowApi.updateTemplate(props.scopeType, props.scopeId, template.id, {
        ...body,
        icon: template.icon ?? undefined,
        color: template.color ?? undefined,
        sortOrder: template.sortOrder,
        version: template.version,
        fields: keptFields(template),
      })
      notification.success(t('workflow.template.updated'))
    } else {
      await workflowApi.createTemplate(props.scopeType, props.scopeId, body)
      notification.success(t('workflow.template.created'))
    }
    visible.value = false
    emit('saved')
  } catch (error) {
    handleApiError(
      error,
      template ? 'ワークフローテンプレート更新' : 'ワークフローテンプレート作成',
      t(template ? 'workflow.template.update_failed' : 'workflow.template.create_failed'),
    )
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <Dialog
    v-model:visible="visible"
    :header="$t(template ? 'workflow.template.edit_title' : 'workflow.template.create_title')"
    :style="{ width: 'min(36rem, 95vw)' }"
    modal
  >
    <div class="flex min-w-0 flex-col gap-4">
      <div>
        <label :for="`${uid}-name`" class="mb-1 block text-sm font-medium"
          >{{ $t('workflow.template.name') }} <span class="text-red-500">*</span></label
        >
        <InputText
          :id="`${uid}-name`"
          v-model="form.name"
          class="w-full"
          maxlength="100"
          :invalid="!!nameError"
          :placeholder="$t('workflow.template.name')"
        />
        <small v-if="nameError" class="text-red-500">{{ nameError }}</small>
      </div>
      <div>
        <label :for="`${uid}-description`" class="mb-1 block text-sm font-medium">{{
          $t('workflow.template.description')
        }}</label>
        <Textarea
          :id="`${uid}-description`"
          v-model="form.description"
          rows="3"
          maxlength="500"
          class="w-full"
          :placeholder="$t('workflow.template.description_placeholder')"
        />
      </div>
      <div class="flex items-center gap-2">
        <Checkbox v-model="form.isSealRequired" :binary="true" :input-id="`${uid}-seal`" />
        <label :for="`${uid}-seal`" class="text-sm">{{ $t('workflow.template.seal_required') }}</label>
      </div>

      <DashboardErrorState
        v-if="membersError"
        :error="membersError"
        :message="$t('workflow.step.members_load_failed')"
        show-retry
        @retry="loadMembers"
      />
      <WorkflowStepEditor
        v-model="steps"
        :members="members"
        :loading="loadingMembers"
        :errors="stepErrors"
        :count-error="countError"
      />
    </div>
    <template #footer>
      <Button :label="$t('button.cancel')" text @click="visible = false" />
      <Button
        :label="$t(template ? 'button.update' : 'button.create')"
        icon="pi pi-check"
        :loading="submitting"
        :disabled="!members"
        @click="submit"
      />
    </template>
  </Dialog>
</template>
