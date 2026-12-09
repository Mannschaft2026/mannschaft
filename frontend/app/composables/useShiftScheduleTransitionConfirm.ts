import type { ShiftSlotResponse, ShiftStatusImpactAction } from '~/types/shift'
import { isSlotUnderStaffed } from '~/utils/shiftSlot'

/**
 * F03.5 シフト表の「公開」「アーカイブ」「アーカイブ解除」の確認ダイアログ（CMP-261203-1211 / 1212）。
 *
 * 詳細画面（/shift/{id}）とチーム画面の一覧（ShiftScheduleList）の両方の入口で同じ確認を出すために集約する。
 * 各関数は、利用者が実行を選んだとき true、キャンセル・確認の準備に失敗したときは false を返す。
 * true のときだけ呼び出し側が遷移 API を呼ぶ。準備（枠・影響件数の取得）に失敗した場合はエラーを利用者に見せたうえで
 * false を返す（確認なしで実行へ進めない）。
 */
export function useShiftScheduleTransitionConfirm() {
  const { t } = useI18n()
  const confirm = useConfirm()
  const { handleApiError } = useErrorHandler()
  const { getStatusImpact } = useShiftApi()
  const { listSlots } = useShiftSlotApi()

  function ask(options: {
    header: string
    message: string
    icon: string
    acceptLabel: string
    danger: boolean
  }): Promise<boolean> {
    return new Promise<boolean>((resolve) => {
      confirm.require({
        header: options.header,
        message: options.message,
        icon: options.icon,
        acceptLabel: options.acceptLabel,
        rejectLabel: t('common.cancel'),
        rejectClass: 'p-button-text',
        acceptClass: options.danger ? 'p-button-danger' : undefined,
        accept: () => resolve(true),
        reject: () => resolve(false),
        // × やマスククリックで閉じた場合も実行しない。accept 後に呼ばれても resolve 済みなので無害。
        onHide: () => resolve(false),
      })
    })
  }

  /**
   * 確定公開の確認。公開は全員への通知と ToDo 作成を伴い取り消せないので、実行前に必ず確認する。
   * 人員不足の枠（`isSlotUnderStaffed`）があれば、その数を警告として添える。
   *
   * @param scheduleId 対象のシフト表
   * @param slots 取得済みの枠。省略時（一覧画面）はここで取得する
   */
  async function confirmPublish(scheduleId: number, slots?: readonly ShiftSlotResponse[]): Promise<boolean> {
    let targetSlots = slots
    if (!targetSlots) {
      try {
        targetSlots = await listSlots(scheduleId)
      } catch (error) {
        handleApiError(error, t('shift.transitionConfirm.slotsContext'))
        return false
      }
    }
    const understaffed = targetSlots.filter(isSlotUnderStaffed).length
    const base = t('shift.transitionConfirm.publishMessage')
    const message = understaffed > 0
      ? `${base} ${t('shift.transitionConfirm.publishUnderstaffedWarning', { count: understaffed })}`
      : base
    return ask({
      header: t('shift.transitionConfirm.publishHeader'),
      message,
      icon: understaffed > 0 ? 'pi pi-exclamation-triangle' : 'pi pi-send',
      acceptLabel: t('shift.transitionConfirm.publishAccept'),
      danger: false,
    })
  }

  async function fetchImpact(scheduleId: number, action: ShiftStatusImpactAction) {
    try {
      return await getStatusImpact(scheduleId, action)
    } catch (error) {
      handleApiError(error, t('shift.transitionConfirm.impactContext'))
      return null
    }
  }

  /** アーカイブの確認。取り消される ToDo の件数を見せる。 */
  async function confirmArchive(scheduleId: number): Promise<boolean> {
    const impact = await fetchImpact(scheduleId, 'ARCHIVE')
    if (!impact) return false
    const count = impact.todoCancelCount ?? 0
    const todo = count > 0
      ? t('shift.transitionConfirm.archiveTodoCancel', { count })
      : t('shift.transitionConfirm.archiveTodoNone')
    return ask({
      header: t('shift.transitionConfirm.archiveHeader'),
      message: [t('shift.transitionConfirm.archiveMessage'), todo, t('shift.transitionConfirm.archiveUndoNote')].join(' '),
      icon: 'pi pi-exclamation-triangle',
      acceptLabel: t('shift.transitionConfirm.archiveAccept'),
      danger: true,
    })
  }

  /** アーカイブ解除の確認。再開される ToDo の件数に加え、予算の再計上と通知が出ないことを明示する。 */
  async function confirmUnarchive(scheduleId: number): Promise<boolean> {
    const impact = await fetchImpact(scheduleId, 'UNARCHIVE')
    if (!impact) return false
    const count = impact.todoReopenCount ?? 0
    const todo = count > 0
      ? t('shift.transitionConfirm.unarchiveTodoReopen', { count })
      : t('shift.transitionConfirm.unarchiveTodoNone')
    return ask({
      header: t('shift.transitionConfirm.unarchiveHeader'),
      message: [
        t('shift.transitionConfirm.unarchiveMessage'),
        todo,
        t('shift.transitionConfirm.unarchiveBudget'),
        t('shift.transitionConfirm.unarchiveNoNotice'),
      ].join(' '),
      icon: 'pi pi-replay',
      acceptLabel: t('shift.transitionConfirm.unarchiveAccept'),
      danger: false,
    })
  }

  return { confirmPublish, confirmArchive, confirmUnarchive }
}
