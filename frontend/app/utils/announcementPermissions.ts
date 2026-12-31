/**
 * F02.6 お知らせの×（解除）・ピンの出し分け（CMP-261224-0722）。BE（AnnouncementManageAuthority と
 * deleteAnnouncement の判定）に合わせる。
 */

/**
 * お知らせを管理できるか: スコープの ADMIN、または MANAGE_CONTENT を持つ DEPUTY_ADMIN。
 * MEMBER に MANAGE_CONTENT を付けても管理できない。権限の読込前・読込失敗時は引数がすべて偽・null になり false。
 * ピン留めはこの判定のみで出し分ける。
 */
export function canManageAnnouncements(access: {
  isScopeAdmin: boolean
  roleName: string | null
  hasManageContent: boolean
}): boolean {
  return access.isScopeAdmin || (access.roleName === 'DEPUTY_ADMIN' && access.hasManageContent)
}

/**
 * お知らせの解除(×)可否: 管理できる、または閲覧者がお知らせの登録者本人。
 * 本人判定は、ダッシュボード応答の `mine`（作者 ID は返さない）を優先し、無ければ作者 ID と閲覧者 ID の一致で見る。
 */
export function canUnflagAnnouncement(
  item: { mine?: boolean; author: { id: number } | null },
  canManage: boolean,
  userId: number | null | undefined,
): boolean {
  if (canManage) return true
  return item.mine ?? (userId != null && item.author?.id === userId)
}
