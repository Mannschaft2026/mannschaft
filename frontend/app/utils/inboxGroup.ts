import type { InboxItem } from '~/types/inbox'

/**
 * 確認通知の畳みかどうか。
 * 確認通知は受信者の行・ベルの通知の行・リマインドの行を dedupeKey `CONFIRMABLE_NOTIFICATION:{parentId}` で
 * 1 枚に畳む。構成が同じ 1 件の確認通知なので、代表または構成メンバーに CONFIRMABLE があれば確認通知の畳み。
 */
export function isConfirmableFold(item: Pick<InboxItem, 'sourceType' | 'groupMembers'>): boolean {
  return item.sourceType === 'CONFIRMABLE'
    || (item.groupMembers ?? []).some(m => m.sourceType === 'CONFIRMABLE')
}

/**
 * 「+N件」の件数バッジを出すか。
 * 2 件以上を畳んだカードで出す。ただし確認通知の畳みは「ほかに N 件ある」ではなく同じ 1 件の別表現なので出さない。
 */
export function shouldShowGroupBadge(item: Pick<InboxItem, 'sourceType' | 'groupMembers' | 'groupCount'>): boolean {
  return (item.groupCount ?? 1) > 1 && !isConfirmableFold(item)
}
