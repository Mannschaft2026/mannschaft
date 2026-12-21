import { computed, ref, watch, type Ref } from 'vue'
import type { AttendancePermissions } from '~/composables/useAttendancePermissionsApi'
import { createLatestGuard } from '~/utils/latestRequest'

/** API エラーが HTTP 403 かを判定する（ofetch の statusCode / status の両方を見る）。 */
export function isAttendanceForbiddenError(e: unknown): boolean {
  const err = e as { statusCode?: number; status?: number } | null
  return err?.statusCode === 403 || err?.status === 403
}

/**
 * 学校出欠の教員用画面の出し分け（CMP-261001-0630 AC-18）。
 *
 * FE は独自にロールを判定せず、BE の判定結果 API（GET /attendance/permissions）の値のみで出し分ける。
 * 403 は握りつぶさず forbidden として保持し、画面側で「権限がありません」を明示する。
 * 取得に失敗した場合は fail-closed（全て false）とし、共通エラーハンドラへ渡す。
 * 取得失敗（loadFailed）は拒否（権限なし）と区別し、画面は再試行可能なエラー状態を出す。
 * 照会中 / 許可 / 拒否 / 取得失敗 の4状態は ready・loadFailed・forbidden・canView で表す。
 */
export function useAttendancePermissions(teamId: Ref<string>) {
  const api = useAttendancePermissionsApi()
  const { handleApiError } = useErrorHandler()

  const permissions = ref<AttendancePermissions | null>(null)
  const loaded = ref(false)
  const forbidden = ref(false)
  /** 403 以外で権限照会に失敗した（権限なしとは別。再試行で復旧しうる）。 */
  const loadFailed = ref(false)
  /** 照会が完了し、成功または 403 で結論が出ている（失敗・照会中は false）。 */
  const ready = computed(() => loaded.value && !loadFailed.value)

  const canView = computed(() => permissions.value?.canView === true)
  const canRecordDaily = computed(() => permissions.value?.canRecordDaily === true)
  const canRecordPeriod = computed(() => permissions.value?.canRecordPeriod === true)
  const latestRequest = createLatestGuard()

  /** チーム切替時は、前チームの資格・結論を即座に破棄する（遅い旧応答は latestRequest で捨てる）。 */
  function clear(): void {
    latestRequest.next()
    permissions.value = null
    loaded.value = false
    forbidden.value = false
    loadFailed.value = false
  }
  watch(teamId, clear, { flush: 'sync' })

  async function loadPermissions() {
    const isLatest = latestRequest.next()
    const requestedTeamId = teamId.value
    const isCurrent = () => isLatest() && requestedTeamId === teamId.value
    if (!requestedTeamId) return
    loaded.value = false
    loadFailed.value = false
    permissions.value = null
    forbidden.value = false
    try {
      const response = await api.getPermissions(requestedTeamId)
      if (!isCurrent()) return
      if (response == null) throw new Error('Attendance permissions missing')
      permissions.value = response
      return { permissions: response, isCurrent }
    } catch (e) {
      if (!isCurrent()) return
      permissions.value = null
      if (isAttendanceForbiddenError(e)) {
        forbidden.value = true
      } else {
        loadFailed.value = true
        handleApiError(e, 'school.attendance.permissions.load')
      }
    } finally {
      if (isCurrent()) loaded.value = true
    }
    return { permissions: null, isCurrent }
  }

  return {
    permissions,
    loaded,
    forbidden,
    loadFailed,
    ready,
    canView,
    canRecordDaily,
    canRecordPeriod,
    loadPermissions,
  }
}
