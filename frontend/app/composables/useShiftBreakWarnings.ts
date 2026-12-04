import type { ShiftBreakWarning, ShiftSlotResponse } from '~/types/shift'

/**
 * シフト表の休憩不足の警告（労働基準法34条。CMP-260909-2155）を BE から取得して保持する。
 *
 * 判定は BE（`GET /api/v1/shifts/schedules/{id}/break-warnings`）に置き、FE では計算しない
 * （将来のネイティブアプリと判定を二重化しないため）。枠一覧（`slots`）が置き換わるたびに取り直すので、
 * 割当の追加・移動・解除・自動割当の確定の後に警告が追従する。
 *
 * 警告は管理者の形の閲覧に限られる API のため、`enabled` が false のあいだは呼ばない（空のまま）。
 * 取得の失敗は握りつぶさず `error` に保持し、画面で再試行を出す。
 */
export function useShiftBreakWarnings(
  scheduleId: Ref<number>,
  slots: Ref<ShiftSlotResponse[]>,
  enabled: Ref<boolean>,
) {
  const shiftApi = useShiftApi()
  const warnings = ref<ShiftBreakWarning[]>([])
  const error = shallowRef<unknown>()
  let latestLoad = 0

  async function reload(): Promise<void> {
    const load = ++latestLoad
    if (!enabled.value) {
      warnings.value = []
      error.value = undefined
      return
    }
    const requestedSchedule = scheduleId.value
    try {
      const res = await shiftApi.getBreakWarnings(requestedSchedule)
      // 古い応答（後から開始した取得がある）と別スケジュールの応答は捨てる。
      if (load !== latestLoad || requestedSchedule !== scheduleId.value) return
      warnings.value = res.data
      error.value = undefined
    } catch (e) {
      if (load !== latestLoad) return
      // 古い警告を残すと、直した割当に対して誤った警告を出し続けるので空にし、失敗を画面に出す。
      warnings.value = []
      error.value = e
    }
  }

  watch([slots, enabled, scheduleId], () => {
    void reload()
  })

  return { warnings, error, reload }
}
