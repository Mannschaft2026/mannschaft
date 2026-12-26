import { useChatWebSocket } from '~/composables/chat/useChatWebSocket'
import { isMaintenanceErrorCode } from '~/utils/maintenance'

/** `/user/queue/errors` の本文。メンテナンスで止められた送信の文言だけを返す。 */
function blockedSendMessage(body: string): string | null {
  let parsed: unknown
  try {
    parsed = JSON.parse(body)
  } catch (error) {
    console.warn('[maintenance] 解釈できないエラーフレームを捨てます', error)
    return null
  }
  const detail = (parsed as { error?: { code?: unknown; message?: unknown } } | null)?.error
  if (!detail || !isMaintenanceErrorCode(detail.code)) return null
  return typeof detail.message === 'string' && detail.message !== '' ? detail.message : null
}

/**
 * メンテナンス中に WebSocket の送信が止められたことを利用者へ知らせる（F10.1。CMP-261224-2207）。
 * ログインしている間だけ購読する。app.vue で1回だけ呼ぶ。
 */
export function useMaintenanceSendErrors(): void {
  if (import.meta.server) return
  const authStore = useAuthStore()
  const { subscribeRaw } = useChatWebSocket()
  const notification = useNotification()
  const { t } = useI18n()
  let unsubscribe: (() => void) | null = null

  function stop() {
    unsubscribe?.()
    unsubscribe = null
  }

  watch(
    () => (authStore.isPendingParentalConsent ? null : (authStore.user?.id ?? null)),
    (userId) => {
      stop()
      if (userId === null) return
      unsubscribe = subscribeRaw('/user/queue/errors', (body: string) => {
        const message = blockedSendMessage(body)
        if (message === null) return
        requestMaintenanceStatusRefresh()
        notification.warn(t('maintenance_mode.toast.send_blocked'), message)
      })
    },
    { immediate: true },
  )
  onBeforeUnmount(stop)
}
