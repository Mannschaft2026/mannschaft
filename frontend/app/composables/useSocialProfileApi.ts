import type {
  SocialProfile,
  CreateSocialProfileRequest,
  FollowCheckResponse,
  FollowTargetType,
  FollowListVisibility,
  FollowListVisibilityResponse,
} from '~/types/social-profile'
import type { components } from '~/types/generated'

type ProfileResponse = components['schemas']['ProfileResponse']
type FollowPage = components['schemas']['CursorPagedResponseFollowListResponse']
/** ユーザーへのフォロー状態（BE FollowStateResponse。生成型が正準）。 */
export type UserFollowState = components['schemas']['FollowStateResponse']

export function useSocialProfileApi() {
  const api = useApi()

  const PROFILES = '/api/v1/social/profiles'
  const FOLLOWS = '/api/v1/social/follows'

  async function getMyProfile(): Promise<SocialProfile | null> {
    const res = await api<{ data: ProfileResponse | null }>(`${PROFILES}/me`)
    if (!res.data) return null
    return toSocialProfile(res.data)
  }

  function toSocialProfile(d: ProfileResponse): SocialProfile {
    return {
      id: d.id ?? 0,
      userId: d.userId ?? null,
      handle: d.handle ?? '',
      displayName: d.displayName ?? '',
      avatarUrl: d.avatarUrl ?? null,
      bio: d.bio ?? null,
      isActive: d.isActive ?? true,
      followerCount: d.followerCount ?? 0,
      followingCount: d.followingCount ?? 0,
      createdAt: d.createdAt ?? '',
    }
  }

  async function getByHandle(handle: string) {
    const res = await api<{ data: ProfileResponse }>(`${PROFILES}/handle/${handle}`)
    return toSocialProfile(res.data)
  }

  async function getByUserId(userId: number) {
    const res = await api<{ data: SocialProfile }>(`${PROFILES}/users/${userId}`)
    return res.data
  }

  async function create(body: CreateSocialProfileRequest) {
    const res = await api<{ data: SocialProfile }>(PROFILES, {
      method: 'POST',
      body,
    })
    return res.data
  }

  async function updateMyProfile(body: Partial<CreateSocialProfileRequest>) {
    const res = await api<{ data: SocialProfile }>(`${PROFILES}/me`, {
      method: 'PATCH',
      body,
    })
    return res.data
  }

  async function deleteMyProfile() {
    await api(`${PROFILES}/me`, { method: 'DELETE' })
  }

  async function follow(body: { followedType: FollowTargetType; followedId: number }) {
    await api(FOLLOWS, {
      method: 'POST',
      body,
    })
  }

  /** ユーザー（USER→USER）へのフォロー状態。操作の出し分け（canFollow・reason）の正本（CMP-261008-1704）。 */
  async function getUserFollowState(userId: number): Promise<UserFollowState> {
    const res = await api<{ data: UserFollowState }>(`/api/v1/users/${userId}/follow-state`)
    return res.data
  }

  async function unfollow(body: { followedType: string; followedId: number }) {
    // BE の DELETE /api/v1/social/follows は followedType・followedId を @RequestParam（クエリ）で受ける
    const query = new URLSearchParams({ followedType: body.followedType, followedId: String(body.followedId) })
    await api(`${FOLLOWS}?${query.toString()}`, { method: 'DELETE' })
  }

  async function listFollowing(params?: { cursor?: string; size?: number }) {
    const query = new URLSearchParams()
    if (params?.cursor) query.set('cursor', params.cursor)
    if (params?.size) query.set('size', String(params.size))
    const qs = query.toString()
    const res = await api<FollowPage>(
      `${FOLLOWS}/following${qs ? `?${qs}` : ''}`,
    )
    return { ...res, data: res.data ?? [], meta: { ...res.meta, nextCursor: res.meta?.nextCursor ?? null } }
  }

  async function listFollowers(params?: { cursor?: string; size?: number }) {
    const query = new URLSearchParams()
    if (params?.cursor) query.set('cursor', params.cursor)
    if (params?.size) query.set('size', String(params.size))
    const qs = query.toString()
    const res = await api<FollowPage>(
      `${FOLLOWS}/followers${qs ? `?${qs}` : ''}`,
    )
    return { ...res, data: res.data ?? [], meta: { ...res.meta, nextCursor: res.meta?.nextCursor ?? null } }
  }

  async function checkFollow(followedType: FollowTargetType, followedId: number) {
    const res = await api<{ data: FollowCheckResponse }>(
      `${FOLLOWS}/check?followedType=${followedType}&followedId=${followedId}`,
    )
    return res.data
  }

  async function getFollowListVisibility(): Promise<FollowListVisibility> {
    const res = await api<{ data: FollowListVisibilityResponse }>('/api/v1/users/me/follow-list-visibility')
    return res.data.visibility
  }

  async function updateFollowListVisibility(visibility: FollowListVisibility): Promise<void> {
    await api('/api/v1/users/me/follow-list-visibility', {
      method: 'PUT',
      body: { visibility },
    })
  }

  async function getUserFollowing(userId: number, params?: { cursor?: string; size?: number }) {
    const query = new URLSearchParams()
    if (params?.cursor) query.set('cursor', params.cursor)
    if (params?.size) query.set('size', String(params.size))
    const qs = query.toString()
    const res = await api<FollowPage>(
      `/api/v1/users/${userId}/following${qs ? `?${qs}` : ''}`,
    )
    return { ...res, data: res.data ?? [], meta: { ...res.meta, nextCursor: res.meta?.nextCursor ?? null } }
  }

  async function getUserFollowers(userId: number, params?: { cursor?: string; size?: number }) {
    const query = new URLSearchParams()
    if (params?.cursor) query.set('cursor', params.cursor)
    if (params?.size) query.set('size', String(params.size))
    const qs = query.toString()
    const res = await api<FollowPage>(
      `/api/v1/users/${userId}/followers${qs ? `?${qs}` : ''}`,
    )
    return { ...res, data: res.data ?? [], meta: { ...res.meta, nextCursor: res.meta?.nextCursor ?? null } }
  }

  return {
    getMyProfile,
    getUserFollowState,
    getByHandle,
    getByUserId,
    create,
    updateMyProfile,
    deleteMyProfile,
    follow,
    unfollow,
    listFollowing,
    listFollowers,
    checkFollow,
    getFollowListVisibility,
    updateFollowListVisibility,
    getUserFollowing,
    getUserFollowers,
  }
}
