/**
 * 陣 A4-7 T8b（CMP-261217-2355）の spec 用の偽の BE。表示版の契約（応答ヘッダ X-Extended-Scope-View・要求ヘッダでの照合）だけを再現する。
 * `useApi()` の代わりに渡し、ofetch と同じく `onResponse` を呼び、失敗は `{ statusCode, data.error.code }` を投げる。
 */
export type ServerView = 'OPEN' | 'CLOSED'

export interface FakeRequest {
  method?: string
  query?: Record<string, unknown>
  body?: unknown
  headers?: Record<string, string>
  onResponse?: (context: { response: { headers: Headers } }) => void
}

export const VIEW_HEADER = 'X-Extended-Scope-View'

export function apiError(statusCode: number, code: string) {
  return Object.assign(new Error(code), { statusCode, data: { error: { code } } })
}

/** GET の応答に表示版を載せて返す。 */
export function respond<T>(view: ServerView, options: FakeRequest | undefined, body: T): T {
  options?.onResponse?.({ response: { headers: new Headers({ [VIEW_HEADER]: view }) } })
  return body
}

/** 書き込みの照合。ヘッダがあって現在と違えば 409。 */
export function requireMatch(view: ServerView, options: FakeRequest | undefined): void {
  const sent = options?.headers?.[VIEW_HEADER]
  if (sent !== undefined && sent !== view) throw apiError(409, 'FEATURE_GATE_002')
}
