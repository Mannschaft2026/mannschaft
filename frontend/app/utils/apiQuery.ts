/** null / undefined のみ省略し、接頭の ? を含まないAPIクエリを作る。 */
export function buildApiQuery(params: Record<string, unknown>): string {
  const query = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null) query.set(key, String(value))
  }
  return query.toString()
}
