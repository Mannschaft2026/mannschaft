/**
 * 行ごとの印（`isMine` / `canEdit` / `canDelete`）の読み方（CMP-261222-2300）。
 *
 * 印はサーバーが返す面（第1弾: チーム・組織のタイムライン・掲示板・チャット、予定コメント、アンケート）
 * では印を正とする。村・大会・個人・DM など印を返さない面では `undefined` になるので、
 * そのときだけ従来の判定（`legacy`）に戻す。
 */
export function ownershipFlag(flag: boolean | null | undefined, legacy: () => boolean): boolean {
  return flag ?? legacy()
}
