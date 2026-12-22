import { describe, expect, it } from 'vitest'
import { ORG_ADMIN_SEGMENT_POLICY, TEAM_ADMIN_SEGMENT_POLICY, shouldLeaveAdminSegment } from '~/composables/useAdminSegmentGuard'

/**
 * CMP-261010-1127 AC-1127-30（御裁可 B1）: サポーター管理は ADMIN・DEPUTY_ADMIN 全員。組織も副管理者以上にそろえる。
 * 注: 既存の useAdminSegmentGuard.spec.ts の ASG-03 は「組織の supporters は副管理者不可」を固定しているため、
 * 実装時に ASG-03 の supporters を外す必要がある（本 spec と矛盾する）。
 */
const deputy = { adminLens: true, isAdmin: false, isAdminOrDeputy: true }
const member = { adminLens: true, isAdmin: false, isAdminOrDeputy: false }

describe('AC-1127-30: サポーター管理ルートの滞在', () => {
  it('組織の supporters は adminOrDeputy（チームと同じ）', () => {
    expect(ORG_ADMIN_SEGMENT_POLICY.supporters).toBe('adminOrDeputy')
    expect(TEAM_ADMIN_SEGMENT_POLICY.supporters).toBe('adminOrDeputy')
  })

  it('DEPUTY_ADMIN は組織の supporters に留まる', () => {
    expect(shouldLeaveAdminSegment({ ...deputy, tab: 'supporters', ready: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(false)
  })

  it('権限の無い人は両スコープとも差し戻す', () => {
    expect(shouldLeaveAdminSegment({ ...member, tab: 'supporters', ready: true, policy: ORG_ADMIN_SEGMENT_POLICY })).toBe(true)
    expect(shouldLeaveAdminSegment({ ...member, tab: 'supporters', ready: true, policy: TEAM_ADMIN_SEGMENT_POLICY })).toBe(true)
  })
})
