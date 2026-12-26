<script setup lang="ts">
import type { EventResponse } from '~/types/event'
import { statusLabel, statusSeverity } from '~/utils/eventFormat'
import { createLatestGuard } from '~/utils/latestRequest'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  canEdit: boolean
  canDelete: boolean
}>()

const emit = defineEmits<{
  select: [eventId: number]
}>()

const eventApi = useEventApi()
const notification = useNotification()
const { t } = useI18n()
const { formatDate } = useDatetime()
const { markIfDenied } = useScopeNotFound()

const events = ref<EventResponse[]>([])
const totalRecords = ref(0)
const loading = ref(true)
const page = ref(0)
const rows = ref(20)
/** 一覧の取得失敗（null は失敗なし）。denied は共通の「見つかりません」へ任せる 403/404 */
const loadFailure = shallowRef<{ error: unknown; denied: boolean } | null>(null)

// フィルター
const statusFilter = ref('')

const FILTER_STATUSES = ['DRAFT', 'PUBLISHED', 'CANCELLED', 'CLOSED']
const statusOptions = computed(() => [
  { label: t('event.page.all'), value: '' },
  ...FILTER_STATUSES.map(value => ({ label: statusLabel(value, t), value })),
])

/** 絞り込み・ページ送り等で取得が重なっても、最後に始めた取得の結果だけを反映する */
const loadGuard = createLatestGuard()

async function loadEvents() {
  const isLatest = loadGuard.next()
  loading.value = true
  loadFailure.value = null
  try {
    const res = await eventApi.listEvents(props.scopeType, props.scopeId, {
      status: statusFilter.value || undefined,
      page: page.value,
      size: rows.value,
    })
    if (!isLatest()) return
    events.value = res.data
    totalRecords.value = res.meta.total
  } catch (error) {
    if (!isLatest()) return
    // 古い行・件数を残さない
    events.value = []
    totalRecords.value = 0
    // 403/404 はシェルが「見つかりません」に差し替える。空表示もトーストも出さない
    loadFailure.value = { error, denied: markIfDenied(error) }
  } finally {
    if (isLatest()) loading.value = false
  }
}

async function onDelete(eventId: number) {
  if (!confirm(t('event.page.delete_confirm'))) return
  try {
    await eventApi.deleteEvent(props.scopeType, props.scopeId, eventId)
    notification.success(t('event.page.deleted'))
    await loadEvents()
  } catch {
    notification.error(t('event.page.delete_failed'))
  }
}

function onPage(event: { page: number; rows: number }) {
  page.value = event.page
  rows.value = event.rows
  loadEvents()
}

function formatEventDate(dateStr: string | null): string {
  if (!dateStr) return '—'
  return formatDate(dateStr)
}

watch(statusFilter, () => {
  page.value = 0
  loadEvents()
})

onMounted(loadEvents)

defineExpose({ refresh: loadEvents })
</script>

<template>
  <div>
    <!-- フィルター -->
    <div class="mb-4 flex flex-wrap items-end gap-3">
      <div class="w-40">
        <label class="mb-1 block text-xs font-medium">{{ $t('event.page.column.status') }}</label>
        <Select
          v-model="statusFilter"
          :options="statusOptions"
          option-label="label"
          option-value="value"
          class="w-full"
        />
      </div>
    </div>

    <!-- 取得失敗（空表示と区別する） -->
    <DashboardErrorState
      v-if="loadFailure && !loadFailure.denied"
      :error="loadFailure.error"
      @retry="loadEvents"
    />

    <!-- テーブル -->
    <DataTable
      v-else-if="!loadFailure"
      :value="events"
      :loading="loading"
      lazy
      paginator
      :first="page * rows"
      :rows="rows"
      :total-records="totalRecords"
      :rows-per-page-options="[10, 20, 50]"
      data-key="id"
      row-hover
      @page="onPage"
    >
      <Column header-class="whitespace-nowrap" :header="$t('event.page.field.name')" field="slug" style="min-width: 200px">
        <template #body="{ data }">
          <div :data-testid="`team-event-row-${data.id}`">
            <NuxtLink
              :to="`/${props.scopeType === 'team' ? 'teams' : 'organizations'}/${props.scopeId}/events/${data.id}`"
              class="font-medium hover:text-primary"
              @click.prevent="emit('select', data.id)"
            >
              {{ data.subtitle || data.slug || $t('event.page.unnamed', { id: data.id }) }}
            </NuxtLink>
          </div>
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('event.page.column.status')" field="status" style="width: 120px">
        <template #body="{ data }">
          <Tag class="whitespace-nowrap" :value="statusLabel(data.status, t)" :severity="statusSeverity(data.status)" />
        </template>
      </Column>
      <Column
        :header="$t('event.visibility.label')"
        style="width: 100px"
        header-class="max-md:whitespace-nowrap"
        body-class="max-md:whitespace-nowrap"
      >
        <template #body="{ data }">
          <span v-if="data.visibility === 'PUBLIC'" class="text-sm text-green-600">
            <i class="pi pi-eye mr-1" />{{ $t('event.visibility.PUBLIC') }}
          </span>
          <span v-else-if="data.visibility === 'SUPPORTERS_AND_ABOVE'" class="text-sm text-blue-500">
            <i class="pi pi-eye mr-1" />{{ $t('event.visibility.SUPPORTERS_AND_ABOVE') }}
          </span>
          <span v-else class="text-sm text-surface-500">
            <i class="pi pi-eye-slash mr-1" />{{ $t('event.visibility.MEMBERS_ONLY') }}
          </span>
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('event.page.column.participants')" style="width: 100px">
        <template #body="{ data }">
          {{ data.registrationCount
          }}<span v-if="data.maxCapacity" class="text-surface-400"> / {{ data.maxCapacity }}</span>
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('event.page.column.registration_start')" style="width: 120px">
        <template #body="{ data }">
          {{ formatEventDate(data.registrationStartsAt) }}
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" :header="$t('event.page.column.created')" field="createdAt" style="width: 120px">
        <template #body="{ data }">
          {{ formatEventDate(data.createdAt) }}
        </template>
      </Column>
      <Column v-if="canEdit || canDelete" header-class="whitespace-nowrap" :header="$t('event.page.column.actions')" style="width: 100px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button
              v-if="canEdit"
              icon="pi pi-eye"
              text
              rounded
              size="small"
              :data-testid="`team-event-view-${data.id}`"
              @click="emit('select', data.id)"
            />
            <Button
              v-if="canDelete"
              icon="pi pi-trash"
              text
              rounded
              size="small"
              severity="danger"
              :data-testid="`team-event-delete-${data.id}`"
              @click="onDelete(data.id)"
            />
          </div>
        </template>
      </Column>
      <template #empty>
        <DashboardEmptyState v-if="!loading" icon="pi pi-calendar" :message="$t('event.noEvents')" />
      </template>
    </DataTable>
  </div>
</template>
