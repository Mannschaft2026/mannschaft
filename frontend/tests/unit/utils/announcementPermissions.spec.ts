import { describe, expect, it } from 'vitest'
import { toAnnouncementItem } from '~/utils/announcementAdapter'
import { canRemoveAnnouncement } from '~/utils/announcementPermissions'

/**
 * CMP-261218-1643 AC-9: お知らせの解除（×）ボタンの真偽表。
 *
 * 退会者が作者のお知らせは API で作者 ID が null になる（AC-1〜AC-3）。作者 null を「本人」と取り違えて
 * 非管理者に×を出さないこと、管理者は作者 null でも従来どおり解除できることを固定する。
 */
describe('canRemoveAnnouncement（AC-9 ×ボタンの真偽表）', () => {
  const me = 10
  const other = 20

  it('AC-9 非管理者 × 他人のお知らせ = 非表示', () => {
    expect(canRemoveAnnouncement({ author: { id: other } }, false, me)).toBe(false)
  })

  it('AC-9 非管理者 × 本人のお知らせ = 表示', () => {
    expect(canRemoveAnnouncement({ author: { id: me } }, false, me)).toBe(true)
  })

  it('AC-9 非管理者 × 作者 null（退会者） = 非表示', () => {
    expect(canRemoveAnnouncement({ author: null }, false, me)).toBe(false)
  })

  it('AC-9 非管理者 × 作者 null で閲覧者 ID も未確定（null / undefined） = 非表示（null 同士を本人と見なさない）', () => {
    expect(canRemoveAnnouncement({ author: null }, false, null)).toBe(false)
    expect(canRemoveAnnouncement({ author: null }, false, undefined)).toBe(false)
  })

  it('AC-9 管理者 × 作者 null（退会者） = 表示', () => {
    expect(canRemoveAnnouncement({ author: null }, true, me)).toBe(true)
  })

  it('AC-9 管理者 × 他人のお知らせ = 表示', () => {
    expect(canRemoveAnnouncement({ author: { id: other } }, true, me)).toBe(true)
  })

  it('AC-9 実 BE 応答の authorId: null（明示 null）を adapter に通しても、非管理者は非表示・管理者は表示', () => {
    const item = toAnnouncementItem({ id: 5, scopeType: 'TEAM', scopeId: 8, sourceType: 'BLOG_POST', sourceId: 3,
      authorId: null })
    expect(item.author).toBeNull()
    expect(canRemoveAnnouncement(item, false, me)).toBe(false)
    expect(canRemoveAnnouncement(item, true, me)).toBe(true)
  })
})
