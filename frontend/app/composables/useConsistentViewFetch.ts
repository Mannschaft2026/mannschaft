/**
 * 版付きの取得を、手元の開閉と矛盾しないように受け取る部品（陣 A4-7 T8a。CMP-261217-2355）。
 *
 * BE の表示版が正本だが、手元の開閉と食い違う応答は、取得の途中で開閉が変わった古いものでありうるので取り直す。
 * - `OPEN` なのに公開フラグが閉鎖、または取得の途中で開閉が分からなくなった（閉鎖対象を操作できてしまう）
 * - `CLOSED` なのに公開フラグが開放（取得中は表示版が無く、状態の監視では取り直せない）
 * 取り直しは 1 回で、それでも食い違えば失敗にする。
 */
import { useExtendedScopeView, type ExtendedScopeView, type Viewed } from '~/composables/useExtendedScopeView'
import type { ClosureState } from '~/constants/featureGates'

export function useConsistentViewFetch() {
  const store = useFeatureFlagStore()
  const { syncClosure } = useExtendedScopeView()

  /** 取得前の状態 `before` も踏まえて、受け取った応答を今は信じられないか。 */
  function isStale(view: ExtendedScopeView | null, before: ClosureState): boolean {
    if (view === 'CLOSED') return store.closureState === 'open'
    if (view !== 'OPEN') return false
    return store.closureState === 'closed' || (store.closureState === 'unknown' && before !== 'unknown')
  }

  /** 表示中の表示版が、今の開閉と食い違うようになったか（開閉の状態が変わったときに使う）。 */
  function disagrees(view: ExtendedScopeView | null): boolean {
    if (view === 'OPEN') return store.closureState !== 'open'
    return view === 'CLOSED' && store.closureState === 'open'
  }

  /** `isSuperseded` が true になった（後の要求が始まった）ら null を返す。 */
  async function fetchConsistent<T>(
    fetcher: () => Promise<Viewed<T>>,
    isSuperseded: () => boolean,
  ): Promise<Viewed<T> | null> {
    for (let attempt = 0; attempt < 2; attempt++) {
      const before = store.closureState
      const response = await fetcher()
      if (isSuperseded()) return null
      await syncClosure(response.view)
      if (isSuperseded()) return null
      if (!isStale(response.view, before)) return response
    }
    throw new Error('取得した内容の表示版が、提供中の機能の状態と一致しません')
  }

  return { fetchConsistent, isStale, disagrees }
}
