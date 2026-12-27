/** null / undefined のみ省略し、接頭の ? を含まないAPIクエリを作る。 */
export function buildApiQuery(params: Record<string, unknown>): string {
  const query = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null) query.set(key, String(value))
  }
  return query.toString()
}

/** null / undefined のみ省略し、値が残る場合だけ接頭の ? を付ける。 */
export function buildApiQuerySuffix(params?: Record<string, unknown>): string {
  const query = buildApiQuery(params ?? {})
  return query ? `?${query}` : ''
}

/** 空文字も省略し、値が残る場合だけ接頭の ? を付ける。 */
export function buildNonEmptyApiQuerySuffix(params?: object | null): string {
  if (!params) return ''
  const query = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null && value !== '') query.set(key, String(value))
  }
  const serialized = query.toString()
  return serialized ? `?${serialized}` : ''
}
