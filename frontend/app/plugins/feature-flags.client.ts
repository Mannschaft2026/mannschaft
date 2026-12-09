/**
 * 一般ユーザー向け公開フィーチャーフラグの読み込み（Gate基盤工事①・CMP-261014-1425）。
 *
 * ## 読み込む契機は「認証が成立した」こと一点に置く
 * 公開フラグ API は認証済みでないと呼べない。以前は起動時（リロード直後に認証済みのとき）だけ
 * 読み込んでいたため、SPA のままログインした直後（パスワード・2FA・パスキー・OAuth のどれも
 * `navigateTo` で遷移しリロードしない）は誰も読み込まず、機能ゲートで出し分けるナビ・カードが
 * 「未取得 = 非表示」のまま消えていた。ログイン経路ごとに呼び出しを足すと経路の追加で漏れるため、
 * 認証状態そのものを監視し、未認証 → 認証済み（保護者同意待ちを除く）に変わるたびに読み直す。
 * 起動時に既に認証済みなら即時に読む（`immediate`）。
 *
 * ## 取得失敗時
 * 握りつぶさず console.error に出す（5xx・通信断は useApi が一元的にトーストで知らせる）。
 * 未取得のまま残った場合は、次の画面遷移のたびに再取得する。ゲート対象パスへの遷移では
 * feature-gate ミドルウェアが自ら取得を試み、失敗なら 503 を出す。
 */
export default defineNuxtPlugin((nuxtApp) => {
  const authStore = useAuthStore()
  const store = useFeatureFlagStore()

  // 同意待ちは BE ゲートで塞がれるため取得しない
  const canLoad = (): boolean => authStore.isAuthenticated && !authStore.isPendingParentalConsent

  function load(): void {
    void store.loadPublicFlags().catch((error) => {
      // 握りつぶさず正直に出力する。ただしアプリ起動・画面遷移は妨げない。
      console.error('公開フィーチャーフラグの取得に失敗しました', error)
    })
  }

  watch(canLoad, (ready) => {
    if (ready) load()
  }, { immediate: true })

  // 取得に失敗して未取得のままなら、画面遷移を契機に取り直す（処理中の取得には相乗りする）。
  nuxtApp.hook('page:finish', () => {
    if (canLoad() && !store.publicLoaded) load()
  })
})
