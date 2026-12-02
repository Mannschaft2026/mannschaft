export interface BlogPostReadQuery {
 teamId?: string
 organizationId?: string
 userId?: string
 previewToken?: string
}

const BLOG_READ_QUERY_INVALID = 'BLOG_READ_QUERY_INVALID'
const LONG_MAX = 9223372036854775807n

/** 個人詳細ルートの Long を、Number に丸めず API へ渡すための正準文字列にする。 */
export function parseBlogUserId(value: unknown): string | null {
 if (typeof value !== 'string' || !/^[1-9][0-9]{0,18}$/.test(value)) return null
 return BigInt(value) <= LONG_MAX ? value : null
}

/** query の入力検証失敗だけを、詳細ページの不在表示へ正規化する。 */
export function isBlogPostReadQueryInvalid(error: unknown): boolean {
 return error instanceof Error && error.message === BLOG_READ_QUERY_INVALID
}

/** 既slug閲覧のquery境界。IDはLong正準文字列のまま送り、権限はBEが再判定する。 */
export function parseBlogPostReadQuery(query: Readonly<Record<string, unknown>>): BlogPostReadQuery {
 const result: BlogPostReadQuery = {}
 let selected = 0
 for (const field of ['teamId', 'organizationId', 'userId'] as const) {
  const value = query[field]
  if (value === undefined) continue
  selected += 1
  if (selected > 1 || typeof value !== 'string' || !/^[1-9][0-9]{0,18}$/.test(value)
      || BigInt(value) > LONG_MAX) throw new Error(BLOG_READ_QUERY_INVALID)
  result[field] = value
 }
 const previewToken = query.previewToken
 if (previewToken !== undefined) {
  if (typeof previewToken !== 'string' || previewToken.length === 0) throw new Error(BLOG_READ_QUERY_INVALID)
  result.previewToken = previewToken
 }
 // tracking等の未知queryをAPIのactor/scope指定へ転送しない。
 return result
}
