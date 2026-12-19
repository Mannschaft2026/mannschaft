import { describe, expect, it } from 'vitest'
import {
  buildBlogVisibilityOptions,
  canSelectFollowersOnly,
  normalizeLoadedBlogVisibility,
} from './blogVisibility'

// CMP-261008-1704: FOLLOWERS_ONLY を選べるのは「個人ブログ かつ 実名（identity=REAL_NAME）」の記事だけ。

describe('canSelectFollowersOnly', () => {
  it('個人ブログ＋実名だけ true', () => {
    expect(canSelectFollowersOnly({ isPersonal: true, identity: 'REAL_NAME' })).toBe(true)
  })
  it('匿名名義・チーム・組織・名義不明は false', () => {
    expect(canSelectFollowersOnly({ isPersonal: true, identity: 'SOCIAL_PROFILE' })).toBe(false)
    expect(canSelectFollowersOnly({ isPersonal: false, identity: 'REAL_NAME' })).toBe(false)
    expect(canSelectFollowersOnly({ isPersonal: true, identity: null })).toBe(false)
  })
})

describe('buildBlogVisibilityOptions', () => {
  it('実名の個人記事は FOLLOWERS_ONLY を含む', () => {
    expect(buildBlogVisibilityOptions({ isPersonal: true, identity: 'REAL_NAME', current: 'PRIVATE' }))
      .toEqual(['PUBLIC', 'FOLLOWERS_ONLY', 'PRIVATE'])
  })
  it('匿名名義の個人記事は FOLLOWERS_ONLY を出さない', () => {
    expect(buildBlogVisibilityOptions({ isPersonal: true, identity: 'SOCIAL_PROFILE', current: 'PRIVATE' }))
      .toEqual(['PUBLIC', 'PRIVATE'])
  })
  it('現在値が選択肢に無ければ、その値を保ったまま加える', () => {
    expect(buildBlogVisibilityOptions({ isPersonal: true, identity: 'REAL_NAME', current: 'MEMBERS_ONLY' }))
      .toEqual(['PUBLIC', 'FOLLOWERS_ONLY', 'PRIVATE', 'MEMBERS_ONLY'])
  })
})

describe('normalizeLoadedBlogVisibility（AC-47）', () => {
  it('匿名名義の個人記事が FOLLOWERS_ONLY なら PRIVATE に倒し、倒したことを返す', () => {
    expect(normalizeLoadedBlogVisibility({ isPersonal: true, identity: 'SOCIAL_PROFILE', visibility: 'FOLLOWERS_ONLY' }))
      .toEqual({ visibility: 'PRIVATE', downgraded: true })
  })
  it('実名の FOLLOWERS_ONLY はそのまま', () => {
    expect(normalizeLoadedBlogVisibility({ isPersonal: true, identity: 'REAL_NAME', visibility: 'FOLLOWERS_ONLY' }))
      .toEqual({ visibility: 'FOLLOWERS_ONLY', downgraded: false })
  })
  it('FOLLOWERS_ONLY 以外は触らない', () => {
    expect(normalizeLoadedBlogVisibility({ isPersonal: true, identity: 'SOCIAL_PROFILE', visibility: 'PUBLIC' }))
      .toEqual({ visibility: 'PUBLIC', downgraded: false })
  })
})
