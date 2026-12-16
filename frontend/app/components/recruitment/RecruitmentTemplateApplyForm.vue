<script setup lang="ts">
import { useRecruitmentTemplatePage } from '~/composables/recruitment/useRecruitmentTemplatePage'
import type { RecruitmentCategoryResponse, RecruitmentManagementScope, RecruitmentTemplate } from '~/types/recruitment'
import { getRecruitmentVisibilityKey } from '~/utils/recruitmentDistribution'
import { toLocalDateTimeString } from '~/utils/localDate'
import { getRecruitmentListingValidationKey } from '~/utils/recruitmentListingValidation'

const props = withDefaults(defineProps<{
  scope: RecruitmentManagementScope
  scopeId: string
  slug: string
  categories?: RecruitmentCategoryResponse[]
}>(), { categories: () => [] })
const emit = defineEmits<{ 'update:saving': [saving: boolean] }>()
const { t } = useI18n()
const router = useRouter()
const api = useRecruitmentApi()
const { handleApiError } = useErrorHandler()
const { success, error } = useNotification()
const { templates, loading, loadError, load, page, rows, totalRecords, changePage }
  = useRecruitmentTemplatePage(props.scope, props.scopeId)
const selected = shallowRef<RecruitmentTemplate | null>(null)
const capacity = ref<number | null>(null)
const minCapacity = ref<number | null>(null)
const schedule = reactive<{ startAt: Date | null; endAt: Date | null; applicationDeadline: Date | null; autoCancelAt: Date | null }>({
  startAt: null,
  endAt: null,
  applicationDeadline: null,
  autoCancelAt: null,
})
const fieldKeys = ['startAt', 'endAt', 'applicationDeadline', 'autoCancelAt'] as const
const dateValidators = fieldKeys.map(() => useDatePickerManualValidation('yy-mm-dd', { showTime: true }))
const saving = ref(false)
watch(saving, value => emit('update:saving', value), { flush: 'sync' })
const errorKey = ref('')
const settings = computed(() => selected.value?.defaultSettings)
const category = computed(() => props.categories.find(item => item.id === selected.value?.scope?.categoryId))
const participation = computed(() => settings.value?.participationType?.toLowerCase())
const location = computed(() => selected.value?.defaultResource?.defaultLocation?.trim() ?? '')
const managementPath = computed(() => `/${props.scope === 'TEAM' ? 'teams' : 'organizations'}/${props.slug}/recruitment-templates`)

function choose(row: RecruitmentTemplate) {
  selected.value = row
  capacity.value = row.defaultSettings?.defaultCapacity ?? null
  minCapacity.value = row.defaultSettings?.defaultMinCapacity ?? null
  schedule.startAt = null
  schedule.endAt = null
  schedule.applicationDeadline = null
  schedule.autoCancelAt = null
  dateValidators.forEach(validator => validator.reset())
  errorKey.value = ''
}

function shiftMinutes(value: Date | null, minutes: number | undefined) {
  if (!value || minutes == null) return null
  const shifted = new Date(value)
  shifted.setMinutes(shifted.getMinutes() + minutes)
  return Number.isFinite(shifted.getTime()) ? shifted : null
}

const effectiveSchedule = computed(() => {
  const { startAt } = schedule
  const { defaultDurationMinutes, defaultApplicationDeadlineHours, defaultAutoCancelHours } = settings.value ?? {}
  const endAt = schedule.endAt ?? shiftMinutes(startAt, defaultDurationMinutes)
  const applicationDeadline = schedule.applicationDeadline ?? shiftMinutes(startAt, defaultApplicationDeadlineHours == null ? undefined : -60 * defaultApplicationDeadlineHours)
  const autoCancelAt = schedule.autoCancelAt ?? shiftMinutes(applicationDeadline, defaultAutoCancelHours == null ? undefined : -60 * defaultAutoCancelHours)
  return { startAt, endAt, applicationDeadline, autoCancelAt }
})

const pastCutoff = computed(() => {
  const now = Date.now()
  const { applicationDeadline, autoCancelAt } = effectiveSchedule.value
  return (applicationDeadline != null && applicationDeadline.getTime() < now)
    || (autoCancelAt != null && autoCancelAt.getTime() < now)
})

async function submit() {
  const templateId = selected.value?.id
  if (templateId == null || saving.value || !location.value) return
  errorKey.value = ''
  const { startAt, endAt, applicationDeadline, autoCancelAt } = effectiveSchedule.value
  if (!startAt || !endAt || !applicationDeadline || !autoCancelAt
    || [startAt, endAt, applicationDeadline, autoCancelAt].some(date => !Number.isFinite(date.getTime()))
    || dateValidators.some(validator => validator.invalid.value)
    || capacity.value == null || !Number.isInteger(capacity.value) || capacity.value < 1 || capacity.value > 2_147_483_647
    || minCapacity.value == null || !Number.isInteger(minCapacity.value) || minCapacity.value < 1 || minCapacity.value > 2_147_483_647) {
    errorKey.value = 'validation.required'
    return
  }
  const body = {
    templateId,
    startAt: toLocalDateTimeString(startAt),
    endAt: toLocalDateTimeString(endAt),
    applicationDeadline: toLocalDateTimeString(applicationDeadline),
    autoCancelAt: toLocalDateTimeString(autoCancelAt),
    capacity: capacity.value,
    minCapacity: minCapacity.value,
  }
  const invalid = getRecruitmentListingValidationKey({ ...body, location: location.value })
  if (invalid) {
    errorKey.value = invalid
    return
  }
  saving.value = true
  try {
    const result = await api.createFromTemplate(props.scope, props.scopeId, body)
    success(t('recruitment.management.draftCreated'))
    await router.push(`/recruitment-listings/${result.data.id}`)
  } catch (e) {
    const code = (e as { data?: { error?: { code?: string } } })?.data?.error?.code
    if (code === 'RECRUITMENT_302') {
      error(t('recruitment.management.invalidPolicy'))
      errorKey.value = 'recruitment.management.invalidPolicy'
    } else if (code === 'RECRUITMENT_313') {
      selected.value = null
      errorKey.value = 'recruitment.management.templateUnavailable'
      void load()
    } else {
      handleApiError(e)
    }
  } finally {
    saving.value = false
  }
}

onMounted(load)
</script>

<template>
  <SectionCard>
    <div class="space-y-4">
      <PageLoading v-if="loading" />
      <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="load" />
      <template v-else>
        <DashboardEmptyState v-if="!templates.length" icon="pi pi-list" :message="t('recruitment.management.noTemplates')" />
        <ul v-else class="flex flex-wrap gap-2">
          <li v-for="row in templates" :key="row.id">
            <Button
              type="button"
              :label="row.content?.templateName"
              :outlined="row.id !== selected?.id"
              :aria-pressed="row.id === selected?.id"
              :disabled="saving"
              @click="choose(row)"
            />
          </li>
        </ul>
        <Paginator v-if="totalRecords > rows" :first="page * rows" :rows="rows" :total-records="totalRecords" @page="changePage" />
      </template>

      <p v-if="errorKey === 'recruitment.management.templateUnavailable'" class="text-red-600 dark:text-red-400" role="alert">{{ t(errorKey) }}</p>
      <form v-if="selected" class="space-y-4" @submit.prevent="submit">
        <div class="space-y-1">
          <h2 class="break-words text-lg font-semibold">{{ selected.content?.title }}</h2>
          <p v-if="selected.content?.description" class="whitespace-pre-wrap break-words">{{ selected.content.description }}</p>
          <p v-if="category">{{ t('recruitment.field.category') }} · {{ t(category.nameI18nKey) }}</p>
          <p v-if="participation === 'team' || participation === 'individual'">
            {{ t('recruitment.field.participationType') }} · {{ t(`recruitment.participationType.${participation}`) }}
          </p>
          <p>{{ t('recruitment.field.visibility') }} · {{ t(getRecruitmentVisibilityKey(selected.defaultResource?.defaultVisibility)) }}</p>
          <p v-if="location" class="break-words">{{ t('recruitment.field.location') }} {{ location }}</p>
          <p v-else role="alert" class="text-amber-700 dark:text-amber-300">{{ t('recruitment.management.missingLocation') }}</p>
        </div>
        <div class="grid gap-3 md:grid-cols-2">
          <div v-for="(field, index) in fieldKeys" :key="field" class="flex min-w-0 flex-col gap-1">
            <label :for="`template-apply-${field}`">{{ t(`recruitment.field.${field}`) }}</label>
            <DatePicker
              :input-id="`template-apply-${field}`"
              :model-value="effectiveSchedule[field]"
              show-time
              hour-format="24"
              date-format="yy-mm-dd"
              :invalid="dateValidators[index]!.invalid.value"
              :disabled="saving"
              v-on="dateValidators[index]!.listeners"
              @update:model-value="schedule[field] = $event instanceof Date ? $event : null"
            />
            <small v-if="dateValidators[index]!.invalid.value" class="text-red-600 dark:text-red-400" role="alert">{{ t('common.dateTimeInputInvalid') }}</small>
          </div>
          <p v-if="pastCutoff" class="text-sm text-amber-700 dark:text-amber-300 md:col-span-2" role="status">{{ t('recruitment.management.pastCutoff') }}</p>
          <div class="flex min-w-0 flex-col gap-1">
            <label for="template-apply-capacity">{{ t('recruitment.field.capacity') }}</label>
            <InputNumber v-model="capacity" input-id="template-apply-capacity" :use-grouping="false" :min="1" :disabled="saving" />
          </div>
          <div class="flex min-w-0 flex-col gap-1">
            <label for="template-apply-minimum">{{ t('recruitment.field.minCapacity') }}</label>
            <InputNumber v-model="minCapacity" input-id="template-apply-minimum" :use-grouping="false" :min="1" :disabled="saving" />
          </div>
        </div>
        <p v-if="errorKey" class="text-red-600 dark:text-red-400" role="alert">{{ t(errorKey) }}</p>
        <Button type="submit" :label="t('recruitment.action.create')" :loading="saving" :disabled="!location" />
      </form>
      <NuxtLink :to="managementPath" class="inline-flex min-h-11 items-center text-primary hover:underline">{{ t('recruitment.management.templates') }}</NuxtLink>
    </div>
  </SectionCard>
</template>
