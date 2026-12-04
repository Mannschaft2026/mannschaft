import type { BlogPostResponse, BlogReactionResponse, BlogTag, BlogSeries, BlogRevision } from '~/types/cms'
import type { components } from '~/types/generated'
import { parseBlogPostReadQuery } from '~/utils/blogPostReadQuery'

/** プレビュー用リンクの発行応答（BE `BlogPreviewTokenResponse`。生成型が正準）。 */
export type BlogPreviewToken = components['schemas']['BlogPreviewTokenResponse']

/** BE `PublishRequest`（生成型が正準）。 */
export type BlogPublishRequest = components['schemas']['PublishRequest']

/** 作成 API の正規 DTO に、画面内の投稿先選択を加えた入力。 */
export type BlogCreateInput = components['schemas']['CreateBlogPostRequest'] & {
  scopeType?: string | null
  scopeId?: string | null
}

/**
 * 通常 UI の投稿先を BE の teamId/organizationId へ写像する。
 * group の指定不足を個人記事に落とさず、slug は BE の正規 resolver へ渡す。
 * 投稿先未指定では、既存の正規 DTO の teamId/organizationId を保持する。
 */
export function buildBlogCreateBody(
  body: BlogCreateInput,
): components['schemas']['CreateBlogPostRequest'] {
  const { scopeType, scopeId, ...request } = body
  if (scopeType == null) {
    if (scopeId != null) throw new TypeError('BLOG_CREATE_SCOPE_TYPE_REQUIRED')
    return request
  }
  if (scopeType !== 'TEAM' && scopeType !== 'ORGANIZATION' && scopeType !== 'PERSONAL') {
    throw new TypeError('BLOG_CREATE_SCOPE_TYPE_INVALID')
  }

  delete request.teamId
  delete request.organizationId
  if (scopeType === 'PERSONAL') {
    if (scopeId != null) throw new TypeError('BLOG_CREATE_PERSONAL_SCOPE_ID_INVALID')
    return request
  }
  if (typeof scopeId !== 'string' || !scopeId.trim()) {
    throw new TypeError('BLOG_CREATE_SCOPE_ID_REQUIRED')
  }
  return scopeType === 'TEAM'
    ? { ...request, teamId: scopeId }
    : { ...request, organizationId: scopeId }
}

/**
 * 公開／予約公開の送信ボディを組み立てる。
 *
 * BE の `PostStatus` に `SCHEDULED` は存在しない。予約公開は
 * 「`status = PUBLISHED` ＋ 未来の `publishedAt`」で表現する
 * （`SCHEDULED` を送ると `PostStatus.valueOf` が例外を投げて 500 になる）。
 * また `status` は `@NotBlank` なので、即時公開でもボディ省略は不可（400）。
 *
 * @param scheduledAt 予約公開日時。null なら即時公開。
 * @param toOffsetIso `Date` をオフセット付き ISO-8601 へ変換する関数（useDatetime 由来）。
 */
export function buildBlogPublishBody(
  scheduledAt: Date | null,
  toOffsetIso: (date: Date) => string | null,
): BlogPublishRequest {
  if (!scheduledAt) return { status: 'PUBLISHED' }
  const publishedAt = toOffsetIso(scheduledAt)
  return publishedAt ? { status: 'PUBLISHED', publishedAt } : { status: 'PUBLISHED' }
}

interface BlogSettings {
  displayName: string | null
  bio: string | null
  avatarUrl: string | null
  theme: string | null
}

interface BlogShareResponse {
  id: number
  platform: string
  sharedAt: string
}

export function useBlogApi() {
  const api = useApi()

  function buildQuery(params: Record<string, unknown>): string {
    const query = new URLSearchParams()
    for (const [key, value] of Object.entries(params)) {
      if (value !== undefined && value !== null) query.set(key, String(value))
    }
    return query.toString()
  }

  /**
   * FE の `scope_type`/`scope_id`（snake_case）を BE の `teamId`/`organizationId` へ写像する。
   * `getPosts` で確立した作法（scope_type/scope_id → teamId/organizationId）を
   * `getTags`/`createTag` にも適用し、命名の不一致によるスコープ未送信バグを防ぐ。
   */
  function mapScopeParams(params: Record<string, unknown>): Record<string, unknown> {
    const mapped: Record<string, unknown> = { ...params }
    if (mapped.scope_type === 'TEAM' && mapped.scope_id != null) {
      mapped.teamId = mapped.scope_id
    } else if (mapped.scope_type === 'ORGANIZATION' && mapped.scope_id != null) {
      mapped.organizationId = mapped.scope_id
    }
    delete mapped.scope_type
    delete mapped.scope_id
    return mapped
  }

  // === Public / Admin Blog Posts ===
  async function getPosts(params: Record<string, unknown>) {
    const mapped = mapScopeParams(params)
    const qs = buildQuery(mapped)
    return api<{
      data: BlogPostResponse[]
      meta: { page: number; size: number; total: number; totalPages: number }
    }>(`/api/v1/blog/posts?${qs}`)
  }

  async function getPost(slug: string, params: Readonly<Record<string, unknown>> = {}) {
    const query = parseBlogPostReadQuery(params)
    const path = `/api/v1/blog/posts/${encodeURIComponent(slug)}`
    return Object.keys(query).length ? api<{ data: BlogPostResponse }>(path, { query }) : api<{ data: BlogPostResponse }>(path)
  }

  async function getFeed(params?: Record<string, unknown>) {
    const qs = buildQuery(params || {})
    return api<{ data: BlogPostResponse[]; meta: Record<string, unknown> }>(
      `/api/v1/blog/feed?${qs}`,
    )
  }

  async function createPost(body: BlogCreateInput) {
    return api<{ data: BlogPostResponse }>('/api/v1/blog/posts', {
      method: 'POST',
      body: buildBlogCreateBody(body),
    })
  }

  async function updatePost(postId: number, body: Record<string, unknown>) {
    return api<{ data: BlogPostResponse }>(`/api/v1/blog/posts/${postId}`, { method: 'PUT', body })
  }

  async function deletePost(postId: number) {
    return api(`/api/v1/blog/posts/${postId}`, { method: 'DELETE' })
  }

  async function changePublishStatus(postId: number, status: string) {
    return api(`/api/v1/blog/posts/${postId}/publish`, { method: 'PATCH', body: { status } })
  }

  async function bulkUpdatePosts(body: Record<string, unknown>) {
    return api('/api/v1/blog/posts/bulk', { method: 'PATCH', body })
  }

  async function duplicatePost(postId: number) {
    return api<{ data: BlogPostResponse }>(`/api/v1/blog/posts/${postId}/duplicate`, {
      method: 'POST',
    })
  }

  /** プレビュー用リンクを発行する（平文トークンは応答の1回だけ。再発行で旧リンクは失効する。CMP-261202-1736）。 */
  async function createPreviewToken(postId: number) {
    return api<{ data: BlogPreviewToken }>(`/api/v1/blog/posts/${postId}/preview-token`, {
      method: 'POST',
    })
  }

  async function deletePreviewToken(postId: number) {
    return api(`/api/v1/blog/posts/${postId}/preview-token`, { method: 'DELETE' })
  }

  // === Revisions ===
  async function getRevisions(postId: number) {
    return api<{ data: BlogRevision[] }>(`/api/v1/blog/posts/${postId}/revisions`)
  }

  async function restoreRevision(postId: number, revisionId: number) {
    return api<{ data: BlogPostResponse }>(
      `/api/v1/blog/posts/${postId}/revisions/${revisionId}/restore`,
      { method: 'POST' },
    )
  }

  async function autoSave(postId: number, body: Record<string, unknown>) {
    return api<{ data: BlogPostResponse }>(`/api/v1/blog/posts/${postId}/auto-save`, { method: 'PATCH', body })
  }

  // === Tags ===
  /**
   * タグ一覧取得。`scope_type`/`scope_id`（snake_case）を BE の `teamId`/`organizationId` へ写像する
   * （{@link getPosts} と同じ作法。旧実装は呼び出し元が渡す `scopeType`/`scopeId` をそのまま
   * クエリに載せており、BE が読む `teamId`/`organizationId` と名前が一致せずスコープが
   * 一切送信されていなかった）。
   */
  async function getTags(params?: Record<string, unknown>) {
    const mapped = mapScopeParams(params || {})
    const qs = buildQuery(mapped)
    return api<{ data: BlogTag[] }>(`/api/v1/blog/tags?${qs}`)
  }

  /**
   * タグ作成。`scopeType`/`scopeId` を BE の `CreateTagRequest`（teamId/organizationId + name）へ写像する
   * （旧実装は name のみを送信しており、スコープを一切送れず `COMMON_002` になっていた）。
   */
  async function createTag(body: { name: string; scopeType?: string; scopeId?: string | number }) {
    const mapped = mapScopeParams({
      scope_type: body.scopeType,
      scope_id: body.scopeId,
    })
    return api<{ data: BlogTag }>('/api/v1/blog/tags', {
      method: 'POST',
      body: { name: body.name, ...mapped },
    })
  }

  async function updateTag(tagId: number, body: { name: string }) {
    return api<{ data: BlogTag }>(`/api/v1/blog/tags/${tagId}`, { method: 'PUT', body })
  }

  async function deleteTag(tagId: number) {
    return api(`/api/v1/blog/tags/${tagId}`, { method: 'DELETE' })
  }

  // === Series ===
  async function getSeries(params?: Record<string, unknown>) {
    const qs = buildQuery(params || {})
    return api<{ data: BlogSeries[] }>(`/api/v1/blog/series?${qs}`)
  }

  async function createSeries(body: Record<string, unknown>) {
    return api<{ data: BlogSeries }>('/api/v1/blog/series', { method: 'POST', body })
  }

  async function updateSeries(seriesId: number, body: Record<string, unknown>) {
    return api<{ data: BlogSeries }>(`/api/v1/blog/series/${seriesId}`, { method: 'PUT', body })
  }

  async function deleteSeries(seriesId: number) {
    return api(`/api/v1/blog/series/${seriesId}`, { method: 'DELETE' })
  }

  // === User Blog (me) ===
  async function getMyPosts(params?: Record<string, unknown>) {
    const qs = buildQuery(params || {})
    return api<{ data: BlogPostResponse[]; meta: Record<string, unknown> }>(
      `/api/v1/users/me/blog/posts?${qs}`,
    )
  }

  /**
   * 編集画面用の取得（CMP-261202-1046）。作者本人とスコープ ADMIN が取れる（書込 API と同じ門）。
   * 本文は生ソース（署名 URL 未解決）で、audit.version を次の保存へ送る。
   */
  async function getEditablePost(postId: number) {
    return api<{ data: BlogPostResponse }>(`/api/v1/blog/posts/${postId}/edit-source`)
  }

  async function createMyPost(body: BlogCreateInput) {
    return api<{ data: BlogPostResponse }>('/api/v1/users/me/blog/posts', {
      method: 'POST',
      body: buildBlogCreateBody(body),
    })
  }

  async function updateMyPost(postId: number, body: Record<string, unknown>) {
    return api<{ data: BlogPostResponse }>(`/api/v1/users/me/blog/posts/${postId}`, {
      method: 'PUT',
      body,
    })
  }

  /** 投稿者本人が公開ページへの表示可否を切り替える。 */
  async function patchPublicVisible(postId: number, publicVisible: boolean) {
    // 応答は加算後の記事 version（編集画面が次の保存へ送る version）
    return api<{ data: { publicVisible: boolean, version: number } }>(`/api/v1/blog/posts/${postId}/public-visible`, {
      method: 'PATCH',
      body: { publicVisible },
    })
  }

  async function deleteMyPost(postId: number) {
    return api(`/api/v1/users/me/blog/posts/${postId}`, { method: 'DELETE' })
  }

  /**
   * 公開ステータス変更。`status` は BE 側 `@NotBlank` のため必須
   * （ボディ省略・snake_case キーは 400 になる）。ボディは {@link buildBlogPublishBody} で組み立てる。
   */
  async function publishMyPost(postId: number, body: BlogPublishRequest) {
    return api<{ data: BlogPostResponse }>(`/api/v1/users/me/blog/posts/${postId}/publish`, { method: 'PATCH', body })
  }

  async function selfReviewPost(postId: number, body: Record<string, unknown>) {
    return api<{ data: BlogPostResponse }>(`/api/v1/users/me/blog/posts/${postId}/self-review`, { method: 'PATCH', body })
  }

  async function sharePost(postId: number, body: Record<string, unknown>) {
    return api<{ data: BlogShareResponse }>(`/api/v1/users/me/blog/posts/${postId}/share`, {
      method: 'POST',
      body,
    })
  }

  async function deleteShare(postId: number, shareId: number) {
    return api(`/api/v1/users/me/blog/posts/${postId}/shares/${shareId}`, { method: 'DELETE' })
  }

  // === User Blog Settings ===
  async function getMyBlogSettings() {
    return api<{ data: BlogSettings }>('/api/v1/users/me/blog/settings')
  }

  async function updateMyBlogSettings(body: Partial<BlogSettings>) {
    return api<{ data: BlogSettings }>('/api/v1/users/me/blog/settings', { method: 'PUT', body })
  }

  // === User Blog Posts (public) ===
  async function getUserPosts(userId: number, params?: Record<string, unknown>) {
    const qs = buildQuery(params || {})
    return api<{ data: BlogPostResponse[]; meta: Record<string, unknown> }>(
      `/api/v1/users/${userId}/blog/posts?${qs}`,
    )
  }

  async function getUserPost(userId: string, slug: string) {
    return api<{ data: BlogPostResponse }>(`/api/v1/users/${userId}/blog/posts/${encodeURIComponent(slug)}`)
  }

  // === Blog Reactions (みたよ！) ===
  async function addMitayo(postId: number) {
    return api<{ data: BlogReactionResponse }>(`/api/v1/blog/posts/${postId}/reactions`, {
      method: 'POST',
    })
  }

  async function removeMitayo(postId: number) {
    return api<{ data: BlogReactionResponse }>(`/api/v1/blog/posts/${postId}/reactions`, {
      method: 'DELETE',
    })
  }

  return {
    getPosts,
    getPost,
    getFeed,
    createPost,
    updatePost,
    deletePost,
    changePublishStatus,
    bulkUpdatePosts,
    duplicatePost,
    createPreviewToken,
    deletePreviewToken,
    getRevisions,
    restoreRevision,
    autoSave,
    getTags,
    createTag,
    updateTag,
    deleteTag,
    getSeries,
    createSeries,
    updateSeries,
    deleteSeries,
    getMyPosts,
    getEditablePost,
    createMyPost,
    updateMyPost,
    patchPublicVisible,
    deleteMyPost,
    publishMyPost,
    selfReviewPost,
    sharePost,
    deleteShare,
    getMyBlogSettings,
    updateMyBlogSettings,
    getUserPosts,
    getUserPost,
    addMitayo,
    removeMitayo,
  }
}
