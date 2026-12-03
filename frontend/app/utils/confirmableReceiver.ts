/**
 * 確認通知の受信側（CMP-261002-1602）で共有する純関数と定数。
 *
 * - 受信者の確認画面の行き先は BE の `ConfirmableNotificationLinks.receiverPath(id)` と同じ形にする
 * - 要対応の区分アイコンは司令塔・お知らせウィジェット・チーム/組織パネルで同じ表を使う
 */

/** 要対応の区分（BE の item_type と同じ値）。 */
export type ActionRequiredKind = 'CIRCULATION' | 'SURVEY' | 'ATTENDANCE' | 'CONFIRMABLE'

/** 要対応の区分ごとのアイコン。確認通知はサイドバーの「確認通知」と同じ pi-verified。 */
export const ACTION_REQUIRED_KIND_ICON: Record<ActionRequiredKind, string> = {
  CIRCULATION: 'pi pi-clipboard',
  SURVEY: 'pi pi-file-edit',
  ATTENDANCE: 'pi pi-check-square',
  CONFIRMABLE: 'pi pi-verified',
}

/** 受信者本人の確認画面のパス。 */
export function confirmationDetailPath(id: string | number): string {
  return `/confirmations/${id}`
}

/** ルートの ID を正の安全な整数に読む。読めなければ null（API を呼ばずに「見つかりません」にする）。 */
export function parseConfirmationId(raw: unknown): number | null {
  if (typeof raw !== 'string' || !/^[1-9]\d*$/.test(raw)) return null
  const id = Number(raw)
  return Number.isSafeInteger(id) ? id : null
}

/** 確認ボタンを出すか。ACTIVE かつ本人が未確認のときだけ。 */
export function canConfirmNotification(detail: { status?: string; isConfirmed?: boolean }): boolean {
  return detail.status === 'ACTIVE' && detail.isConfirmed !== true
}

export type ConfirmableActionLink =
  | { kind: 'internal'; to: string }
  | { kind: 'external'; href: string }

/**
 * 送信者が付けた関連ページ（actionUrl）をリンクの形に直す。
 * アプリ内パスはアプリ内遷移、http(s) は外部リンク。それ以外（javascript:・プロトコル相対など）は出さない。
 */
export function resolveConfirmableActionLink(url: string | null | undefined): ConfirmableActionLink | null {
  const value = url?.trim()
  if (!value) return null
  if (value.startsWith('/')) {
    if (value.startsWith('//') || value.startsWith('/\\')) return null
    return { kind: 'internal', to: value }
  }
  if (/^https?:\/\/[^\s/?#]+/i.test(value)) return { kind: 'external', href: value }
  return null
}
