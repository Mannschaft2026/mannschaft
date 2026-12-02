/** 中央監査のJSON文字列から、C09操作のUUIDだけを取り出す。 */
export function waiverOperationId(eventType: string, metadata: string | Record<string, unknown> | null): string | null {
  if (eventType !== 'RECRUITMENT_NO_SHOW_WAIVED' || metadata == null) return null
  let value: unknown = metadata
  if (typeof value === 'string') {
    try { value = JSON.parse(value) }
    catch (error) {
      // 不正JSONは操作参照ではない。想定外の例外は隠さず伝える。
      if (error instanceof SyntaxError) return null
      throw error
    }
  }
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return null
  const id = (value as Record<string, unknown>).operationId
  return typeof id === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id) ? id : null
}
