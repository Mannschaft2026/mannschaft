/**
 * 予定詳細パネル（EventDetailPanel）のボタンを、用途ごとに BE の認可と同じ条件で出し分けるための判定。
 *
 * BE の正（CMP-261230-0440 AC-6）:
 * - 編集（PATCH）: スコープの ADMIN/DEPUTY_ADMIN、または MEMBER かつ MANAGE_SCHEDULES
 *   （ScheduleService#checkManagementScopeAccess）
 * - 削除（DELETE）: 編集の条件を満たし、さらに MEMBER は本人が作成した予定か DELETE_OTHERS_CONTENT を持つこと
 *   （ScheduleService#checkMemberScheduleDeleteAccess）
 * - コメント欄の受付の開閉: スコープの ADMIN、または予定の作成者だけ。DEPUTY_ADMIN は不可
 *   （ScheduleCommentAccessGuard#isModerator。SYSTEM_ADMIN の素通しは FE では足さない）
 *
 * 権限の取得中・取得失敗（resolved=false）はどのボタンも出さない（安全側）。
 * 作成者が分からない（createdById が null/undefined）ときは「本人作成」とは扱わない。
 */
export interface ScheduleDetailAccessInput {
  /** 個人予定か。個人予定は本人のものなので全部の操作ができる。 */
  isPersonal: boolean
  /** 予定のスコープについて、自分の権限を取得し終えて成功しているか。 */
  resolved: boolean
  /** そのスコープでの自分の実効ロール（/me/permissions の roleName）。 */
  roleName: string | null
  /** そのスコープでの自分の権限（/me/permissions の permissions）。 */
  permissions: readonly string[]
  /** 予定の作成者のユーザー ID（詳細 GET の createdBy）。分からなければ null。 */
  createdById?: number | null
  /** ログイン中の自分のユーザー ID。 */
  currentUserId?: number | null
}

export interface ScheduleDetailAccess {
  /** 管理者向けの補助表示（予約タスク・代理出席件数・組織出欠の内訳）を出せるか（ADMIN/DEPUTY_ADMIN）。 */
  canAdminister: boolean
  /** 編集ボタン。 */
  canEdit: boolean
  /** 削除ボタン。 */
  canDelete: boolean
  /** コメント欄の受付の開閉ボタン。 */
  canManageCommentSettings: boolean
}

const NONE: ScheduleDetailAccess = Object.freeze({
  canAdminister: false,
  canEdit: false,
  canDelete: false,
  canManageCommentSettings: false,
})

const ALL: ScheduleDetailAccess = Object.freeze({
  canAdminister: true,
  canEdit: true,
  canDelete: true,
  canManageCommentSettings: true,
})

export function resolveScheduleDetailAccess(input: ScheduleDetailAccessInput): ScheduleDetailAccess {
  if (input.isPersonal) return ALL
  if (!input.resolved) return NONE

  const isAdmin = input.roleName === 'ADMIN'
  const isAdminOrDeputy = isAdmin || input.roleName === 'DEPUTY_ADMIN'
  const isMember = input.roleName === 'MEMBER'
  const has = (permission: string) => input.permissions.includes(permission)
  const isCreator = input.createdById != null
    && input.currentUserId != null
    && input.createdById === input.currentUserId

  const canEdit = isAdminOrDeputy || (isMember && has('MANAGE_SCHEDULES'))
  const canDelete = canEdit && (isAdminOrDeputy || isCreator || has('DELETE_OTHERS_CONTENT'))

  return {
    canAdminister: isAdminOrDeputy,
    canEdit,
    canDelete,
    canManageCommentSettings: isAdmin || isCreator,
  }
}
