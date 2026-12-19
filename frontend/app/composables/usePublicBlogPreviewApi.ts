import { ofetch } from 'ofetch'
import { resolveApiBaseUrl } from '~/composables/useApiBaseUrl'
import type { components } from '~/types/generated'

/** ログイン不要のプレビュー閲覧の応答（BE `BlogPreviewResponse`。生成型が正準）。 */
export type PublicBlogPreview = components['schemas']['BlogPreviewResponse']

/**
 * ブログ記事のプレビュー（外部レビュワー向け・未認証）専用 API（CMP-261202-1736）。
 *
 * useApi() は Authorization ヘッダ付与・401 時の refresh リトライを行うため、未ログインで開く
 * /blog/preview/{token} には不適。ここでは素の ofetch を使い、認証まわりの副作用を持たない
 * 公開エンドポイントだけを叩く（usePublicFileShareApi と同じ流儀）。
 *
 * CMP-261124-0159 PR-Z: 所属チームが非公開（メンバー限定）の記事は、正式メンバー以上でログインしている閲覧者だけが読める。
 * 認証は HttpOnly Cookie が担うため、FE 規約（認証トークン管理ルール「送信方法」）どおり credentials: 'include' で送る
 * （FE と API のオリジンが違う構成でも Cookie が付く）。未ログインなら Cookie が無いだけで、匿名のアクセスはそのまま。
 * Authorization ヘッダと refresh は付けない（未ログインで開く画面に認証の副作用を持ち込まない）。
 * トークンは URL に載るため、必ず encodeURIComponent を通す。
 */
export function usePublicBlogPreviewApi() {
  const config = useRuntimeConfig()
  const baseURL = resolveApiBaseUrl(config)

  /** プレビュートークンで下書きの内容を取得する。無効・期限切れ・公開済み等はすべて 404。 */
  async function getPreview(token: string) {
    return ofetch<{ data: PublicBlogPreview }>(
      `/api/v1/public/blog-posts/preview/${encodeURIComponent(token)}`,
      { baseURL, credentials: 'include' },
    )
  }

  return { getPreview }
}
