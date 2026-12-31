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
const teamSlug = String(route.params.slug)
const scheduleApi = useScheduleApi()
const { handleApiError } = useErrorHandler()
const { markIfDenied } = useScopeNotFound()
const roleAccess = useRoleAccess('team', teamSlug)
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
  const res = await scheduleApi.listSchedules('team', teamSlug, { from, to, size: 100 })
  // BE はネスト ScheduleResponse を返すため、平坦な CalendarEventItem へ変換する。
  return toCalendarEventItems(res.data as NestedScheduleResponse[], 'TEAM')
}

const { currentYear, currentMonth, events, loading, loadEvents, refresh, onPrevMonth, onNextMonth } =
  useCalendarEvents(fetcher, {
    cacheHalfMonths: 2,
    // 一覧（主 API）が 403/404 なら共通の「見つかりません」へ（CMP-261125-1108）
    onError: (e) => { markIfDenied(e) },
  })

// モバイルのリストビュー用: 表示中の月のイベントを実際の時系列（瞬間）昇順に並べる。
// ISO 文字列のまま localeCompare すると、時差の異なる予定（例: +09:00 と Z）が
// 文字列としての大小関係で並んでしまい、実際の前後関係と食い違う（Codex 検分指摘）。
// 必ず Date.parse で瞬間へ変換してから比較する。
const sortedEvents = computed(() =>
  [...events.value].sort((a, b) => Date.parse(a.startAt) - Date.parse(b.startAt)),
)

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
    const res = await scheduleApi.getSchedule('team', teamSlug, eventId)
    // 詳細 GET もネスト ScheduleResponse のため平坦化してから EventDetailPanel へ渡す。
    selectedEvent.value = toFlatScheduleEvent(res.data as NestedScheduleResponse)
    selectedEventId.value = eventId
    showDetailPanel.value = true
  } catch (error) {
    handleApiError(error, t('schedule.operation.detail'))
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
    await scheduleApi.deleteSchedule('team', teamSlug, id)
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
    <div class="mb-4 flex flex-wrap items-center justify-between gap-3">
      <PageHeader :title="$t('schedule.page_title')" />
      <div class="flex min-w-0 flex-wrap items-center gap-2">
        <NuxtLink :to="`/teams/${teamSlug}/schedule-keeps`">
          <Button :label="$t('scheduleKeep.title')" icon="pi pi-bookmark" outlined class="min-h-11 min-w-11" data-testid="schedule-keep-nav-link" />
        </NuxtLink>
        <Button v-if="canManageSchedule" :label="$t('schedule.event_add')" icon="pi pi-plus" class="min-h-11" @click="onAddButtonClick" />
      </div>
    </div>

    <!-- ===== モバイル（<768px）: リストビュー既定 ===== -->
    <!-- カレンダーはタップしないと時刻/詳細が見えず即時性が無いため、狭幅では
         日付・時刻・タイトルを 1 行で即時可視化するリストを既定にする。 -->
    <div class="md:hidden">
      <ScheduleMobileListView
        :year="currentYear"
        :month="currentMonth"
        :events="sortedEvents"
        scope-type="team"
        :scope-id="teamSlug"
        :empty-message="$t('schedule.list.empty')"
        :dimmed="refreshing"
        @prev-month="onPrevMonth"
        @next-month="onNextMonth"
        @open="(ev) => onEventClick(ev.id)"
        @responded="refresh"
      />

      <!-- 行タップ時の詳細（モバイルはインライン表示） -->
      <SectionCard v-if="showDetailPanel && selectedEvent" class="mt-4">
        <EventDetailPanel
          :event="selectedEvent!"
          scope-type="team"
          :scope-id="teamSlug"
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
    </div>

    <!-- ===== デスクトップ（768px以上）: 従来のカレンダー主体UI（不変） ===== -->
    <div class="hidden grid-cols-1 gap-6 md:grid lg:grid-cols-3">
      <!-- カレンダー -->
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

      <!-- イベント詳細サイドパネル -->
      <div>
        <SectionCard v-if="showDetailPanel && selectedEvent">
          <EventDetailPanel
            :event="selectedEvent!"
            scope-type="team"
            :scope-id="teamSlug"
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
        <SectionCard v-else class="p-8">
          <DashboardEmptyState icon="pi pi-calendar" :message="$t('schedule.selectEvent')" />
        </SectionCard>
      </div>
    </div>

    <!-- 作成ダイアログ -->
    <ScheduleEventForm
      v-model:visible="showCreateDialog"
      scope-type="team"
      :scope-id="teamSlug"
      :initial-date="selectedDate"
      @saved="onSaved"
    />

    <!-- 編集ダイアログ -->
    <ScheduleEventForm
      v-model:visible="showEditDialog"
      scope-type="team"
      :scope-id="teamSlug"
      :schedule-id="selectedEventId"
      @saved="onSaved"
    />
  </div>
</template>
