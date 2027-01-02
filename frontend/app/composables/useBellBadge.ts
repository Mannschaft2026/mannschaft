import { bellBadgeState, resetBellBadgeState } from '~/composables/bellBadgeState'
import { getAuthSessionContext, type AuthSessionSnapshot } from '~/composables/authSessionContext'

/**
 * ヘッダーのベルの未読件数（NotificationBell と共有する状態）を、操作の直後に BE の値へ合わせる。
 *
 * 既読・確認・スヌーズ・解除は未読件数を変えるが、ベル自身の取得は 60 秒ごとなので、そのままでは古い件数が残る。
 */
export function useBellBadge() {
  const { getUnreadCount } = useNotificationApi()
  const { captureQuiet } = useErrorReport()
  const session = getAuthSessionContext(useAuthStore())
  const state = bellBadgeState()
  const { count, latest } = state

  /**
   * 失敗したら件数はそのまま残し、記録だけする（次のポーリングで追いつく）。
   *
   * @param snapshot 操作を始めた時点のログイン。操作中・取得中にアカウントが替わったら何もしない
   */
  async function syncBellBadge(snapshot: AuthSessionSnapshot): Promise<void> {
    if (!session.current(snapshot)) return
    const request = ++latest.value
    try {
      const res = await getUnreadCount()
      if (request === latest.value && session.current(snapshot)) count.value = res.data.unreadCount
    } catch (error) {
      if (session.current(snapshot)) captureQuiet(error, { context: 'useBellBadge: 操作後のベルの未読件数の更新' })
    }
  }

  /** 全件既読のあと、取り直さずその場で 0 にする。操作中にアカウントが替わっていたら何もしない。 */
  function resetBellBadge(snapshot: AuthSessionSnapshot): void {
    if (session.current(snapshot)) resetBellBadgeState(state)
  }

  return { captureSession: session.capture, syncBellBadge, resetBellBadge }
}
