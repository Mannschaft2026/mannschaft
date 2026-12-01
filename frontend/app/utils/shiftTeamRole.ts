/**
 * シフトを参照・希望提出できる所属かどうかの判定（CMP-261125-2114）。
 *
 * `GET /me/teams` は user_roles と memberships の和集合で、「一覧に出る＝その機能を使える」ではない。
 * BE（ShiftScheduleService#checkTeamReadAccess など）は、membership が無い GUEST と
 * membership の role_kind が SUPPORTER の利用者を 403 にする。
 *
 * ただし `/me/teams` の role は、user_roles と membership のうち強い方を一つ返す（SYSTEM_ADMIN なら常に
 * SYSTEM_ADMIN）。そのため role だけでは BE の判定を再現できず、次の 3 ケースは FE で除外できない
 * （選んだあとで BE が 403 を返す。既知の残差）。
 *   - user_roles に ADMIN / DEPUTY_ADMIN があるが membership が無い人
 *   - user_roles が DEPUTY_ADMIN で、membership が SUPPORTER の人
 *   - SYSTEM_ADMIN で、そのチームの membership が SUPPORTER の人
 * FE の判定は BE より緩い方向にだけずれるので、本来出せるチームが消えることはない。
 * 根本の対処は BE 側（別の台帳行で扱う）。ここでは SUPPORTER / GUEST を除いて、
 * 確実に 403 になる導線だけを減らす。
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
