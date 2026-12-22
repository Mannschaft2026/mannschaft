/** 領収書の管理権限（BE の ReceiptManageAccessGuard.RECEIPT_MANAGE。V292 で登録）。 */
export const RECEIPT_MANAGE_PERMISSION = 'RECEIPT_MANAGE'

export interface ReceiptManageInput {
  /** 対象スコープの ADMIN 割当があるか（SYSTEM_ADMIN は含まない）。 */
  isScopeAdmin: boolean
  /** /me/permissions の roleName（未取得・取得失敗は null）。 */
  roleName: string | null
  /** /me/permissions の permissions（ロール既定＋権限グループ）。 */
  permissions: readonly string[]
}

/**
 * 領収書を管理できるか（CMP-261208-1107。BE の ReceiptManageAccessGuard と同じ判定）。
 *
 * 領収書の管理経路はスコープの ADMIN、または RECEIPT_MANAGE を委譲された DEPUTY_ADMIN だけ。
 * MEMBER に RECEIPT_MANAGE が付いていても BE は 403 にする（権限グループの権限は DEPUTY_ADMIN のときだけ効く）ので
 * permissions だけで判定しない。SYSTEM_ADMIN もスコープの管理者でなければ扱えない。
 * ここで行うのは「BE が必ず弾く画面・導線を出さない」ことだけで、認可の代替ではない。
 */
export function resolveReceiptManage(input: ReceiptManageInput): boolean {
  return input.isScopeAdmin
    || (input.roleName === 'DEPUTY_ADMIN' && input.permissions.includes(RECEIPT_MANAGE_PERMISSION))
}
