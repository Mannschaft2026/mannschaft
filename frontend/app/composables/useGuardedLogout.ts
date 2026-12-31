import { confirmUnsavedBeforeLogout } from '~/composables/useUnsavedChangesGuard'

/**
 * 利用者がログアウトを押したときの処理。未保存の確認を先に出し、取り消されたらログアウトしない（API も送らない）。
 * セッション失効などの強制ログアウトには使わない。
 */
export function useGuardedLogout() {
  const authStore = useAuthStore()
  return async (): Promise<void> => {
    if (!confirmUnsavedBeforeLogout()) return
    await authStore.serverLogout()
  }
}
