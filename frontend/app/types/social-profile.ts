import type { components } from '~/types/generated'

export type FollowTargetType = 'USER' | 'SOCIAL_PROFILE' | 'TEAM' | 'ORGANIZATION'

export interface SocialProfile {
  id: number
  userId: number | null
  handle: string
  displayName: string
  avatarUrl: string | null
  bio: string | null
  isActive: boolean
  followerCount: number
  followingCount: number
  isFollowing?: boolean
  createdAt: string
}

export interface CreateSocialProfileRequest {
  handle: string
  displayName: string
  bio?: string
}

/** 一覧専用の公開表示契約は公式生成型を正本にする。 */
export type FollowRecord = components['schemas']['FollowListResponse']

export interface FollowCheckResponse {
  isFollowing: boolean
}

export type FollowListVisibility = 'PUBLIC' | 'FRIENDS_ONLY' | 'PRIVATE'

export interface FollowListVisibilityResponse {
  visibility: FollowListVisibility
}

export interface FollowPageResponse {
  data: FollowRecord[]
  meta: {
    nextCursor: string | null
  }
}
