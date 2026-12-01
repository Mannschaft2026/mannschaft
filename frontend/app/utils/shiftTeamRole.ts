/**
 * シフトを参照・希望提出できる所属かどうかの判定（CMP-261125-2114）。
 *
 * `GET /me/teams` は user_roles と memberships の和集合で、「一覧に出る＝その機能を使える」ではない。
 * BE（ShiftScheduleService#checkTeamReadAccess など）は、membership が無い GUEST と
 * membership の role_kind が SUPPORTER の利用者を 403 にする。よって SUPPORTER / GUEST を除いた集合が
 * BE の許可境界と一致する。選択肢に出して選ぶと 403 になる導線を作らないために、画面側でこの集合へ絞る。
 */
export const SHIFT_UNREADABLE_ROLES: readonly string[] = ['SUPPORTER', 'GUEST']

/** シフトを参照できる所属ロールか。 */
export function isShiftReadableRole(role: string): boolean {
  return !SHIFT_UNREADABLE_ROLES.includes(role)
}

/** 自分のチーム一覧から、シフトを参照・希望提出できるチームだけを返す。 */
export function filterShiftReadableTeams<T extends { role: string }>(teams: readonly T[]): T[] {
  return teams.filter((team) => isShiftReadableRole(team.role))
}
