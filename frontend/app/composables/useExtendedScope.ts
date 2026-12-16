/**
 * 先行リリース（戦役 CMP-261201-2347）で範囲外の機能をまとめて閉じる閉鎖キーの状態を、範囲内の画面から参照する入口（陣 A3-2）。
 *
 * BE の `ExtendedScopeGate`（`common/featuregate`）と同じ閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` を、公開フラグ読取 API
 * （`GET /api/v1/feature-flags`。`useFeatureFlagStore`）経由で読む。範囲内の画面に残る範囲外の要素（例: 通知クレジットの購入）を
 * 閉鎖中に出さない・その API を呼ばないために使う。
 *
 * - 未取得・行が無いキーは `false`（閉鎖）として扱う（BE のフェイルクローズと同じ向き）。
 * - `ensureLoaded()` は公開フラグが未取得なら取得を待つ（起動時プラグインの取得と相乗りする）。取得失敗は握りつぶさず呼び出し元へ伝える。
 *
 * 静的抽出（`docs/features/early_release/scripts/extract_screen_api_deps.py` の `CLOSURE_GUARDED_CALLS`）は、
 * 閉鎖中に呼ばない API を宣言した画面が本 composable を使っていることを確かめる。
 */
export const EXTENDED_SCOPE_FLAG_KEY = 'FEATURE_EXTENDED_SCOPE_ENABLED'

export function useExtendedScope() {
  const store = useFeatureFlagStore()

  const isOpen = computed(() => store.isEnabled(EXTENDED_SCOPE_FLAG_KEY))

  async function ensureLoaded(): Promise<void> {
    if (!store.publicLoaded) {
      await store.loadPublicFlags()
    }
  }

  return { isOpen, ensureLoaded }
}
