<script setup lang="ts">
import type { CalendarEventItem } from '~/composables/useCalendarEvents'
import {
  toCalendarEventItems,
  toFlatScheduleEvent,
  type FlatScheduleEvent,
  type NestedScheduleResponse,
} from '~/utils/scheduleCalendar'
import { scheduleDetailAccessOf } from '~/composables/schedule/useScheduleDetailAccess'
import { useScheduleDeleteLock } from '~/composables/schedule/useScheduleDeleteLock'

definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const orgSlug = String(route.params.slug)
const scheduleApi = useScheduleApi()
const { handleApiError } = useErrorHandler()
const { markIfDenied } = useScopeNotFound()
const roleAccess = useRoleAccess('organization', orgSlug)
const { isAdminOrDeputy, roleName, can, loadPermissions } = roleAccess
const authStore = useAuthStore()
const canManageSchedule = computed(
  () => isAdminOrDeputy.value || (roleName.value === 'MEMBER' && can('MANAGE_SCHEDULES')),
)

const refreshing = ref(false)
const showCreateDialog = ref(false)
const selectedDate = ref<string | undefined>(undefined)
const selectedEventId = ref<number | undefined>(undefined)
const selectedEvent = ref<FlatScheduleEvent | null>(null)
const showDetailPanel = ref(false)
const showEditDialog = ref(false)

/**
 * 予定詳細のボタン（編集・削除・コメント欄の受付の開閉）。BE の認可と同じ条件で、表示中の予定の作成者も見て決める
 * （CMP-261230-0440 AC-9。以前は編集・削除をまとめて canManageSchedule で出し、受付の開閉を isAdminOrDeputy で出していた）。
 */
const detailAccess = computed(() => scheduleDetailAccessOf(
  roleAccess,
  { isPersonal: false, createdById: selectedEvent.value?.createdById ?? null },
  authStore.user?.id ?? null,
))

const fetcher = async (from: string, to: string): Promise<CalendarEventItem[]> => {
  const res = await scheduleApi.listSchedules('organization', orgSlug, { from, to, size: 100 })
  // BE はネスト ScheduleResponse を返すため、平坦な CalendarEventItem へ変換する。
  return toCalendarEventItems(res.data as NestedScheduleResponse[], 'ORGANIZATION')
}

const { currentYear, currentMonth, events, loading, loadEvents, refresh, onPrevMonth, onNextMonth } =
  useCalendarEvents(fetcher, {
    cacheHalfMonths: 2,
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ（CMP-261125-1108）。他のエラーは従来どおり
    onError: (error) => { markIfDenied(error) },
  })

function onDateClick(date: string) {
  if (!canManageSchedule.value) return
  selectedDate.value = date
  showCreateDialog.value = true
}

function onAddButtonClick() {
  if (!canManageSchedule.value) return
  selectedDate.value = undefined
  showCreateDialog.value = true
}

async function onEventClick(eventId: number) {
  try {
    const res = await scheduleApi.getSchedule('organization', orgSlug, eventId)
    // 詳細 GET もネスト ScheduleResponse のため平坦化してから EventDetailPanel へ渡す。
    selectedEvent.value = toFlatScheduleEvent(res.data as NestedScheduleResponse)
    selectedEventId.value = eventId
    showDetailPanel.value = true
  } catch (error) {
    handleApiError(error, '予定詳細')
  }
}

function onEditEvent() {
  if (!detailAccess.value.canEdit) return
  showDetailPanel.value = false
  showEditDialog.value = true
}

const deleteLock = useScheduleDeleteLock()

async function onDeleteEvent() {
  if (!detailAccess.value.canDelete) return
  const id = selectedEventId.value
  if (!id || deleteLock.isLocked(id) || !confirm(t('schedule.confirmDelete'))) return
  deleteLock.lock(id)
  try {
    await scheduleApi.deleteSchedule('organization', orgSlug, id)
  } catch (error) {
    deleteLock.unlock(id)
    // 4xx（権限なしの 403 等）は useApi では知らせないため、ここで知らせる（CMP-261230-0440 AC-12）。
    // 予定は残っているので詳細も閉じない。
    handleApiError(error, t('schedule.operation.delete'))
    return
  }
  showDetailPanel.value = false
  refreshing.value = true
  try {
    await refresh()
  } finally {
    refreshing.value = false
  }
}

async function onSaved() {
  refreshing.value = true
  await refresh()
  refreshing.value = false
}

onMounted(async () => {
  await loadPermissions()
  await loadEvents()
  const eventId = Number(route.query.eventId)
  if (Number.isSafeInteger(eventId) && eventId > 0) await onEventClick(eventId)
})
</script>

<template>
  <PageLoading v-if="loading" />
  <div v-else>
    <div class="mb-4 flex flex-col items-start justify-between gap-3 sm:flex-row sm:items-center">
      <PageHeader :title="t('schedule.page_title')" />
      <Button v-if="canManageSchedule" :label="t('schedule.event_add')" class="min-h-11 min-w-11" icon="pi pi-plus" @click="onAddButtonClick" />
    </div>

    <div class="grid grid-cols-1 gap-6 lg:grid-cols-3">
      <div class="lg:col-span-2">
        <SectionCard :class="{ 'opacity-60': refreshing }">
          <CalendarGrid
            :year="currentYear"
            :month="currentMonth"
            :events="events"
            @date-click="onDateClick"
            @event-click="onEventClick"
            @prev-month="onPrevMonth"
            @next-month="onNextMonth"
          />
        </SectionCard>
      </div>

      <div>
        <SectionCard v-if="showDetailPanel && selectedEvent">
          <EventDetailPanel
            :event="selectedEvent!"
            scope-type="organization"
            :scope-id="orgSlug"
            :can-edit="detailAccess.canAdminister"
            :can-manage-schedule="detailAccess.canEdit"
            :can-delete="detailAccess.canDelete"
            :deleting="deleteLock.isLocked(selectedEventId)"
            :can-manage-comment-settings="detailAccess.canManageCommentSettings"
            @edit="onEditEvent"
            @delete="onDeleteEvent"
            @responded="refresh"
          />
        </SectionCard>
        <SectionCard v-else>
          <DashboardEmptyState icon="pi pi-calendar" :message="t('schedule.selectEvent')" />
        </SectionCard>
      </div>
    </div>

    <!-- 作成ダイアログ -->
    <ScheduleEventForm
      v-model:visible="showCreateDialog"
      scope-type="organization"
      :scope-id="orgSlug"
      :initial-date="selectedDate"
      @saved="onSaved"
    />

    <!-- 編集ダイアログ -->
    <ScheduleEventForm
      v-model:visible="showEditDialog"
      scope-type="organization"
      :scope-id="orgSlug"
      :schedule-id="selectedEventId"
      @saved="onSaved"
    />
  </div>
</template>
