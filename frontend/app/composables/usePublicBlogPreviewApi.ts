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
 * トークンは URL に載るため、必ず encodeURIComponent を通す。
 */
export function usePublicBlogPreviewApi() {
  const config = useRuntimeConfig()
  const baseURL = resolveApiBaseUrl(config)

  /** プレビュートークンで下書きの内容を取得する。無効・期限切れ・公開済み等はすべて 404。 */
  async function getPreview(token: string) {
    return ofetch<{ data: PublicBlogPreview }>(
      `/api/v1/public/blog-posts/preview/${encodeURIComponent(token)}`,
      { baseURL },
    )
  }

  return { getPreview }
}
