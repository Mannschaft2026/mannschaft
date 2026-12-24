import { describe, expect, it } from 'vitest'
import { followListTarget } from './followListTarget'
import type { FollowRecord } from '~/types/social-profile'

const relation: FollowRecord = { id: 1, followerType: 'USER', followerId: 501,
  followedType: 'TEAM', followedId: 99, createdAt: '2026-11-20T12:00:00',
  displayName: '公開対象', avatarUrl: null, handle: null, slug: 'public-team' }

describe('フォロー一覧の相手側リンク', () => {
  it('同じ数値IDでも関係の方向と種別を取り違えない', () => {
    expect(followListTarget(relation, true)).toBe('/teams/public-team')
    expect(followListTarget({ ...relation, handle: 'actor' }, false)).toBe('/social/actor')
  })
  it('公開表示情報がない関係行はリンクしない', () => {
    expect(followListTarget({ ...relation, displayName: null }, true)).toBeNull()
    expect(followListTarget({ ...relation, slug: null }, true)).toBeNull()
  })
})
