/**
 * 表示版（`X-Extended-Scope-View`）の通信の部品。ストアに依存しないので、API composable はここから読み込む
 * （`composables/useExtendedScopeView` はストアを使うため、読み込むと Nuxt 実行環境が要る）。
 * 画面向けの説明と開閉の扱いは `composables/useExtendedScopeView` を参照（そこからも同じものを公開する）。
 */
import type { FetchOptions } from 'ofetch'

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
  /** 応答本文を受け取る。呼び出し側へ返すまでの段を増やさずに、取得した内容を控える。 */
  onData?: (data: T) => void,
): Promise<Viewed<T>> {
  let view: ExtendedScopeView | null = null
  const data = await api<T>(url, {
    ...options,
    onResponse({ response }) {
      const value = response.headers.get(EXTENDED_SCOPE_VIEW_HEADER)
      view = value === 'OPEN' || value === 'CLOSED' ? value : null
    },
  })
  onData?.(data)
  return { data, view }
}

/** 保存の要求に展開する。表示版が無ければ何も足さない（ヘッダを送らない）。 */
export function extendedScopeViewHeaders(view: ExtendedScopeView | null): {
  headers?: Record<string, string>
} {
  return view === null ? {} : { headers: { [EXTENDED_SCOPE_VIEW_HEADER]: view } }
}

/** ファイル共有の権限。範囲外の機能なので、開放が確かめられないときは名前を出さない。 */
export const FILE_PERMISSION_NAMES: readonly string[] = ['MANAGE_FILES']
/** この表示版の内容で、ファイル共有を出してよいか（閉鎖中・開閉や表示版が分からないときは出さない）。 */
export const isFileSharingShown = (state: string, view: ExtendedScopeView | null): boolean =>
  state === 'open' && view === 'OPEN'
