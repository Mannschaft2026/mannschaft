<script setup lang="ts">
/**
 * F22.1 統合「要対応」ウィジェット（⑧）。
 *
 * 設計書: docs/features/F22.1_swipe_scope_dashboard/04_widgets.md §5
 * - 回覧板 / アンケート / 出席確認 / 確認通知 の 4 区分を 1 枚に集約。
 * - 確認通知（CMP-261002-1602）は表示設定に依らず、未確認があるときだけ出す（ScopeActionRequiredConfirmableSection）。
 * - ビューポート進入時に GET /dashboard/{scope}/{id}/action-required を遅延取得（02 §3.3）。
 * - 各ドメインの per-scope 認可は BE 側で必ず通る。FE は集計結果を表示するのみ。
 * - 各アイテムクリックでモーダルを開き、ページ遷移なしで回答・押印できる。
 */
import type {
  ScopeTabType,
  CirculationActionItem,
  SurveyActionItem,
  AttendanceActionItem,
} from '~/types/dashboard-scope'

const props = defineProps<{
  scopeType: ScopeTabType
  scopeId: string
  sections?: { circulation: boolean; survey: boolean; attendance: boolean; confirmable?: boolean }
}>()

const {
  summary, loading, errorKey, loaded, rootEl,
  fetchSummary, decrementCirculation, decrementSurvey, decrementAttendance,
} = useScopeActionRequiredSummary(() => ({ scopeType: props.scopeType, scopeId: props.scopeId }))

// === モーダル状態 ===
const circulationModal = ref<{ visible: boolean; item: CirculationActionItem | null }>({
  visible: false,
  item: null,
})
const surveyModal = ref<{ visible: boolean; item: SurveyActionItem | null }>({
  visible: false,
  item: null,
})
const attendanceModal = ref<{ visible: boolean; item: AttendanceActionItem | null }>({
  visible: false,
  item: null,
})

const sectionVisible = (key: 'circulation' | 'survey' | 'attendance' | 'confirmable') => props.sections?.[key] ?? true
const visibleActionCount = computed(() => !summary.value ? 0 :
  (sectionVisible('circulation') ? summary.value.circulation.unconfirmedCount : 0)
  + (sectionVisible('survey') ? summary.value.survey.unansweredCount : 0)
  + (sectionVisible('attendance') ? summary.value.attendance.unansweredCount : 0)
  + (sectionVisible('confirmable') ? summary.value.confirmable.unconfirmedCount : 0),
)
const isEmpty = computed(
  () => loaded.value && visibleActionCount.value === 0,
)
// 回覧板・アンケート・出席確認が全部 OFF のスコープは、未確認の確認通知が無ければウィジェットごと出さない。
// 件数は 1 回の取得で分かるので、確認通知の有無のために追加の API 呼び出しは増えない。
const onlyConfirmable = computed(
  () => !sectionVisible('circulation') && !sectionVisible('survey') && !sectionVisible('attendance'),
)
const hideCard = computed(
  () => onlyConfirmable.value && !errorKey.value && (!loaded.value || isEmpty.value),
)

const surveyListPath = computed(() =>
  props.scopeType === 'TEAM'
    ? `/teams/${props.scopeId}/surveys`
    : `/organizations/${props.scopeId}/surveys`,
)

const circulationPath = computed(() =>
  props.scopeType === 'TEAM'
    ? `/teams/${props.scopeId}/circulation`
    : `/organizations/${props.scopeId}/circulation`,
)

const schedulePath = computed(() =>
  props.scopeType === 'TEAM'
    ? `/teams/${props.scopeId}/schedule`
    : `/organizations/${props.scopeId}/schedule`,
)

// 取得の起点はビューポート進入だが、親・テストから明示的に取得させられるよう公開する。
defineExpose({ fetchSummary })

// === 件数減算 ===
const onCirculationConfirmed = () => decrementCirculation(circulationModal.value.item?.id)
const onSurveySubmitted = () => decrementSurvey(surveyModal.value.item?.id)
const onAttendanceSubmitted = () => decrementAttendance(attendanceModal.value.item?.scheduleId)
</script>

<template>
  <div ref="rootEl">
    <SectionCard v-if="!hideCard" :title="$t('swipeWidgets.actionRequired.title')">
      <div v-if="loading" class="py-4 text-center text-sm text-surface-500">
        <i class="pi pi-spin pi-spinner" />
      </div>

      <Message v-else-if="errorKey" severity="error" :closable="false">
        {{ $t(errorKey) }}
      </Message>

      <DashboardEmptyState
        v-else-if="isEmpty"
        icon="pi pi-check-circle"
        :message="$t('swipeWidgets.actionRequired.empty')"
      />

      <div v-else-if="summary" class="flex flex-col gap-3">
        <!-- 回覧板 -->
        <div v-if="sectionVisible('circulation')">
          <button
            type="button"
            class="flex w-full items-center justify-between text-left text-sm font-medium hover:text-primary"
            @click="navigateTo(circulationPath)"
          >
            <span><i class="pi pi-clipboard mr-2" />{{ $t('swipeWidgets.actionRequired.circulation') }}</span>
            <span class="text-surface-500">
              {{ $t('swipeWidgets.actionRequired.unconfirmed', { count: summary.circulation.unconfirmedCount }) }}
              <i class="pi pi-chevron-right ml-1 text-xs" />
            </span>
          </button>
          <ul class="mt-1 ml-6 list-none text-xs text-surface-500">
            <li v-for="item in summary.circulation.items" :key="item.id">
              <button
                type="button"
                class="w-full truncate text-left hover:text-primary"
                :data-testid="`action-required-circulation-${item.id}`"
                @click="circulationModal = { visible: true, item }"
              >
                {{ item.title }}
              </button>
            </li>
          </ul>
        </div>

        <!-- アンケート -->
        <div v-if="sectionVisible('survey')">
          <button
            type="button"
            class="flex w-full items-center justify-between text-left text-sm font-medium hover:text-primary"
            @click="navigateTo(surveyListPath)"
          >
            <span><i class="pi pi-file-edit mr-2" />{{ $t('swipeWidgets.actionRequired.survey') }}</span>
            <span class="text-surface-500">
              {{ $t('swipeWidgets.actionRequired.unanswered', { count: summary.survey.unansweredCount }) }}
              <i class="pi pi-chevron-right ml-1 text-xs" />
            </span>
          </button>
          <ul class="mt-1 ml-6 list-none text-xs text-surface-500">
            <li v-for="item in summary.survey.items" :key="item.id">
              <button
                type="button"
                class="w-full truncate text-left hover:text-primary"
                :data-testid="`action-required-survey-${item.id}`"
                @click="surveyModal = { visible: true, item }"
              >
                {{ item.title }}
              </button>
            </li>
          </ul>
        </div>

        <!-- 出席確認 -->
        <div v-if="sectionVisible('attendance')">
          <button
            type="button"
            class="flex w-full items-center justify-between text-left text-sm font-medium hover:text-primary"
            @click="navigateTo(schedulePath)"
          >
            <span><i class="pi pi-check-square mr-2" />{{ $t('swipeWidgets.actionRequired.attendance') }}</span>
            <span class="text-surface-500">
              {{ $t('swipeWidgets.actionRequired.unanswered', { count: summary.attendance.unansweredCount }) }}
              <i class="pi pi-chevron-right ml-1 text-xs" />
            </span>
          </button>
          <ul class="mt-1 ml-6 list-none text-xs text-surface-500">
            <li v-for="item in summary.attendance.items" :key="item.scheduleId">
              <button
                type="button"
                class="w-full truncate text-left hover:text-primary"
                :data-testid="`action-required-attendance-${item.scheduleId}`"
                @click="attendanceModal = { visible: true, item }"
              >
                {{ item.eventTitle }}
              </button>
            </li>
          </ul>
        </div>

        <ScopeActionRequiredConfirmableSection
          v-if="sectionVisible('confirmable') && summary.confirmable.unconfirmedCount > 0"
          :unconfirmed-count="summary.confirmable.unconfirmedCount"
          :items="summary.confirmable.items"
        />
      </div>
    </SectionCard>
  </div>

  <!-- 回覧板確認モーダル -->
  <CirculationConfirmModal
    v-if="sectionVisible('circulation') && circulationModal.item"
    :visible="circulationModal.visible"
    :item="circulationModal.item"
    :scope-type="scopeType"
    :scope-id="scopeId"
    @update:visible="circulationModal.visible = $event"
    @confirmed="onCirculationConfirmed"
  />

  <!-- アンケート回答モーダル -->
  <SurveyAnswerModal
    v-if="sectionVisible('survey') && surveyModal.item"
    :visible="surveyModal.visible"
    :item="surveyModal.item"
    :scope-type="scopeType"
    :scope-id="scopeId"
    @update:visible="surveyModal.visible = $event"
    @submitted="onSurveySubmitted"
  />

  <!-- 出席確認モーダル -->
  <AttendanceQuickModal
    v-if="sectionVisible('attendance') && attendanceModal.item"
    :visible="attendanceModal.visible"
    :item="attendanceModal.item"
    :scope-type="scopeType"
    :scope-id="scopeId"
    @update:visible="attendanceModal.visible = $event"
    @submitted="onAttendanceSubmitted"
  />
</template>
