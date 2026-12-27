/** BEのカーソル情報をチャットの表示契約へ写す。 */
export function mapCursorMeta(meta?: { nextCursor?: string | null; hasNext?: boolean }): {
  nextCursor: string | null
  hasMore: boolean
} {
  // BE の CursorMeta は hasNext。FE の呼び出し側は hasMore で扱うため写す。
  return { nextCursor: meta?.nextCursor ?? null, hasMore: meta?.hasNext ?? false }
}

export { buildApiQuery as buildQuery } from '~/utils/apiQuery'
