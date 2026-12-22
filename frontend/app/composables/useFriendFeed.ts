import { getCurrentScope, onScopeDispose } from 'vue'
import type {
  FriendFeedForwardStatus,
  FriendFeedMeta,
  FriendFeedParams,
  FriendFeedPost,
  FriendFeedResponse,
} from '~/types/friendFeed'
import { isScopeNotFound } from '~/utils/loadError'

type ForwardUpdate = (status: FriendFeedForwardStatus) => FriendFeedForwardStatus

/** フレンド管理者フィードの取得と転送状態を管理する。 */
export function useFriendFeed(teamId: string) {
  const api = useApi()
  const { handleApiError } = useErrorHandler()

  const posts = ref<FriendFeedPost[]>([])
  const meta = ref<FriendFeedMeta | null>(null)
  const loading = ref(false)
  const error = shallowRef<unknown>()
  const failed = ref(false)
  const loadingMore = ref(false)
  const loadMoreError = shallowRef<unknown>()
  const loadMoreFailed = ref(false)
  const nextCursor = ref<number | null>(null)
  const canLoadMore = computed(() => nextCursor.value !== null)
  const generation = ref(0)
  let active = true
  let pageParams: FriendFeedParams = {}
  const refreshUpdates = new Map<number, ForwardUpdate>()

  if (getCurrentScope()) onScopeDispose(() => { active = false })

  function isCurrent(version: number) {
    return active && generation.value === version
  }

  function requestFeed(params: FriendFeedParams) {
    const query = new URLSearchParams()
    if (params.folderId !== undefined) query.set('folder_id', String(params.folderId))
    if (params.sourceTeamId !== undefined) query.set('source_team_id', String(params.sourceTeamId))
    if (params.forwardedOnly !== undefined) query.set('forwarded_only', String(params.forwardedOnly))
    if (params.cursor !== undefined) query.set('cursor', String(params.cursor))
    if (params.limit !== undefined) query.set('limit', String(params.limit))

    const qs = query.toString()
    return api<FriendFeedResponse>(`/api/v1/teams/${teamId}/friend-feed${qs ? '?' + qs : ''}`)
  }

  function rememberPage(result: FriendFeedResponse, requestedCursor?: number) {
    meta.value = result.meta
    const { hasNext, nextCursor: cursor } = result.meta
    // カーソルは降順の最終投稿 ID。同じ位置・逆方向・空の応答では続きに進めない。
    nextCursor.value = result.data.length > 0 && hasNext && cursor !== null
      && Number.isSafeInteger(cursor) && cursor > 0
      && (requestedCursor === undefined || cursor < requestedCursor)
      ? cursor : null
  }

  function showReadError(cause: unknown) {
    error.value = cause
    failed.value = true
    if (isScopeNotFound(cause)) {
      posts.value = []
      meta.value = null
      nextCursor.value = null
    }
    else {
      handleApiError(cause, 'friend-feed')
    }
  }

  /** 新規取得では一覧を取り直し、進行中の続き取得を破棄する。 */
  async function fetchFeed(params: FriendFeedParams = {}) {
    const version = ++generation.value
    const requestParams = { ...params }
    pageParams = requestParams
    refreshUpdates.clear()
    loading.value = true
    error.value = undefined
    failed.value = false
    loadingMore.value = false
    loadMoreError.value = undefined
    loadMoreFailed.value = false
    try {
      const result = await requestFeed(requestParams)
      if (!isCurrent(version)) return
      posts.value = result.data.map(post => withForwardUpdate(post, refreshUpdates.get(post.postId)))
      rememberPage(result, requestParams.cursor)
    }
    catch (cause) {
      if (isCurrent(version)) showReadError(cause)
    }
    finally {
      if (isCurrent(version)) {
        loading.value = false
        refreshUpdates.clear()
      }
    }
  }

  async function loadMore() {
    const cursor = nextCursor.value
    if (cursor === null || loading.value || loadingMore.value || failed.value) return
    const version = generation.value
    loadingMore.value = true
    loadMoreError.value = undefined
    loadMoreFailed.value = false
    try {
      const result = await requestFeed({ ...pageParams, cursor, limit: meta.value?.limit })
      if (!isCurrent(version)) return
      // 取得中に更新した転送状態を、重複して返った投稿の状態で上書きしない。
      const knownIds = new Set(posts.value.map(post => post.postId))
      for (const post of result.data) {
        if (!knownIds.has(post.postId)) {
          knownIds.add(post.postId)
          posts.value.push(post)
        }
      }
      rememberPage(result, cursor)
    }
    catch (cause) {
      if (!isCurrent(version)) return
      if (isScopeNotFound(cause)) {
        showReadError(cause)
      }
      else {
        loadMoreError.value = cause
        loadMoreFailed.value = true
        handleApiError(cause, 'friend-feed')
      }
    }
    finally {
      if (isCurrent(version)) loadingMore.value = false
    }
  }

  function withForwardUpdate(post: FriendFeedPost, update?: ForwardUpdate) {
    return update ? { ...post, forwardStatus: update(post.forwardStatus) } : post
  }

  function updateForward(postId: number, update: ForwardUpdate, applyAfterRefresh = update) {
    if (!active || failed.value) return
    const index = posts.value.findIndex(post => post.postId === postId)
    const post = posts.value[index]
    if (post) posts.value[index] = withForwardUpdate(post, update)
    // 再取得の応答が操作より前の内容でも、取得中に確定した更新を残す。
    if (loading.value) {
      const previous = refreshUpdates.get(postId)
      refreshUpdates.set(postId, previous ? status => applyAfterRefresh(previous(status)) : applyAfterRefresh)
    }
  }

  function markAsForwarded(postId: number, forwardId: number) {
    const previousId = posts.value.find(post => post.postId === postId)?.forwardStatus.forwardId
    const forwarded: FriendFeedForwardStatus = {
      isForwarded: true,
      forwardId,
      forwardedAt: new Date().toISOString(),
    }
    // 実行結果は表示中のカードへ反映する。再取得では別の新しい転送 ID を残す。
    updateForward(postId, () => forwarded, status =>
      !status.isForwarded || status.forwardId === previousId ? forwarded : status)
  }

  function markAsRevoked(postId: number, forwardId: number) {
    // 取消した ID だけを取り除き、後続の別 ID の転送には触れない。
    updateForward(postId, status => status.forwardId === forwardId ? {
      isForwarded: false,
      forwardId: null,
      forwardedAt: null,
    } : status)
  }

  return {
    posts, meta, loading, error, failed, generation, canLoadMore, loadingMore, loadMoreError, loadMoreFailed,
    fetchFeed, loadMore, markAsForwarded, markAsRevoked,
  }
}
