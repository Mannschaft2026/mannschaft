import { onMounted, onUnmounted, watch } from 'vue'
import { getAuthSessionContext } from '~/composables/authSessionContext'
import { useChatWebSocket } from './useChatWebSocket'

/** 未読の再照会を直列化し、応答待ちに届いた通知も最後に必ず再実行する。 */
export function useChatUnreadSync(refresh: (isCurrent: () => boolean) => Promise<void>): void {
  const authStore = useAuthStore()
  const session = getAuthSessionContext(authStore)
  session.bindApp(useNuxtApp())
  const { subscribeUnreadUpdates } = useChatWebSocket()
  let mounted = false
  let release: (() => void) | undefined
  let flight: object | null = null
  let dirty = false

  async function requestRefresh(): Promise<void> {
    dirty = true
    if (flight !== null) return
    const owner = {}
    const snapshot = session.capture()
    flight = owner
    const isCurrent = () => mounted && flight === owner && session.current(snapshot)
    try {
      while (dirty && isCurrent()) {
        dirty = false
        try {
          await refresh(isCurrent)
        } catch (error: unknown) {
          if (isCurrent()) console.error('[useChatUnreadSync] 未読の再取得に失敗しました:', error)
        }
      }
    } finally {
      if (flight === owner) flight = null
    }
  }
  function subscribe(): void {
    release?.()
    release = undefined
    flight = null
    dirty = false
    if (mounted && session.accountId !== null) {
      release = subscribeUnreadUpdates(() => {
        void requestRefresh()
      })
    }
  }
  onMounted(() => {
    mounted = true
    subscribe()
  })
  watch(
    () => authStore.user?.id ?? null,
    () => {
      subscribe()
      if (mounted && session.accountId !== null) void requestRefresh()
    },
    { flush: 'sync' },
  )
  onUnmounted(() => {
    mounted = false
    dirty = false
    flight = null
    release?.()
  })
}
