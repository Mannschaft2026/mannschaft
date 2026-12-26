/** 村APIでは空文字も省略し、値が残った場合だけ接頭の ? を付ける。 */
export function buildVillageApiQuery(params?: object | null): string {
  if (!params) return ''
  const query = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null && value !== '') query.set(key, String(value))
  }
  const serialized = query.toString()
  return serialized ? `?${serialized}` : ''
}
