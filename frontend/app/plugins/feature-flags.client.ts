/**
 * 認証済みの初期表示と、SPA 内での通常ログインの両方で公開フラグを取得する。
 * 同意待ちは BE ゲートで塞がれるため、同意が済むまで取得しない。
 */
export default defineNuxtPlugin((nuxtApp) => {
  const authStore = useAuthStore()
  const store = useFeatureFlagStore()
  watch(
    () => authStore.isAuthenticated && !authStore.isPendingParentalConsent,
    (allowed) => {
      if (!allowed) return
      void nuxtApp.runWithContext(() => store.loadPublicFlags()).catch((error) => {
        console.error('公開フィーチャーフラグの取得に失敗しました', error)
      })
    },
    { immediate: true },
  )
})
