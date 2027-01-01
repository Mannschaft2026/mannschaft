<script setup lang="ts">
import { useScheduleDelegationSummary } from '~/composables/schedule/useScheduleDelegationSummary'
import type { MatchOrgOption } from '~/composables/match/useMatchOrgContext'

const props = defineProps<{
  event: {
    id: number
    /** 親 schedules 行の ID（BE CalendarEntryResponse.scheduleId・設計書 §1.5 / AC-07(b)）。null ならコメント欄非表示。 */
    scheduleId?: number | null
    /** 予定が属する組織の数値 ID（あれば試合はその組織の下に作る。無ければ組織セレクタ／代表親組織）。 */
    organizationId?: number | null
    title: string
    description: string | null
    location: string | null
    startAt: string
    endAt: string
    allDay: boolean
    status: string
    categoryName: string | null
    categoryColor: string | null
    createdBy: { displayName: string }
    attendanceRequired: boolean
    myAttendance: string | null
    attendanceStats: { yes: number; no: number; maybe: number; pending: number; total: number } | null
    targetMode?: 'ALL_MEMBERS' | 'SELECTED_MEMBERS'
    targetCount?: number
    targets?: Array<{
      userId: number
      displayName: string
      avatarUrl: string | null
      calendarColor: string | null
    }>
  }
  scopeType: 'team' | 'organization'
  scopeId: string
  /**
   * 管理者向けの補助表示（予約タスク・代理出席件数・組織出欠の内訳）を出せるか（ADMIN/DEPUTY_ADMIN）。
   * 編集・削除・コメント欄の受付の開閉の可否には使わない（それぞれ下の専用の props で渡す）。
   */
  canEdit: boolean
  /** 編集ボタン（BE の PATCH と同じ条件。utils/scheduleDetailAccess.ts）。 */
  canManageSchedule?: boolean
  /** 削除ボタン（BE の DELETE と同じ条件。MEMBER は本人作成か DELETE_OTHERS_CONTENT が要る）。 */
  canDelete?: boolean
  /** この予定の削除を送信中（ゴミ箱を loading にして押せなくする）。 */
  deleting?: boolean
  /** コメント欄の受付の開閉（スコープ ADMIN か予定の作成者だけ。DEPUTY_ADMIN は不可）。 */
  canManageCommentSettings?: boolean
  skipDelegations?: boolean
  scopeName?: string | null
  scopeIconUrl?: string | null
  showAudience?: boolean
  /** 通知リンク（?commentId=）から遷移してきた場合のハイライト対象コメント ID（設計書 §6.4）。 */
  highlightCommentId?: string | null
}>()

const emit = defineEmits<{
  edit: []
  delete: []
  responded: []
  /** ハイライト処理（発見/未発見いずれも）が完了し、呼び出し元が commentId クエリを除去してよいタイミング。 */
  'comment-highlighted': []
}>()

const { formatDate, formatDateTime: isoFormatDateTime } = useDatetime()
const { t } = useI18n()
const scheduleApi = useScheduleApi()
const notification = useNotification()

// F08.10 入口④: カレンダー予定（TEAM スコープ）から試合記録へ合流する。
// 予定の publicId(scopeId) を数値 orgId/teamId に解決し、既存 match があれば live を開く・
// 無ければ予定情報をプリフィルして作成 → live へ遷移する（二重起票防止）。
const { resolveContext } = useMatchOrgContext()
const { resolveMatchBySchedule, createMatch } = useMatchApi()
// TEAM スコープ予定のみ記録ボタンを出す（teamId 文脈が要るため・organization/personal では非表示）。
// Bug B 修正: scopeId が空の場合（個人予定）はボタンを非表示にする。
// 試合は範囲外（先行リリース A4-5 T6）。閉鎖・未取得・取得失敗（fail-closed）では記録ボタン・組織選択・補足を描かず、
// 組織解決（/me/teams）・既存試合の照会（by-schedule）・作成（POST matches）の要求も出さない。開放が確定したら取り直す。
const scopeOpen = useExtendedScopeOpen()
const { isRouteAvailable } = useRouteAvailability()
const canRecordMatch = computed(() => scopeOpen.value && props.scopeType === 'team' && !!props.scopeId)
const recordingMatch = ref(false)

// 試合を作る組織: 予定が組織に属していればその組織。属していなければ、チームの親組織が複数のとき
// 既定の組織を置かずセレクタで必ず選ばせる（選ぶまで作成できない。黙って代表親組織を使わない）。
// ※ 現行の呼び出し元（calendar.vue 等）は event.organizationId を渡さないため、通常はこの経路になる。
const matchOrganizations = ref<MatchOrgOption[]>([])
const selectedOrgId = ref<number | null>(null)
const matchOrgId = ref<number | null>(null)
const showOrgSelect = computed(
  () => canRecordMatch.value && props.event.organizationId == null && matchOrganizations.value.length > 1,
)

/** 親組織が複数・予定に組織が無い・まだ選んでいない: 選ぶまで作成できない。 */
const needsOrgChoice = computed(() => showOrgSelect.value && selectedOrgId.value === null)

/**
 * 親組織の解決が終わるまでは、親組織が複数かどうか分からない。その間に押されると
 * 代表親組織で作られてしまうため、予定に組織が無い場合は解決完了まで作成できない。
 */
const matchOrgsLoaded = ref(false)
const orgResolving = computed(
  () => canRecordMatch.value && props.event.organizationId == null && !matchOrgsLoaded.value,
)
/** 記録ボタンを押せない（組織の解決中、または選択待ち）。 */
const recordBlocked = computed(() => orgResolving.value || needsOrgChoice.value)

async function loadMatchOrganizations(): Promise<void> {
  if (!canRecordMatch.value) return
  try {
    const ctx = await resolveContext(props.scopeId, { orgId: selectedOrgId.value })
    // 解決中に閉鎖へ変わったら、旧結果を出さない
    if (!scopeOpen.value) return
    matchOrganizations.value = ctx?.organizations ?? []
    // 選択が必要なうちは既定（代表親組織）を見せない（セレクタは未選択の表示になる）
    matchOrgId.value = needsOrgChoice.value ? null : (ctx?.orgId ?? null)
  } finally {
    matchOrgsLoaded.value = true
  }
}

function onSelectMatchOrg(id: number): void {
  selectedOrgId.value = id
  void loadMatchOrganizations()
}

onMounted(loadMatchOrganizations)
watch(() => props.scopeId, () => {
  selectedOrgId.value = null
  matchOrgsLoaded.value = false
  void loadMatchOrganizations()
})
// 閉鎖状態が後から確定したとき: 開放→組織解決を取り直す、閉鎖→旧状態（組織の選択肢・選択）を捨てる
watch(scopeOpen, (open) => {
  selectedOrgId.value = null
  matchOrgsLoaded.value = false
  matchOrganizations.value = []
  matchOrgId.value = null
  if (open) void loadMatchOrganizations()
})

/** 試合の live 画面へ移る。遷移先が閉鎖中・未取得なら移らない（共通の判定 isRouteAvailable を通す）。 */
async function openLive(matchId: string | number, orgQuery: { org: string }): Promise<void> {
  if (!isRouteAvailable(`/teams/${props.scopeId}/matches/${matchId}/live`)) return
  await navigateTo({ path: `/teams/${props.scopeId}/matches/${matchId}/live`, query: orgQuery })
}

async function recordMatch(): Promise<void> {
  if (!canRecordMatch.value || recordingMatch.value || recordBlocked.value) return
  recordingMatch.value = true
  try {
    // 予定の組織があればそれ、無ければセレクタの選択（未選択は代表親組織）
    const ctx = await resolveContext(props.scopeId, {
      orgId: props.event.organizationId ?? selectedOrgId.value,
    })
    // 解決中に閉鎖へ変わったら、以降の照会・作成へ進まない
    if (!scopeOpen.value) return
    if (!ctx) {
      // Bug C 修正: ctx が null の場合（チームが組織に所属していない等）はユーザーへ通知する。
      // 以前のコメント「composable 内で通知済み」は誤記で、実際には通知されていなかった。
      notification.warn(t('match.entry.no_org_for_record'))
      return
    }
    // 予定の組織がこのチームの親組織でない場合は、代表親組織へ落とさず止める
    if (ctx.orgInvalid || ctx.orgId === null) {
      notification.warn(t('match.org_select.invalid'))
      return
    }
    // 初回の組織取得が失敗していた（ctx が null で組織が空のまま）場合でも、ここで取り直した結果が
    // 複数の親組織なら選択を飛ばさない。代表親組織で作らず、セレクタを出して選ばせる。
    if (
      props.event.organizationId == null &&
      selectedOrgId.value === null &&
      ctx.organizations.length > 1
    ) {
      matchOrganizations.value = ctx.organizations
      matchOrgId.value = null
      return
    }
    const orgQuery = { org: String(ctx.orgId) }

    // 1) この予定に紐づく既存 match があれば live を開く
    const existing = await resolveMatchBySchedule(ctx.orgId, ctx.teamId, props.event.id)
    if (!scopeOpen.value) return
    if (existing?.id) {
      await openLive(existing.id, orgQuery)
      return
    }

    // 2) 無ければ予定情報をプリフィルして作成（kind 既定=PRACTICE・相手名/日時/会場は取れる範囲）
    // BE CreateMatchRequest.kickoffAt は LocalDateTime（タイムゾーンなし）のため、
    // ScheduleResponse.time.startAt の OffsetDateTime 形式（"+09:00" 等）のオフセットを除去する。
    const kickoffAtLocal = props.event.startAt.replace(/[+-]\d{2}:\d{2}$/, '')
    const created = await createMatch(ctx.orgId, ctx.teamId, {
      kind: 'PRACTICE',
      opponentName: props.event.title,
      scheduleId: props.event.id,
      kickoffAt: kickoffAtLocal,
      venue: props.event.location ?? undefined,
    })
    if (created.id) {
      await openLive(created.id, orgQuery)
    }
  } catch {
    // エラーは composable 内で通知済み（症状は隠さない）
  } finally {
    recordingMatch.value = false
  }
}

function formatDateTime(dateStr: string, allDay: boolean): string {
  if (allDay) return formatDate(dateStr)
  return isoFormatDateTime(dateStr)
}

// 機能55: 予約タスク（PENDING の取消対応）
interface ScheduledTaskView {
  id: string
  taskType: string
  scheduledAt: string
  status: string
}
const scheduledTasks = ref<ScheduledTaskView[]>([])
const cancellingTaskId = ref<string | null>(null)

const taskTypeLabel = computed<Record<string, string>>(() => ({
  SURVEY: t('schedule.scheduled_task.type_survey'),
  ATTENDANCE: t('schedule.scheduled_task.type_attendance'),
}))

const taskStatusConfig = computed<Record<string, { label: string; severity: string }>>(() => ({
  PENDING: { label: t('schedule.scheduled_task.status_pending'), severity: 'info' },
  CREATED: { label: t('schedule.scheduled_task.status_created'), severity: 'success' },
  CANCELLED: { label: t('schedule.scheduled_task.status_cancelled'), severity: 'secondary' },
  FAILED: { label: t('schedule.scheduled_task.status_failed'), severity: 'danger' },
}))

/** 予約タスクの取得の世代。予定・権限が切り替わった後に届いた前の応答を反映しない。 */
let scheduledTasksGeneration = 0

async function loadScheduledTasks() {
  const generation = ++scheduledTasksGeneration
  try {
    const res = await scheduleApi.getSchedule(props.scopeType, props.scopeId, props.event.id)
    if (generation !== scheduledTasksGeneration) return
    const data = (res as { data: Record<string, unknown> }).data ?? {}
    const raw = (data.scheduledTasks as ScheduledTaskView[] | undefined) ?? []
    scheduledTasks.value = raw
  } catch {
    // 補助表示なので失敗時は空扱いで継続
    if (generation === scheduledTasksGeneration) scheduledTasks.value = []
  }
}

async function cancelTask(taskId: string) {
  cancellingTaskId.value = taskId
  try {
    await scheduleApi.cancelScheduledTask(props.scopeType, props.scopeId, props.event.id, taskId)
    notification.success(t('schedule.scheduled_task.cancel_success'))
    await loadScheduledTasks()
  } catch {
    notification.error(t('schedule.scheduled_task.cancel_failed'))
  } finally {
    cancellingTaskId.value = null
  }
}

const statusConfig = computed<Record<string, { label: string; severity: string }>>(() => ({
  DRAFT: { label: t('schedule.status.draft'), severity: 'secondary' },
  PUBLISHED: { label: t('schedule.status.published'), severity: 'success' },
  SCHEDULED: { label: t('schedule.status.scheduled'), severity: 'success' },
  CANCELLED: { label: t('schedule.status.cancelled'), severity: 'danger' },
  COMPLETED: { label: t('schedule.status.completed'), severity: 'secondary' },
}))

const { count: delegationCount, error: delegationError, reload: reloadDelegations } =
  useScheduleDelegationSummary(() => ({
    scheduleId: props.event.id,
    scopeType: props.scopeType,
    scopeId: props.scopeId,
    canEdit: props.canEdit,
    skip: props.skipDelegations ?? false,
  }))

// 機能55: 予約タスクは編集権限者かつチーム/組織スコープにのみ表示・取消可能。
// 個人予定（scopeId が空）の場合は GET /teams//schedules/{id} の二重スラッシュを避けるためスキップする。
// 呼び出し元が権限を非同期に確定する（/calendar 等）ため、マウント時の一度きりではなく、
// 権限の確定・予定の切替のたびに読み直す（CMP-261230-0440 AC-8。確定前に見て読み込まないままにしない）。
watch(
  () => [props.canEdit, props.scopeType, props.scopeId, props.event.id] as const,
  ([canEdit, , scopeId]) => {
    ++scheduledTasksGeneration
    scheduledTasks.value = []
    if (canEdit && scopeId) void loadScheduledTasks()
  },
  { immediate: true },
)
</script>

<template>
  <div class="space-y-4">
    <!-- ヘッダー -->
    <div class="flex items-start justify-between">
      <div>
        <div class="flex items-center gap-2">
          <h2 class="text-xl font-bold">{{ event.title }}</h2>
          <Tag
            v-if="event.categoryName"
            :value="event.categoryName"
            :style="{ backgroundColor: (event.categoryColor ?? '#6366f1') + '20', color: event.categoryColor ?? '#6366f1' }"
            rounded
          />
        </div>
        <Tag
          :value="statusConfig[event.status]?.label ?? event.status"
          :severity="statusConfig[event.status]?.severity ?? 'secondary'"
          class="mt-1"
          rounded
        />
      </div>
      <div v-if="canManageSchedule || canDelete" class="flex gap-1">
        <Button v-if="canManageSchedule" icon="pi pi-pencil" text rounded size="small" class="min-h-11 min-w-11" :aria-label="t('button.edit')" data-testid="schedule-edit" @click="emit('edit')" />
        <Button v-if="canDelete" icon="pi pi-trash" text rounded size="small" severity="danger" class="min-h-11 min-w-11" :aria-label="t('button.delete')" data-testid="schedule-delete" :loading="deleting" :disabled="deleting" @click="emit('delete')" />
      </div>
    </div>

    <!-- 日時・場所 -->
    <div class="space-y-2 text-sm">
      <div class="flex items-center gap-2">
        <i class="pi pi-calendar text-surface-400" />
        <span>{{ formatDateTime(event.startAt, event.allDay) }} 〜 {{ formatDateTime(event.endAt, event.allDay) }}</span>
      </div>
      <div v-if="event.location" class="flex items-center gap-2">
        <i class="pi pi-map-marker text-surface-400" />
        <span>{{ event.location }}</span>
      </div>
      <div v-if="scopeName" class="flex items-center gap-2">
        <div class="w-5 h-5 rounded-full overflow-hidden flex items-center justify-center bg-surface-200 text-surface-600 text-xs font-bold flex-shrink-0 dark:bg-surface-600 dark:text-surface-200">
          <img v-if="scopeIconUrl" :src="scopeIconUrl" class="w-full h-full object-cover" alt="">
          <span v-else>{{ scopeName.charAt(0) }}</span>
        </div>
        <span>{{ scopeName }}</span>
      </div>
      <div v-if="event.createdBy" class="flex items-center gap-2">
        <i class="pi pi-user text-surface-400" />
        <span>{{ t('schedule.created_by', { name: event.createdBy.displayName }) }}</span>
      </div>
      <div v-if="showAudience !== false" class="flex items-start gap-2">
        <i class="pi pi-users mt-0.5 text-surface-400" aria-hidden="true" />
        <div class="min-w-0">
          <div class="text-xs text-surface-500">{{ $t('schedule.targetAudience.label') }}</div>
          <ScheduleTargetAudience
            :target-mode="event.targetMode"
            :target-count="event.targetCount"
            :targets="event.targets"
            class="mt-1 text-surface-700 dark:text-surface-200"
          />
        </div>
      </div>
    </div>

    <!-- F08.10 入口④: TEAM スコープ予定のみ「この試合を記録」ボタンを出す -->
    <div v-if="canRecordMatch" data-testid="match-record-section">
      <MatchOrgSelect
        v-if="showOrgSelect"
        :organizations="matchOrganizations"
        :org-id="matchOrgId"
        :sync-query="false"
        @update:org-id="onSelectMatchOrg"
      />
      <Button
        :label="$t('match.entry.record_from_schedule')"
        icon="pi pi-play"
        outlined
        size="small"
        class="w-full min-h-11 min-w-11"
        :loading="recordingMatch"
        :disabled="recordBlocked"
        @click="recordMatch"
      />
      <p class="mt-1 text-xs text-surface-400">{{ $t('match.entry.record_from_schedule_hint') }}</p>
    </div>

    <!-- 説明 -->
    <div v-if="event.description" class="rounded-lg bg-surface-50 p-3 dark:bg-surface-700/50">
      <p class="whitespace-pre-wrap text-sm">{{ event.description }}</p>
    </div>

    <!-- 出欠パネル -->
    <ActivitySchedulePanel v-if="scopeId && event.scheduleId != null" :key="`${scopeType}-${scopeId}-${event.scheduleId}`" :scope-type="scopeType" :scope-id="scopeId" :schedule-id="event.scheduleId" />

    <AttendancePanel
      v-if="event.attendanceRequired"
      :scope-type="scopeType"
      :scope-id="scopeId"
      :schedule-id="event.id"
      :my-attendance="event.myAttendance"
      :stats="event.attendanceStats"
      @responded="emit('responded')"
    />

    <!-- F03.1 (B) 組織出欠のチーム別内訳（組織スコープ + 管理者のみ）。
         認可は BE 側 org-ADMIN 限定 EP。ここでは出し分けの一次フィルタとして
         組織スコープ + canEdit(管理者) + 出欠あり を要求する（403 時はパネル内で明示表示）。 -->
    <AttendanceTeamBreakdownPanel
      v-if="event.attendanceRequired && scopeType === 'organization' && canEdit"
      :org-public-id="scopeId"
      :schedule-id="event.id"
    />

    <!-- 機能55: 予約タスク一覧（管理者 + 1件以上の場合のみ表示） -->
    <div
      v-if="canEdit && scheduledTasks.length > 0"
      class="space-y-2"
    >
      <h3 class="text-sm font-medium">{{ $t('schedule.scheduled_task.label') }}</h3>
      <div
        v-for="task in scheduledTasks"
        :key="task.id"
        class="flex items-center justify-between gap-2 rounded border border-surface-200 p-2 text-sm dark:border-surface-600"
      >
        <div class="flex flex-col gap-0.5">
          <div class="flex items-center gap-2">
            <span class="font-medium">{{ taskTypeLabel[task.taskType] ?? task.taskType }}</span>
            <Tag
              :value="taskStatusConfig[task.status]?.label ?? task.status"
              :severity="taskStatusConfig[task.status]?.severity ?? 'secondary'"
              rounded
            />
          </div>
          <span class="text-xs text-surface-500">{{ isoFormatDateTime(task.scheduledAt) }}</span>
        </div>
        <Button
          v-if="task.status === 'PENDING'"
          :label="$t('schedule.scheduled_task.cancel')"
          icon="pi pi-times"
          text
          size="small"
          severity="danger"
          :loading="cancellingTaskId === task.id"
          @click="cancelTask(task.id)"
        />
      </div>
    </div>

    <!-- F03.10 第四陣 Wave2-B 代理出席件数バッジ（管理者 + 1件以上の場合のみ表示） -->
    <DashboardErrorState
      v-if="delegationError"
      :error="delegationError"
      :title="$t('schedule.detail.delegationError')"
      :show-retry="true"
      testid="schedule-delegation-error"
      @retry="reloadDelegations"
    />
    <div
      v-else-if="canEdit && delegationCount !== null && delegationCount > 0"
      data-testid="schedule-delegation-count"
      class="mt-3 rounded border border-yellow-200 bg-yellow-50 p-2 text-sm dark:border-yellow-800 dark:bg-yellow-900/20"
    >
      <span class="font-medium text-yellow-800 dark:text-yellow-200">{{ $t('proxy.delegation.admin.tab') }}: </span>
      <span class="text-yellow-700 dark:text-yellow-300">{{ delegationCount }}{{ $t('proxy.delegation.admin.count_suffix') }}</span>
    </div>

    <!-- F03.16 予定コメントスレッド。
         親 schedules 行が存在するときのみ表示する（events.schedule_id が NULL のイベントには
         コメントスレッドが成立しない・設計書 §1.5・AC-07(b)）。 -->
    <div v-if="event.scheduleId !== null && event.scheduleId !== undefined" class="border-t border-surface-200 pt-4 dark:border-surface-700">
      <ScheduleCommentSection
        :schedule-id="event.scheduleId"
        :can-manage-settings="canManageCommentSettings"
        :highlight-comment-id="highlightCommentId"
        @highlighted="emit('comment-highlighted')"
      />
    </div>
  </div>
</template>
