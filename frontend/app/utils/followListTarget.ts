import type { FollowRecord } from '~/types/social-profile'

/** 表示情報を公開できる相手側だけにプロフィール導線を付ける。 */
export function followListTarget(record: FollowRecord, following: boolean): string | null {
  if (!record.displayName) return null
  const type = following ? record.followedType : record.followerType
  if (type === 'USER' && record.handle) return `/social/${record.handle}`
  if (type === 'TEAM' && record.slug) return `/teams/${record.slug}`
  if (type === 'ORGANIZATION' && record.slug) return `/organizations/${record.slug}`
  return null
}
