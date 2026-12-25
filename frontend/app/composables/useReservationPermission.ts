/**
 * 予約機能の管理操作の出し分け判定を 1 か所にまとめる（CMP-261225-0240）。
 *
 * <h2>BE の確定仕様（ReservationManageAccessGate）</h2>
 * <ul>
 *   <li><b>管理操作</b>（ライン・メニュー・枠・週間スケジュール・営業時間・詳細設定・チームの予約一覧と承認/キャンセル・
 *       緊急休業・キャンセル待ちの管理）は、在籍中のチーム ADMIN、または MANAGE_RESERVATIONS 権限を持つ在籍中の
 *       DEPUTY_ADMIN だけに許す。権限を持つ DEPUTY_ADMIN は ADMIN とまったく同じ操作ができる。
 *       DEPUTY_ADMIN だというだけでは許さない。MEMBER は権限を持っていても許さない。SYSTEM_ADMIN も特別扱いしない。</li>
 *   <li><b>呼び方</b>（resourceNameType / resourceNameCustom）だけは、権限のない DEPUTY_ADMIN も変えられる。</li>
 * </ul>
 *
 * <p>BE は在籍（チームに MEMBER 種別で在籍する有効な人か）も条件にするが、ロールと権限だけでは在籍を判定できない。
 * そのため /me/permissions が門と同じ値 {@code canManageReservations} を返したときはそれを優先し、
 * 返さない旧 BE のときだけロールと権限の式で代用する（先例: useRoleAccess#canCreateVoteSession）。</p>
 *
 * <p>ここで行うのは「BE が必ず弾く操作を画面に出さない」ことだけで、認可の代替ではない（BE のガードは外さない）。
 * 権限の取得に失敗したときは権限なしに倒れる（見せて 403 で弾かれるより安全側）が、失敗は呼び出し元へ返す。</p>
 */

import { computed, toValue, type MaybeRefOrGetter } from 'vue'

/** BE の ReservationManageAccessGate#MANAGE_RESERVATIONS と同一。 */
export const MANAGE_RESERVATIONS_PERMISSION = 'MANAGE_RESERVATIONS'

export interface ReservationPermissionInput {
  /** useRoleAccess の roleName（未取得・取得失敗は null）。 */
  roleName: string | null
  /** 対象チームの ADMIN 割当があるか（SYSTEM_ADMIN は含まない）。 */
  isScopeAdmin: boolean
  /** /me/permissions の permissions（ロール既定＋権限グループ）。 */
  permissions: readonly string[]
  /** 直近の権限取得が失敗したか。 */
  roleLoadFailed: boolean
  /** /me/permissions の canManageReservations（BE の門と同じ値）。旧 BE・未取得は null / 省略。 */
  canManageReservationsFromApi?: boolean | null
}

export interface ReservationPermissionResult {
  /** 予約の管理操作（管理タブ・チームの予約一覧・緊急休業・ライン/メニュー/枠の編集）を出してよいか。 */
  canManageReservation: boolean
  /** MANAGE_RESERVATIONS を持たない副管理者か（呼び方の設定と、操作できない理由の案内を出す対象）。 */
  isDeputyWithoutManage: boolean
}

/** 判定の純関数（真理値表の単体テスト対象）。 */
export function resolveReservationPermission(input: ReservationPermissionInput): ReservationPermissionResult {
  // 取得に失敗した材料では判定しない（権限なしに倒す）。
  if (input.roleLoadFailed) return { canManageReservation: false, isDeputyWithoutManage: false }
  const isDeputy = input.roleName === 'DEPUTY_ADMIN'
  // BE は MEMBER に MANAGE_RESERVATIONS が付いていても 403 にする。権限グループ経由の付与は
  // DEPUTY_ADMIN のときだけ有効なので、ロールを見ずに permissions だけで判定しない。
  // BE の門の値（在籍を含む）があれば優先する。在籍を失ってロールだけ残った ADMIN は false になる（Q3）。
  const canManageReservation = typeof input.canManageReservationsFromApi === 'boolean'
    ? input.canManageReservationsFromApi
    : input.isScopeAdmin || (isDeputy && input.permissions.includes(MANAGE_RESERVATIONS_PERMISSION))
  return {
    canManageReservation,
    isDeputyWithoutManage: !canManageReservation && isDeputy,
  }
}

/**
 * チームの予約の管理権限を判定する composable。
 * 権限の取得は呼び出し元が loadPermissions() で行う（各部品の onMounted で取得してきた従来の流れに合わせる）。
 *
 * @param teamId 対象チームの ID または slug（useRoleAccess にそのまま渡す）
 */
export function useReservationPermission(teamId: MaybeRefOrGetter<string | null | undefined>) {
  const idRef = computed(() => toValue(teamId) ?? '')
  const access = useRoleAccess('team', idRef)

  const resolved = computed(() => resolveReservationPermission({
    roleName: access.roleName.value,
    isScopeAdmin: access.isScopeAdmin.value,
    permissions: access.permissions.value,
    roleLoadFailed: access.roleLoadFailed.value,
    canManageReservationsFromApi: access.canManageReservationsFromApi.value,
  }))

  return {
    canManageReservation: computed(() => resolved.value.canManageReservation),
    isDeputyWithoutManage: computed(() => resolved.value.isDeputyWithoutManage),
    /** 会員として予約できるか。ADMIN / DEPUTY_ADMIN / MEMBER。 */
    isMember: access.isMember,
    roleName: access.roleName,
    permissions: access.permissions,
    roleResolved: access.roleResolved,
    roleLoadFailed: access.roleLoadFailed,
    /** 権限を取得する。成否をそのまま返す（取得失敗を「権限なし」と区別するため）。 */
    loadPermissions: access.loadPermissions,
  }
}
