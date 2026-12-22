import { describe, expect, it } from 'vitest'
import { canPublishToRecruitmentTargets, canSaveRecruitmentTargets, isRecruitmentTargetAllowed } from './recruitmentDistribution'

describe('CMP-261005-2102 募集の公開範囲と配信先', () => {
  it('公開では全候補を選択でき、公開フィードが保存済みの場合に公開できる', () => {
    expect(isRecruitmentTargetAllowed('PUBLIC', 'PUBLIC_FEED')).toBe(true)
    expect(isRecruitmentTargetAllowed('PUBLIC', 'MEMBERS')).toBe(true)
    expect(canSaveRecruitmentTargets('PUBLIC', ['MEMBERS'])).toBe(true)
    expect(canPublishToRecruitmentTargets('PUBLIC', ['MEMBERS'])).toBe(false)
    expect(canPublishToRecruitmentTargets('PUBLIC', ['PUBLIC_FEED', 'MEMBERS'])).toBe(true)
  })

  it('スコープ限定の既存の公開フィード指定は、外してから公開できる', () => {
    expect(isRecruitmentTargetAllowed('SCOPE_ONLY', 'PUBLIC_FEED')).toBe(false)
    expect(canSaveRecruitmentTargets('SCOPE_ONLY', ['PUBLIC_FEED', 'MEMBERS'])).toBe(false)
    expect(canPublishToRecruitmentTargets('SCOPE_ONLY', ['PUBLIC_FEED', 'MEMBERS'])).toBe(false)
    expect(canPublishToRecruitmentTargets('SCOPE_ONLY', ['MEMBERS', 'FOLLOWERS'])).toBe(true)
  })

  it('サポーター限定ではサポーターのみを許可し、全削除で公開しない', () => {
    expect(isRecruitmentTargetAllowed('SUPPORTERS_ONLY', 'FOLLOWERS')).toBe(false)
    expect(canPublishToRecruitmentTargets('SUPPORTERS_ONLY', ['SUPPORTERS', 'FOLLOWERS'])).toBe(false)
    expect(canPublishToRecruitmentTargets('SUPPORTERS_ONLY', [])).toBe(false)
    expect(canPublishToRecruitmentTargets('SUPPORTERS_ONLY', ['SUPPORTERS'])).toBe(true)
  })
})
