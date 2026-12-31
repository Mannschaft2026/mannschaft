/**
 * 予定の削除の二重送信を防ぐ（CMP-261230-0440 AC-13）。
 *
 * 削除を送信中、または削除に成功した予定の ID を保持する。ここにある間は削除を受け付けない
 * （2回目以降の DELETE は 404 になり、削除できたのに失敗の通知が出る）。失敗したら unlock して再試行できるようにする。
 */
export function useScheduleDeleteLock() {
  const lockedIds = ref<Set<number>>(new Set())
  return {
    isLocked: (id: number | null | undefined): boolean => id != null && lockedIds.value.has(id),
    lock: (id: number): void => {
      lockedIds.value.add(id)
    },
    unlock: (id: number): void => {
      lockedIds.value.delete(id)
    },
  }
}
