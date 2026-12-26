<script setup lang="ts">
import type { ReviewOutcome, ShiftScheduleResponse } from '~/types/shift'
import { isAcceptingChangeRequests } from '~/utils/shiftStatus'
import { useTeamMembers } from '~/composables/team/useTeamMembers'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { team: gateTeam, state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const scheduleId = computed(() => Number(route.params.scheduleId))

const authStore = useAuthStore()
const { getSchedule } = useShiftApi()

// 審査してよいか（CMP-261125-2114: チーム ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
// BE（ShiftChangeRequestFacade / ShiftManageAccessGate）の判定に揃える。判定は useShiftPermission に集約。
// プラットフォームの systemRole ではなく、このチームでの権限で判定する。SYSTEM_ADMIN は特別扱いしない。
// 権限取得に失敗したときは権限なしに倒れ、審査ボタンは出ない。
const { canManageShift, isDeputyWithoutManage, loadPermissions } = useShiftPermission(teamSlug, { autoLoad: false })
const canReview = canManageShift

const {
  requests,
  isLoading,
  processingIds,
  loadError: listError,
  fetchRequests,
  reviewWithOutcome,
  withdraw,
} = useChangeRequest(scheduleId)

const { handleApiError } = useErrorHandler()
// 非在籍・権限なし（403/404）は親シェルの共通「見つかりません」へ。トーストは出さない（CMP-261010-1814）
const { markIfDenied } = useScopeNotFound()
const { getAllMembers } = useTeamMembers()
/** userId → 表示名（GET /teams/{slug}/members/all）。取得失敗は通知し、一覧は「不明なユーザー」で代替する */
const memberNames = ref<Map<number, string>>(new Map())
async function loadMemberNames(): Promise<void> {
  try {
    const res = await getAllMembers(teamSlug.value)
    memberNames.value = new Map(res.data.map(m => [m.userId, m.displayName]))
  } catch (error) {
    memberNames.value = new Map()
    if (markIfDenied(error)) return
    handleApiError(error)
  }
}

const schedule = ref<ShiftScheduleResponse | null>(null)
const loading = ref(true)
/** 初回取得の失敗 */
const initialError = ref<unknown>(null)
/**
 * 取得失敗（空状態とは区別して DashboardErrorState で出す）。
 * 初回取得に加え、作成・審査・取り下げ後の一覧再取得の失敗もここに載る。再試行は初回と同じ load。
 */
const loadError = computed(() => initialError.value ?? listError.value)

const canCreate = computed(() =>
  schedule.value ? isAcceptingChangeRequests(schedule.value.status.status) : false,
)

async function load(): Promise<void> {
  loading.value = true
  initialError.value = null
  try {
    const [scheduleRes, fetchFailure, permissions] = await Promise.all([
      getSchedule(scheduleId.value),
      fetchRequests(),
      loadPermissions(),
      loadMemberNames(),
    ])
    if (fetchFailure) {
      initialError.value = fetchFailure
      return
    }
    // 権限取得の失敗を捨てない。審査ボタンは出さないまま、取得エラーと再試行を見せる。
    if (!permissions.ok) {
      initialError.value = permissions.error
      return
    }
    // URL の slug のチームとシフト表のチームが食い違う画面は存在しないものとして扱う
    // （他チームのシフト表 ID を slug 違いで開かせない。存在オラクルを作らないため 404 相当）。
    // このページ自身のゲート（useTeamAccessGate。親の過去の ok は使い回さない）が取得済みのチーム詳細の numericId を使い、ページ内で getTeam を再取得しない。
    const urlTeamId = gateTeam.value?.numericId
    if (urlTeamId === undefined) {
      initialError.value = new Error('team_numeric_id_missing')
      return
    }
    if (scheduleRes.teamId !== urlTeamId) {
      initialError.value = { statusCode: 404 }
      return
    }
    schedule.value = scheduleRes
  } catch (error) {
    initialError.value = error
  } finally {
    loading.value = false
    if (initialError.value) markIfDenied(initialError.value)
  }
}

onGateOk(load)

async function onSubmitted(): Promise<void> {
  await fetchRequests()
}

/** 通知（成功・競合専用文言・汎用エラー）と一覧再取得は composable 側で済んでいる。ここでは結果だけ返す */
function onReview(
  id: number,
  decision: 'ACCEPTED' | 'REJECTED',
  comment: string | undefined,
  version: number,
): Promise<ReviewOutcome> {
  return reviewWithOutcome(id, decision, comment, version)
}

async function onWithdraw(id: number): Promise<void> {
  await withdraw(id)
}
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div class="mx-auto max-w-4xl space-y-6 px-4 py-6">
        <!-- ページヘッダー（戻る導線は PageHeader の back-to に一本化） -->
        <PageHeader :title="$t('shift.changeRequest.title')" :back-to="`/teams/${teamSlug}/shifts`" />

        <ShiftManageNotice v-if="isDeputyWithoutManage" variant="deputy-requests" />

        <SectionCard v-if="loadError">
          <DashboardErrorState
            :error="loadError"
            testid="change-request-load-error"
            @retry="load"
          />
        </SectionCard>

        <PageLoading v-else-if="loading" />

        <template v-else>
          <!-- 変更依頼作成フォーム。受付外（DRAFT・PUBLISHED 以降）は出さず案内に替える -->
          <ShiftChangeRequestForm
            v-if="canCreate"
            :schedule-id="scheduleId"
            @submitted="onSubmitted"
          />
          <p
            v-else
            data-testid="change-request-closed-notice"
            class="rounded-lg border border-surface-200 bg-surface-50 px-3 py-2 text-sm text-surface-600"
          >
            {{ $t(schedule?.status.status === 'DRAFT' ? 'shift.changeRequest.closedForNewUnpublished' : 'shift.changeRequest.closedForNew') }}
          </p>

          <!-- 変更依頼一覧 -->
          <SectionCard>
            <ShiftChangeRequestList
              :requests="requests"
              :current-user-id="authStore.currentUser?.id ?? null"
              :can-review="canReview"
              :is-loading="isLoading"
              :processing-ids="processingIds"
              :member-names="memberNames"
              :submit-review="onReview"
              @withdraw="onWithdraw"
            />
          </SectionCard>
        </template>
      </div>
    </template>
  </div>
</template>
