/**
 * F13.1 Phase 13.1.2 QR チェックインのオフラインキュー自動 flush プラグイン。
 *
 * <p>{@code window} の {@code online} イベントで {@link useJobCheckInApi#flushQueue} を叩く。
 * 認証状態は flushQueue 内部の API 呼び出しに任せる（未ログインなら 401 で break し
 * 次回 flush に持ち越されるだけ）。</p>
 *
 * <p>副作用が最小限になるよう、キューが空なら即 return するガードを噛ませる。</p>
 *
 * <p>求人（jobmatching）は先行リリースの範囲外（陣 A4-5 T8・CMP-261201-2347）。閉鎖中・閉鎖状態が未取得・取得失敗
 * （fail-closed）の間は、起動時・再接続時・どの経路でもチェックインを 1 件も送らず、保存済みの項目も変えない。
 * 開放が確定したら（未取得→開放）、オンラインなら残りを再送する。送信の途中で閉鎖に変わったら、残りを送らず保持する。
 * 起動・再接続・開放確定が重なっても、進行中の送信は 1 本だけ（同じ項目を二重に送らない）。</p>
 */
import type { Ref } from 'vue'

export interface JobCheckInFlushEnv {
  /** 先行リリースの範囲外機能が開いているか（`useExtendedScopeOpen()`）。 */
  isOpen: Readonly<Ref<boolean>>
  /** `online` イベントを受ける対象（通常は window）。 */
  win: Pick<Window, 'addEventListener'>
  /** 現在オンラインか（通常は `navigator.onLine`）。 */
  isOnline: () => boolean
  /** 閉鎖状態が未取得・取得失敗のままか（`closureState === 'unknown'`）。 */
  isClosureUnknown: () => boolean
  /** 閉鎖状態の取得（ストアの `loadClosureState`。同時呼び出しは 1 本に束ねられ、確定済みなら叩かない）。 */
  loadClosureState: () => Promise<void>
}

/** 待ち行列の送信を結線する。テストから状態遷移を確かめるため、プラグイン本体から切り出している。 */
export function startJobCheckInFlush(env: JobCheckInFlushEnv): { whenIdle: () => Promise<void> } {
  let current: Promise<void> | null = null
  let pendingOnline: Promise<void> | null = null

  const run = async (): Promise<void> => {
    try {
      const api = useJobCheckInApi()
      const pending = await api.pendingCount()
      if (pending <= 0) return
      // 送信のたびに閉鎖を見直す（途中で閉鎖に変わったら残りは送らず保持する）
      await api.flushQueue({ canSend: () => env.isOpen.value })
    }
    catch {
      // flush 失敗は致命的ではない。次回 online イベント・開放確定でリトライされる。
    }
  }

  const tryFlush = (): void => {
    if (current) return
    if (!env.isOpen.value) return
    current = run().finally(() => {
      current = null
    })
  }

  // 再接続: 閉鎖状態が未取得・失敗のままなら取り直す（オフライン起動で取得に失敗した場合、画面遷移を待たない）。
  // 開放が確認できたときだけ、下の watch が再送する。閉鎖・失敗なら送らない。
  const onOnline = async (): Promise<void> => {
    if (env.isClosureUnknown()) {
      try {
        await env.loadClosureState()
      }
      catch (error) {
        console.error('[jobCheckInOnlineFlush] 再接続時に閉鎖状態を取得できませんでした', error)
        return
      }
    }
    tryFlush()
  }
  env.win.addEventListener('online', () => {
    pendingOnline = onOnline().finally(() => {
      pendingOnline = null
    })
  })

  // 開放が確定したら（未取得→開放）、オンラインなら再送する。
  watch(env.isOpen, (open) => {
    if (open && env.isOnline()) tryFlush()
  })

  // 起動時にもキューが残っていれば一度 flush を試みる（ブラウザが前回オフライン中に閉じられたケース）。
  if (env.isOnline()) {
    tryFlush()
  }

  return {
    whenIdle: async () => {
      while (current || pendingOnline) await (current ?? pendingOnline)
    },
  }
}

export default defineNuxtPlugin(() => {
  if (typeof window === 'undefined') return
  const store = useFeatureFlagStore()
  startJobCheckInFlush({
    isOpen: useExtendedScopeOpen(),
    win: window,
    isOnline: () => navigator.onLine,
    isClosureUnknown: () => store.closureState === 'unknown',
    loadClosureState: () => store.loadClosureState(),
  })
})
