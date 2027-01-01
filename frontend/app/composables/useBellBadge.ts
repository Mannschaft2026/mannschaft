import { getAuthSessionContext, type AuthSessionSnapshot } from '~/composables/authSessionContext'

/** 件数と、それを取り直した要求の番号。どの画面から取り直しても順序が分かるよう、番号も共有する。 */
function bellState() {
  return {
    count: useState<number>('badge:notifCount', () => 0),
    latest: useState<number>('badge:notifRequest', () => 0),
  }
}

/** 0 にする。番号も進め、先に出した要求の応答が後から届いても戻さない。 */
function reset({ count, latest }: ReturnType<typeof bellState>): void {
  latest.value += 1
  count.value = 0
}

/**
 * 前の利用者の件数を捨てる（ログアウト時に useAuthStore から呼ぶ）。
 *
 * 件数は Nuxt アプリの useState にあるので、アプリの外（ストアだけを動かす場面）では捨てるものが無い。
 */
export function clearBellBadge(): void {
  tryUseNuxtApp()?.runWithContext(() => reset(bellState()))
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
  const state = bellState()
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
    if (session.current(snapshot)) reset(state)
  }

  return { captureSession: session.capture, syncBellBadge, resetBellBadge }
}
