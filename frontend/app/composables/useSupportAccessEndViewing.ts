/**
 * F10.9 サポート閲覧を運営者が自分で終える流れ（戦役Z-B）。バナーの「閲覧を終了」と運営画面の一覧の終了ボタンが共有する。
 *
 * 1. ストアの endSession で BE の sessions/end を呼び、手元の閲覧状態と本人の取得結果（useAsyncData）を消す。
 * 2. 全読み込みで運営画面へ戻る。本人の画面を描くために読み込んだ useState・Pinia はここでまとめて捨てる。
 *    useState をその場で消すと、画面に常駐する部品（エラー報告など）が例外を出す（アリシゼーション ALIC-1）。
 *    全読み込みは必ず行う（行わないと、閲覧中に取得した本人のデータが useState に残ったまま運営の画面が続く）。
 */
export const SUPPORT_ACCESS_ENDED_PATH = '/system-admin/support-access'

/** 全読み込みで運営者本人の画面へ戻る。 */
export function returnToSupportAccessOperatorView(): void {
  if (import.meta.client) window.location.assign(SUPPORT_ACCESS_ENDED_PATH)
}

export function useSupportAccessEndViewing() {
  const store = useSupportAccessStore()
  const { t } = useI18n()
  const notification = useNotification()

  async function endViewing(): Promise<void> {
    if (store.ending) return
    try {
      await store.endSession()
      returnToSupportAccessOperatorView()
    }
    catch {
      // 手元の閲覧状態とキャッシュはストア側で必ず消えている。BE へ終了を記録できなかったことを伝えてから戻る。
      notification.warn(t('supportAccess.banner.endError'))
      setTimeout(returnToSupportAccessOperatorView, 3000)
    }
  }

  return { endViewing }
}
