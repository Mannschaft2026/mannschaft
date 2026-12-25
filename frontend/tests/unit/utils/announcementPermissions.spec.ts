import { describe, expect, it } from 'vitest'
import { toAnnouncementItem, toDashboardAnnouncementItem } from '~/utils/announcementAdapter'
import { canManageAnnouncements, canUnflagAnnouncement } from '~/utils/announcementPermissions'

/**
 * CMP-261224-0722 AC10 / CMP-261218-1643 AC-9: お知らせの管理可否と解除（×）の真偽表。
 *
 * 退会者が作者のお知らせは API で作者 ID が null になる。作者 null を「本人」と取り違えて非管理者に×を
 * 出さないこと、管理できる者は作者 null でも解除できることを固定する。
 */
describe('canManageAnnouncements（AC10 管理可否）', () => {
  it.each([
    ['ADMIN', true, 'ADMIN', false, true],
    ['MC あり DEPUTY_ADMIN（D+）', false, 'DEPUTY_ADMIN', true, true],
    ['MC なし DEPUTY_ADMIN（D0）', false, 'DEPUTY_ADMIN', false, false],
    ['MC あり MEMBER（M+）', false, 'MEMBER', true, false],
    ['SUPPORTER', false, 'SUPPORTER', false, false],
    ['権限の読込前・失敗', false, null, false, false],
  ] as const)('%s', (_label, isScopeAdmin, roleName, hasManageContent, expected) => {
    expect(canManageAnnouncements({ isScopeAdmin, roleName, hasManageContent })).toBe(expected)
  })
})

describe('canUnflagAnnouncement（AC10 ×ボタンの真偽表）', () => {
  const me = 10
  const other = 20

  it('非管理者 × 他人のお知らせ = 非表示', () => {
    expect(canUnflagAnnouncement({ author: { id: other } }, false, me)).toBe(false)
  })

  it('非管理者 × 本人のお知らせ = 表示', () => {
    expect(canUnflagAnnouncement({ author: { id: me } }, false, me)).toBe(true)
  })

  it('非管理者 × 作者 null（退会者） = 非表示', () => {
    expect(canUnflagAnnouncement({ author: null }, false, me)).toBe(false)
  })

  it('非管理者 × 作者 null で閲覧者 ID も未確定 = 非表示（null 同士を本人と見なさない）', () => {
    expect(canUnflagAnnouncement({ author: null }, false, null)).toBe(false)
    expect(canUnflagAnnouncement({ author: null }, false, undefined)).toBe(false)
  })

  it('管理者 × 作者 null（退会者）・他人 = 表示', () => {
    expect(canUnflagAnnouncement({ author: null }, true, me)).toBe(true)
    expect(canUnflagAnnouncement({ author: { id: other } }, true, me)).toBe(true)
  })

  it('ダッシュボードの mine が作者 ID より優先される', () => {
    expect(canUnflagAnnouncement({ mine: true, author: null }, false, me)).toBe(true)
    expect(canUnflagAnnouncement({ mine: false, author: null }, false, me)).toBe(false)
  })

  it('実 BE 応答の authorId: null（明示 null）を adapter に通しても、非管理者は非表示・管理者は表示', () => {
    const item = toAnnouncementItem({ id: 5, scopeType: 'TEAM', scopeId: 8, sourceType: 'BLOG_POST', sourceId: 3,
      authorId: null })
    expect(item.author).toBeNull()
    expect(canUnflagAnnouncement(item, false, me)).toBe(false)
    expect(canUnflagAnnouncement(item, true, me)).toBe(true)
  })

  it('ダッシュボード応答の mine は adapter を通る（無い・false は本人と見なさない）', () => {
    const base = { id: 5, scope_type: 'TEAM', scope_id: 8 }
    expect(toDashboardAnnouncementItem({ ...base, mine: true }).mine).toBe(true)
    expect(toDashboardAnnouncementItem({ ...base, mine: false }).mine).toBe(false)
    expect(toDashboardAnnouncementItem(base).mine).toBe(false)
  })
})
