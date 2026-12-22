/**
 * チーム／組織 slug の予約語（CMP-261010-1813）。
 *
 * BE `com.mannschaft.app.common.util.SlugValidator.RESERVED_SLUGS` と同じ集合を持つ。
 * BE はこれらの slug での作成・変更を拒否するため、予約語の slug を持つチーム／組織は存在しない。
 * 一方で `/api/v1/public/organizations/search` のように同じパス位置に固定セグメントの API や
 * FE ページがあるため、予約語を slug として API に渡すと別の API に当たり誤描画する。
 * slug を URL から受け取るページ・composable は、取得前に {@link isReservedSlug} で弾くこと。
 *
 * BE と FE の一致は `app/utils/reservedSlug.spec.ts` が SlugValidator.java を読んで検査する。
 */
export const RESERVED_SLUGS: ReadonlySet<string> = new Set([
  // 共通 / 一般的に危険な語
  'new', 'search', 'admin', 'settings', 'me', 'public', 'api',
  'login', 'register', 'logout', 'signup', 'signin',
  // slug 可用性／301 解決 API のパスセグメント
  'slug-available', 'slug-resolve',
  // FE 固定セグメント
  'index', 'create', 'edit', 'delete', 'list',
  // 予防的に押さえておく語
  'system-admin', 'dashboard', 'discover', 'help', 'about',
  'static', 'assets', '_nuxt', 'auth', 'oauth', 'callback',
])

/** slug が予約語か（BE と同じく大文字小文字を区別しない）。 */
export function isReservedSlug(slug: string): boolean {
  return RESERVED_SLUGS.has(slug.toLowerCase())
}
