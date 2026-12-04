<script setup lang="ts">
import type {
  CancellationPolicyResponse,
  RecruitmentCategoryResponse,
  RecruitmentManagementScope,
  RecruitmentTemplate,
  RecruitmentTemplateCreate,
  RecruitmentTemplateUpdate,
} from '~/types/recruitment'

const props = defineProps<{
  row: RecruitmentTemplate | null
  categories: RecruitmentCategoryResponse[]
  policies: CancellationPolicyResponse[]
  scope: RecruitmentManagementScope
  saving: boolean
}>()
const emit = defineEmits<{
  create: [body: RecruitmentTemplateCreate]
  update: [id: number, body: RecruitmentTemplateUpdate]
  cancel: []
}>()
const { t } = useI18n()
const existing = props.row
const resource = existing?.defaultResource
const defaults = existing?.defaultSettings
const form = reactive({
  templateName: existing?.content?.templateName ?? '',
  title: existing?.content?.title ?? '',
  description: existing?.content?.description ?? '',
  categoryId: existing?.scope?.categoryId ?? null,
  participationType: defaults?.participationType === 'TEAM' ? 'TEAM' : 'INDIVIDUAL',
  location: resource?.defaultLocation ?? '',
  imageUrl: resource?.defaultImageUrl ?? '',
  visibility: resource?.defaultVisibility ?? 'SCOPE_ONLY',
  capacity: defaults?.defaultCapacity ?? null,
  minCapacity: defaults?.defaultMinCapacity ?? null,
  duration: defaults?.defaultDurationMinutes ?? null,
  deadline: defaults?.defaultApplicationDeadlineHours ?? null,
  autoCancel: defaults?.defaultAutoCancelHours ?? null,
})
const policySelection = ref<'keep' | 'clear' | number>(existing ? 'keep' : 'clear')
const errorKey = ref('')
const visibilityLabels = {
  PUBLIC: 'recruitment.visibility.public',
  SCOPE_ONLY: 'recruitment.visibility.scopeOnly',
  SUPPORTERS_ONLY: 'recruitment.visibility.supportersOnly',
} as const
const visibilityOptions = computed(() =>
  Object.entries(visibilityLabels).map(([value, key]) => ({ value, label: t(key) })),
)
const policyOptions = computed(() => [
  ...(existing ? [{ value: 'keep', label: t('recruitment.management.keepPolicy') }] : []),
  { value: 'clear', label: t('recruitment.management.noPolicy') },
  ...props.policies.flatMap(policy => [{ value: policy.id, label: policy.policyName || t('recruitment.management.unnamedPolicy') }]),
])
const missingPolicy = computed(() => props.scope === 'TEAM'
  && resource?.defaultCancellationPolicyId != null
  && !props.policies.some(policy => policy.id === resource.defaultCancellationPolicyId))
const displayPolicy = computed(() => props.scope === 'TEAM' || resource?.defaultCancellationPolicyId != null)

const numberFields = [
  { field: 'capacity', key: 'recruitment.field.capacity' },
  { field: 'minCapacity', key: 'recruitment.field.minCapacity' },
  { field: 'duration', key: 'recruitment.management.duration' },
  { field: 'deadline', key: 'recruitment.management.deadline' },
  { field: 'autoCancel', key: 'recruitment.management.autoCancel' },
] as const

function isPositive(value: number | null): value is number {
  return value != null && Number.isInteger(value) && value > 0 && value <= 2_147_483_647
}

function submit() {
  if (props.saving) return
  errorKey.value = ''
  const { capacity, minCapacity, duration, deadline, autoCancel, categoryId, visibility } = form
  if (!form.templateName.trim() || !form.title.trim() || !form.location.trim()
    || !isPositive(categoryId) || !isPositive(capacity) || !isPositive(minCapacity)
    || !isPositive(duration) || !isPositive(deadline) || !isPositive(autoCancel)
    || (visibility !== 'PUBLIC' && visibility !== 'SCOPE_ONLY' && visibility !== 'SUPPORTERS_ONLY')) {
    errorKey.value = 'validation.required'
    return
  }
  if (minCapacity > capacity) {
    errorKey.value = 'recruitment.validation.capacity'
    return
  }
  const body = {
    templateName: form.templateName.trim(),
    title: form.title.trim(),
    description: form.description,
    categoryId,
    participationType: form.participationType === 'TEAM' ? 'TEAM' as const : 'INDIVIDUAL' as const,
    defaultLocation: form.location.trim(),
    defaultImageUrl: form.imageUrl.trim(),
    defaultVisibility: visibility,
    defaultCapacity: capacity,
    defaultMinCapacity: minCapacity,
    defaultDurationMinutes: duration,
    defaultApplicationDeadlineHours: deadline,
    defaultAutoCancelHours: autoCancel,
    ...(typeof policySelection.value === 'number' ? { defaultCancellationPolicyId: policySelection.value } : {}),
  } satisfies Omit<RecruitmentTemplateCreate, 'defaultPaymentEnabled'>

  if (existing?.id != null) {
    emit('update', existing.id, {
      ...body,
      ...(policySelection.value === 'clear' && resource?.defaultCancellationPolicyId != null
        ? { clearDefaultCancellationPolicy: true } : {}),
    })
  } else {
    emit('create', { ...body, defaultPaymentEnabled: false })
  }
}
</script>

<template>
  <form class="space-y-4" @submit.prevent="submit">
    <div class="grid gap-3 md:grid-cols-2">
      <div class="flex min-w-0 flex-col gap-1">
        <label for="template-name">{{ t('recruitment.management.templateName') }}</label>
        <InputText id="template-name" v-model="form.templateName" maxlength="100" required />
      </div>
      <div class="flex min-w-0 flex-col gap-1">
        <label for="template-title">{{ t('recruitment.field.title') }}</label>
        <InputText id="template-title" v-model="form.title" maxlength="100" required />
      </div>
      <div class="flex min-w-0 flex-col gap-1">
        <label for="template-category">{{ t('recruitment.field.category') }}</label>
        <Select
          v-model="form.categoryId"
          input-id="template-category"
          :options="categories.map(category => ({ value: category.id, label: t(category.nameI18nKey) }))"
          option-label="label"
          option-value="value"
          required
        />
      </div>
      <div class="flex min-w-0 flex-col gap-1">
        <label for="template-participation">{{ t('recruitment.field.participationType') }}</label>
        <Select
          v-model="form.participationType"
          input-id="template-participation"
          :options="[
            { value: 'INDIVIDUAL', label: t('recruitment.participationType.individual') },
            { value: 'TEAM', label: t('recruitment.participationType.team') },
          ]"
          option-label="label"
          option-value="value"
        />
      </div>
      <div class="flex min-w-0 flex-col gap-1">
        <label for="template-location">{{ t('recruitment.field.location') }}</label>
        <InputText id="template-location" v-model="form.location" maxlength="200" required />
      </div>
      <div class="flex min-w-0 flex-col gap-1">
        <label for="template-visibility">{{ t('recruitment.field.visibility') }}</label>
        <Select v-model="form.visibility" input-id="template-visibility" :options="visibilityOptions" option-label="label" option-value="value" required />
      </div>
      <div v-for="{ field, key } in numberFields" :key="field" class="flex min-w-0 flex-col gap-1">
        <label :for="`template-${field}`">{{ t(key) }}</label>
        <InputNumber v-model="form[field]" :input-id="`template-${field}`" :use-grouping="false" :min="1" required />
      </div>
      <div v-if="displayPolicy" class="flex min-w-0 flex-col gap-1">
        <label for="template-policy">{{ t('recruitment.field.cancellationPolicy') }}</label>
        <Select v-model="policySelection" input-id="template-policy" :options="policyOptions" option-label="label" option-value="value" />
        <p v-if="missingPolicy && policySelection === 'keep'" class="text-sm text-amber-700 dark:text-amber-300">{{ t('recruitment.management.invalidPolicy') }}</p>
      </div>
    </div>
    <div class="flex flex-col gap-1">
      <label for="template-description">{{ t('recruitment.field.description') }}</label>
      <Textarea id="template-description" v-model="form.description" rows="3" />
    </div>
    <div class="flex flex-col gap-1">
      <label for="template-image">{{ t('recruitment.field.imageUrl') }}</label>
      <InputText id="template-image" v-model="form.imageUrl" maxlength="500" />
    </div>
    <p v-if="errorKey" role="alert" class="text-red-600 dark:text-red-400">{{ t(errorKey) }}</p>
    <div class="flex flex-wrap gap-2">
      <Button type="submit" :label="t('recruitment.action.save')" :loading="saving" />
      <Button type="button" severity="secondary" text :label="t('recruitment.action.cancel')" :disabled="saving" @click="emit('cancel')" />
    </div>
  </form>
</template>
