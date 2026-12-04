import { describe, expect, it } from 'vitest'
import type { InboxItem } from '~/types/inbox'
import { isConfirmableFold, shouldShowGroupBadge } from './inboxGroup'

describe('インボックスの件数バッジ', () => {
  it('確認通知の畳み（代表が CONFIRMABLE）では出さない', () => {
    const item = { sourceType: 'CONFIRMABLE', groupCount: 2, groupMembers: [{ sourceType: 'CONFIRMABLE', sourceId: 1 }, { sourceType: 'NOTIFICATION', sourceId: 9 }] } satisfies Pick<InboxItem, 'sourceType' | 'groupCount' | 'groupMembers'>
    expect(isConfirmableFold(item)).toBe(true)
    expect(shouldShowGroupBadge(item)).toBe(false)
  })

  it('代表が NOTIFICATION でも構成に CONFIRMABLE があれば出さない', () => {
    const item = { sourceType: 'NOTIFICATION', groupCount: 3, groupMembers: [{ sourceType: 'NOTIFICATION', sourceId: 9 }, { sourceType: 'CONFIRMABLE', sourceId: 1 }] } satisfies Pick<InboxItem, 'sourceType' | 'groupCount' | 'groupMembers'>
    expect(shouldShowGroupBadge(item)).toBe(false)
  })

  it('ほかの種類の畳みは従来どおり出す', () => {
    const item = { sourceType: 'NOTIFICATION', groupCount: 2, groupMembers: [{ sourceType: 'NOTIFICATION', sourceId: 1 }, { sourceType: 'ANNOUNCEMENT', sourceId: 2 }] } satisfies Pick<InboxItem, 'sourceType' | 'groupCount' | 'groupMembers'>
    expect(isConfirmableFold(item)).toBe(false)
    expect(shouldShowGroupBadge(item)).toBe(true)
  })

  it('単独（groupCount が 1 または未指定）では出さない', () => {
    expect(shouldShowGroupBadge({ sourceType: 'NOTIFICATION', groupCount: 1 })).toBe(false)
    expect(shouldShowGroupBadge({ sourceType: 'NOTIFICATION' })).toBe(false)
  })
})
