import type { CareLinkResponse } from '~/types/careLink'

/** 子ども別学校出欠の一覧と詳細で使う、有効な児童ケアリンク。 */
export function guardianSchoolChildren(recipients: readonly CareLinkResponse[]): Map<number, CareLinkResponse> {
  const children = new Map<number, CareLinkResponse>()
  for (const recipient of recipients) {
    if (recipient.status === 'ACTIVE' && recipient.careCategory === 'MINOR') {
      children.set(recipient.careRecipientUserId, recipient)
    }
  }
  return children
}
