<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import type { ActivityRecordResponse } from '~/types/activity'

const props = defineProps<{
  scopeType: 'TEAM' | 'ORGANIZATION'
  scopeId: string
  isMember: boolean
}>()
const { t, locale } = useI18n()
const { getActivities } = useActivityApi()
const { resolveScopeId } = useActivityScopeId()
const { handleApiError } = useErrorHandler()
const activities = ref<ActivityRecordResponse[]>([])
const loading = ref(true)
const scopeUnavailable = ref(false)
const hasLoaded = ref(false)
const loadError = shallowRef<unknown>(null)
const canCreate = computed(() => hasLoaded.value && !loadError.value && props.isMember)
const showCreate = ref(false)
const statusFilter = ref<string | undefined>()
const statusOptions = computed(() => [
  { label: t('activity.list.filterAll'), value: undefined },
  { label: t('activity.statusLabel.DRAFT'), value: 'DRAFT' },
  { label: t('activity.statusLabel.PUBLISHED'), value: 'PUBLISHED' },
])

let loadVersion = 0
async function load(): Promise<void> {
  const version = ++loadVersion
  const { scopeType, scopeId: scopeRef } = props
  const status = statusFilter.value
  const isCurrent = () =>
    version === loadVersion &&
    props.scopeType === scopeType &&
    props.scopeId === scopeRef &&
    statusFilter.value === status

  loading.value = true
  loadError.value = null
  scopeUnavailable.value = false
  try {
    const scopeId = await resolveScopeId(scopeType, scopeRef, { requireMembershipList: true })
    if (!isCurrent()) return
    if (scopeId === null) {
      activities.value = []
      hasLoaded.value = false
      showCreate.value = false
      scopeUnavailable.value = true
      return
    }
    const result = await getActivities({ scope_type: scopeType, scope_id: scopeId, status })
    if (!isCurrent()) return
    activities.value = result.data
    hasLoaded.value = true
  } catch (error) {
    if (!isCurrent()) return
    hasLoaded.value = false
    showCreate.value = false
    loadError.value = error
    handleApiError(error, '活動記録一覧')
  } finally {
    if (isCurrent()) loading.value = false
  }
}
watch(
  [() => props.scopeType, () => props.scopeId, statusFilter],
  ([type, scope], [previousType, previousScope]) => {
    if (type !== previousType || scope !== previousScope) {
      activities.value = []
      hasLoaded.value = false
      showCreate.value = false
    }
    return load()
  },
)
onMounted(load)
onBeforeUnmount(() => {
  loadVersion += 1
})
</script>

<template>
  <div>
    <div v-if="hasLoaded" class="mb-4 mt-3 flex flex-wrap items-center justify-between gap-3">
      <Select
        v-model="statusFilter"
        :options="statusOptions"
        option-label="label"
        option-value="value"
        class="w-36"
        data-testid="activity-status-filter"
      />
      <Button
        v-if="canCreate"
        class="min-h-11 min-w-11"
        :label="t('activity.addRecord')"
        icon="pi pi-plus"
        data-testid="activity-add-record"
        @click="showCreate = true"
      />
    </div>
    <PageLoading v-if="loading" />
    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="load" />
    <DashboardEmptyState
      v-else-if="scopeUnavailable"
      data-testid="activity-scope-unavailable"
      icon="pi pi-lock"
      :message="t('activity.membersOnly')"
    />
    <div v-else class="space-y-3">
      <SectionCard v-for="act in activities" :key="act.id">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div class="flex min-w-0 items-center gap-2">
            <ActivityStatusBadges :record="act" />
            <NuxtLink
              :to="`/activities/${act.id}`"
              class="inline-flex min-h-11 min-w-0 items-center break-words font-semibold hover:underline"
              :data-testid="`activity-detail-${act.id}`"
              >{{ act.title }}</NuxtLink
            >
          </div>
          <span class="text-sm text-surface-500">{{ formatNumericLocalDate(act.activityDate, locale) }}</span>
        </div>
        <p
          v-if="!act.metadataOnly && act.description"
          class="mt-2 whitespace-pre-wrap break-words text-sm"
        >
          {{ act.description }}
        </p>
        <div class="mt-3 flex flex-wrap gap-2">
          <Button
            class="min-h-11 min-w-11"
            :label="
              t(
                !act.metadataOnly && act.status === 'DRAFT'
                  ? 'activity.list.editDraft'
                  : 'activity.detail.open',
              )
            "
            icon="pi pi-arrow-right"
            outlined
            size="small"
            @click="navigateTo(`/activities/${act.id}`)"
          />
          <Button
            v-if="!act.metadataOnly && act.visibility === 'PUBLIC' && act.status === 'PUBLISHED'"
            class="min-h-11 min-w-11"
            :label="t('share.title')"
            icon="pi pi-share-alt"
            severity="secondary"
            outlined
            size="small"
            @click="navigateTo(`/activity/${act.id}`)"
          />
        </div>
      </SectionCard>
      <DashboardEmptyState
        v-if="activities.length === 0"
        icon="pi pi-history"
        :message="t('activity.noRecords')"
      />
    </div>
    <ActivityCreateDialog
      v-if="canCreate"
      v-model:visible="showCreate"
      :scope-type="scopeType"
      :scope-id="scopeId"
      @created="load"
    />
  </div>
</template>
