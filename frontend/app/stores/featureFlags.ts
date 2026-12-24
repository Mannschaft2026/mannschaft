import { defineStore } from 'pinia'
import type { ClosureState } from '~/constants/featureGates'
import { EXTENDED_SCOPE_FLAG_KEY } from '~/composables/useExtendedScope'

export const useFeatureFlagStore = defineStore('featureFlags', () => {
  const flags = ref<Record<string, boolean>>({})
  const loaded = ref(false)
  /**
   * 公開フラグ読取API（loadPublicFlags）で取得済みかどうか（Gate 基盤工事②で追加）。
   *
   * loaded は admin API 経由の loadFlags でも true になるため、システム管理者が
   * 管理コンソールを開いた後は「公開フラグ未取得なのに取得済みに見える」状態が起こる。
   * route ガード middleware は「未取得なら素通りさせず遅延取得する」判定に使うため、
   * 公開フラグの取得完了だけを表す独立したフラグが必要になる。
   */
  const publicLoaded = ref(false)

  /**
   * 進行中の loadPublicFlags の Promise（in-flight 重複排除用）。
   *
   * route ガード middleware は未取得のガード対象パスで遅延取得するため、リンク連打や
   * prefetch で同じ API が並走しうる。同一の Promise を返して1本に束ねる。
   * ref ではなくモジュール内のローカル変数で持つ（描画に関与しない実装詳細のため）。
   */
  let inFlight: Promise<void> | null = null

  /**
   * システム管理者向け: admin API から全フラグ（description等含む）を取得する。
   * 管理コンソール用途。isSystemAdmin でなければ何もしない。
   */
  async function loadFlags() {
    const authStore = useAuthStore()
    if (!authStore.isSystemAdmin) return

    try {
      const { getFeatureFlags } = useSystemAdminApi()
      const res = await getFeatureFlags()
      flags.value = Object.fromEntries(res.data.map((f) => [f.flagKey, f.isEnabled]))
      loaded.value = true
    } catch {
      // サイレント失敗 — 一般ユーザーやネットワークエラー時はデフォルト(false)を維持
    }
  }

  /**
   * 一般ユーザー向け: 公開フラグ読取API（GET /api/v1/feature-flags）から取得する
   * （Gate基盤工事①）。認証済みユーザーであれば誰でも呼べる。
   *
   * エラーを握りつぶさず呼び出し元へ伝播する（根治治療の原則）。呼び出し元の
   * plugins/feature-flags.client.ts で console.error に出力しつつアプリ起動は妨げない。
   */
  async function loadPublicFlags(): Promise<void> {
    // 進行中の取得があれば相乗りする（同時多重呼び出しを1本に束ねる）。
    if (inFlight) return inFlight

    inFlight = (async () => {
      const { getPublicFlags } = useFeatureFlagsApi()
      const publicFlags = await getPublicFlags()
      flags.value = {
        ...flags.value,
        ...Object.fromEntries(publicFlags.map((f) => [f.flagKey, f.enabled])),
      }
      await reconcileClosureState(publicFlags.find((f) => f.flagKey === EXTENDED_SCOPE_FLAG_KEY)?.enabled)
      loaded.value = true
      publicLoaded.value = true
    })()

    try {
      await inFlight
    } finally {
      // 成否によらず解放する。失敗を握り潰して次回の再試行を封じない。
      inFlight = null
    }
  }

  /**
   * 先行リリースの閉鎖キー（`FEATURE_EXTENDED_SCOPE_ENABLED`）の状態（先行リリース A4-1。CMP-261201-2347）。
   *
   * 範囲外ルートの閉鎖判定（feature-gate ミドルウェア）専用。未ログイン・SSR でも読める公開 API
   * （GET /api/v1/public/feature-flags）から取り、認証必須の {@link loadPublicFlags} とは独立に持つ。
   * ref なので pinia の SSR state としてクライアントへ引き継がれ、ハイドレーション後に取り直さない。
   */
  const closureState = ref<ClosureState>('unknown')
  let closureInFlight: Promise<void> | null = null
  let closureRefreshInFlight: Promise<void> | null = null
  /** 取得の通し番号。後から始めた取得があれば、先の応答は書き込まない。 */
  let closureSequence = 0
  /** 強制再取得に失敗し、手元の公開フラグの閉鎖キーが古いかもしれないか。 */
  const closureInvalidated = ref(false)

  async function fetchClosureState(): Promise<void> {
    const sequence = ++closureSequence
    const { getAnonymousFlags } = useFeatureFlagsApi()
    const anonymousFlags = await getAnonymousFlags()
    // 後続の強制再取得に追い越されたら、その結果を待つ（古い応答で上書きしない）。
    if (sequence !== closureSequence) return closureRefreshInFlight ?? undefined
    const entry = anonymousFlags.find((f) => f.flagKey === EXTENDED_SCOPE_FLAG_KEY)
    closureState.value = entry?.enabled === true ? 'open' : 'closed'
  }

  /**
   * 公開フラグの閉鎖キーが {@link closureState}（SSR からの引き継ぎを含む）と食い違えば、どちらかが古いので取り直す。
   * 結果が出るまで（失敗したままなら以後も）閉鎖側にする。キーが応答に無ければ比べない。
   */
  async function reconcileClosureState(publicOpen: boolean | undefined): Promise<void> {
    if (publicOpen === undefined) return
    // 進行中の閉鎖状態の取得があれば、その結果と比べる（失敗はその呼び出し元が扱う）。
    await Promise.allSettled([closureRefreshInFlight ?? closureInFlight])
    if (closureState.value === 'unknown' || publicOpen === (closureState.value === 'open')) return
    closureState.value = 'unknown'
    closureInvalidated.value = true
    try {
      await refreshClosureState()
    } catch (error) {
      // 公開フラグの取得自体は成功しているので失敗にはしない。閉鎖状態は unknown（閉鎖側）のまま。
      console.error('[featureFlags] 食い違った閉鎖状態の取り直しに失敗しました', error)
    }
  }

  /**
   * 閉鎖状態を取得する。取得済み（SSR からの引き継ぎを含む）なら API を叩かない（1 セッション 1 回）。
   * 同時呼び出しは 1 本に束ねる。応答に閉鎖キーが無ければ BE と同じ向きで閉鎖に倒す（fail-closed）。
   * 失敗は `unknown` のまま呼び出し元へ伝える（閉鎖にも開にも誤変換しない。次回の再試行も封じない）。
   */
  async function loadClosureState(): Promise<void> {
    if (closureState.value !== 'unknown') return
    if (closureRefreshInFlight) return closureRefreshInFlight
    if (closureInFlight) return closureInFlight

    closureInFlight = fetchClosureState()

    try {
      await closureInFlight
    } finally {
      closureInFlight = null
    }
  }

  /**
   * 閉鎖状態を強制的に取り直す（陣 A4-7 T8b。CMP-261217-2355）。表示版の食い違い・409・`FEATURE_GATE_001` で呼ぶ。
   * 同時の呼び出しは 1 本に束ねる。失敗したら `unknown` に戻して呼び出し元へ伝える（古い開閉を信じない）。
   */
  async function refreshClosureState(): Promise<void> {
    if (closureRefreshInFlight) return closureRefreshInFlight

    closureRefreshInFlight = (async () => {
      try {
        await fetchClosureState()
      } catch (error) {
        closureState.value = 'unknown'
        closureInvalidated.value = true
        throw error
      }
    })()

    try {
      await closureRefreshInFlight
    } finally {
      closureRefreshInFlight = null
    }
  }

  /**
   * 閉鎖キーの開閉の正本は {@link closureState}。`useExtendedScope` などキーで読む側もここから導き、
   * 公開フラグの値は閉鎖状態が未取得のときだけ使う（再取得に失敗した後は閉鎖側）。
   */
  function isEnabled(flagKey: string): boolean {
    if (flagKey === EXTENDED_SCOPE_FLAG_KEY) {
      if (closureState.value !== 'unknown') return closureState.value === 'open'
      if (closureInvalidated.value) return false
    }
    return flags.value[flagKey] ?? false
  }

  return {
    flags,
    loaded,
    publicLoaded,
    closureState,
    loadFlags,
    loadPublicFlags,
    loadClosureState,
    refreshClosureState,
    isEnabled,
  }
})
