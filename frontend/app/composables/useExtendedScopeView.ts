/**
 * 表示版（`X-Extended-Scope-View`）の FE 側の扱い（陣 A4-7 T8b。CMP-261217-2355）。
 *
 * BE は範囲外の機能を隠す GET の応答に、取得時点の開閉（`OPEN`／`CLOSED`）を付ける。FE はそれをデータと同じ単位で持ち、
 * 保存のときに要求ヘッダとして返す。取得の後に開閉が変わっていれば BE は更新せずに 409 `FEATURE_GATE_002` を返すので、
 * 画面は公開フラグを取り直して読み直す。通信は各 API composable が担い、版付きの関数を本ファイルの部品で作る。
 */
import type { FetchOptions } from 'ofetch'
import type { ClosureState } from '~/constants/featureGates'

export type ExtendedScopeView = 'OPEN' | 'CLOSED'

export const EXTENDED_SCOPE_VIEW_HEADER = 'X-Extended-Scope-View'

/** データと、それを取得した時点の表示版。応答にヘッダが無いときの `view` は null。 */
export interface Viewed<T> {
  data: T
  view: ExtendedScopeView | null
}

type ViewApi = <T>(url: string, options?: FetchOptions<'json'>) => Promise<T>

/** GET して、応答本文と表示版ヘッダを返す。 */
export async function fetchWithView<T>(
  api: ViewApi,
  url: string,
  options: FetchOptions<'json'> = {},
): Promise<Viewed<T>> {
  let view: ExtendedScopeView | null = null
  const data = await api<T>(url, {
    ...options,
    onResponse({ response }) {
      const value = response.headers.get(EXTENDED_SCOPE_VIEW_HEADER)
      view = value === 'OPEN' || value === 'CLOSED' ? value : null
    },
  })
  return { data, view }
}

/** 保存の要求に展開する。表示版が無ければ何も足さない（ヘッダを送らない）。 */
export function extendedScopeViewHeaders(view: ExtendedScopeView | null): {
  headers?: Record<string, string>
} {
  return view === null ? {} : { headers: { [EXTENDED_SCOPE_VIEW_HEADER]: view } }
}

export function closureStateOfView(view: ExtendedScopeView): Exclude<ClosureState, 'unknown'> {
  return view === 'OPEN' ? 'open' : 'closed'
}

/**
 * 開閉に由来する拒否の種類。`stale`（409 `FEATURE_GATE_002`・400 `FEATURE_GATE_003`）は画面が古い、
 * `closed`（403 `FEATURE_GATE_001`）は対象が閉鎖中。どちらも取り直して読み直す。それ以外は null。
 */
export function extendedScopeRejection(error: unknown): 'stale' | 'closed' | null {
  const code = (error as { data?: { error?: { code?: unknown } } } | null | undefined)?.data?.error
    ?.code
  if (code === 'FEATURE_GATE_002' || code === 'FEATURE_GATE_003') return 'stale'
  if (code === 'FEATURE_GATE_001') return 'closed'
  return null
}

export function useExtendedScopeView() {
  const store = useFeatureFlagStore()

  /** 公開フラグを強制的に取り直す。失敗すると状態は unknown（閉鎖側の表示）になる。 */
  async function refreshClosure(): Promise<void> {
    try {
      await store.refreshClosureState()
    } catch (error) {
      console.error('[extended-scope] 公開フラグの取り直しに失敗しました', error)
    }
  }

  /** 受け取った表示版と公開フラグが食い違う（unknown を含む）ときだけ取り直す。 */
  async function syncClosure(view: ExtendedScopeView | null): Promise<void> {
    if (view === null || store.closureState === closureStateOfView(view)) return
    await refreshClosure()
  }

  return { refreshClosure, syncClosure }
}
