import { getAuthSessionContext, type AuthSessionSnapshot } from '~/composables/authSessionContext'

/**
 * 前の利用者の件数を捨てる（ログアウト時に useAuthStore から呼ぶ）。
 *
 * 件数は Nuxt アプリの useState にあるので、アプリの外（ストアだけを動かす場面）では捨てるものが無い。
 */
export function clearBellBadge(): void {
  tryUseNuxtApp()?.runWithContext(() => {
    useState<number>('badge:notifCount', () => 0).value = 0
  })
}

/**
 * ヘッダーのベルの未読件数（NotificationBell と共有する状態）を、操作の直後に BE の値へ合わせる。
 *
 * 既読・確認・スヌーズ・解除は未読件数を変えるが、ベル自身の取得は 60 秒ごとなので、そのままでは古い件数が残る。
 */
export function useBellBadge() {
  const { getUnreadCount } = useNotificationApi()
  const { captureQuiet } = useErrorReport()
  const session = getAuthSessionContext(useAuthStore())
  const count = useState<number>('badge:notifCount', () => 0)
  let latest = 0

  /**
   * 失敗したら件数はそのまま残し、記録だけする（次のポーリングで追いつく）。
   *
   * @param snapshot 操作を始めた時点のログイン。操作中・取得中にアカウントが替わったら何もしない
   */
  async function syncBellBadge(snapshot: AuthSessionSnapshot): Promise<void> {
    if (!session.current(snapshot)) return
    const request = ++latest
    try {
      const res = await getUnreadCount()
      if (request === latest && session.current(snapshot)) count.value = res.data.unreadCount
    } catch (error) {
      if (session.current(snapshot)) captureQuiet(error, { context: 'useBellBadge: 操作後のベルの未読件数の更新' })
    }
  }

  return { captureSession: session.capture, syncBellBadge }
}
