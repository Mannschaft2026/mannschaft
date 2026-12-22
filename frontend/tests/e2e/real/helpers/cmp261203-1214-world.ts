import { execFileSync } from 'node:child_process'
import { rmSync } from 'node:fs'
import path from 'node:path'
import {
  RUN, ROLE_ID, apiAs, createActor, createTeam, joinAsMember, must, readAssets, sql,
  type Actor, type Scope,
} from './n1p1-world'

/**
 * 公開後の再割当（割当の追加・枠の付け替え・外した人を戻す）で、個人 ToDo がその場で作られ・取り消され・開き直り、
 * 本人へ通知が届くことを確かめる実機E2E の前提データ。API を使うのは前提データの作成・後始末だけ。
 * 確認対象の操作（ボードでの追加・外す）は spec 側で必ず画面から行う。
 *
 * チーム A: admin(ADMIN) / depMng(DEPUTY_ADMIN・MANAGE_SHIFTS 付与。再割当を行う) / depNo(DEPUTY_ADMIN・MANAGE_SHIFTS 無し)
 *          / memberB(MEMBER・公開時から枠 A の担当) / memberC(MEMBER・公開後に新しく追加される人)
 * チーム B（別テナント）: bAdmin(ADMIN)
 *
 * シフト表 s（PUBLISHED）: 枠 A（今日+10 日 09:00-12:00・必要 2・memberB）/ 枠 B（同日 13:00-16:00・必要 2・空き）
 *   / 終わった枠 E（昨日 09:00-12:00・必要 2・空き）。
 * 終わった枠は画面からも API からも作れない（未来日しか作れない）ため、テスト専用に作った枠の行だけを SQL で昨日へずらし、
 * 表の期間の始まりも昨日へずらす（タイトルに TAG を含む表の行だけを対象にする）。
 */
export const TAG = `Q${RUN}`
export const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp261203-1214-assets.json')

export function jstDate(offsetDays: number): string {
  return new Date(Date.now() + 9 * 3600_000 + offsetDays * 86_400_000).toISOString().slice(0, 10)
}

export interface World {
  admin: Actor
  depMng: Actor
  depNo: Actor
  memberB: Actor
  memberC: Actor
  bAdmin: Actor
  teamA: Scope
  teamB: Scope
  s: { id: number; title: string }
  slotA: number
  slotB: number
  slotEnded: number
  sB: { id: number; title: string }
}

/**
 * シフト（F03.5）の API・画面は先行リリースの範囲外で、閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED（既定 OFF）で閉じている。
 * 検証用 DB でだけ実行中に ON にし、後始末で元の値へ戻す（cmp261203-1211-world.ts と同じ手順）。
 * フラグ値は Valkey にキャッシュされるため該当キーだけを消す（パターン削除はしない）。
 */
const SCOPE_FLAG = 'FEATURE_EXTENDED_SCOPE_ENABLED'
let scopeFlagOriginal: string | null = null
function setScopeFlag(value: string): void {
  sql(`UPDATE feature_flags SET is_enabled=${value} WHERE flag_key='${SCOPE_FLAG}';`)
  const db = process.env.N1P1_VALKEY_DB
  for (const key of [`mannschaft:cache:featureFlags:${SCOPE_FLAG}`, 'mannschaft:cache:featureFlagsPublicList:SimpleKey []']) {
    execFileSync('docker', ['exec', process.env.N1P1_VALKEY_CONTAINER || 'mannschaft-valkey', 'valkey-cli', ...(db ? ['-n', db] : []), 'DEL', key], { stdio: 'pipe', timeout: 60_000 })
  }
}

const createdSchedules: Array<{ id: number; owner: Actor }> = []

async function createSlot(admin: Actor, scheduleId: number, positionId: number | null, date: string, start: string, end: string, userIds: number[]): Promise<number> {
  const slot = await must(admin, 'POST', `/api/v1/shifts/schedules/${scheduleId}/slots`, {
    slotDate: date, startTime: start, endTime: end, positionId, requiredCount: 2, note: null,
  })
  const slotId = slot.data.id as number
  if (userIds.length > 0) {
    await must(admin, 'PATCH', `/api/v1/shifts/slots/${slotId}/assignments`, { addUserIds: userIds, slotVersion: slot.data.version })
  }
  return slotId
}

export async function buildWorld(): Promise<World> {
  scopeFlagOriginal = sql(`SELECT is_enabled FROM feature_flags WHERE flag_key='${SCOPE_FLAG}';`)
  if (scopeFlagOriginal === '') throw new Error(`feature_flags に ${SCOPE_FLAG} が無い`)
  setScopeFlag('1')
  const admin = await createActor('c1214adm')
  const depMng = await createActor('c1214dmg')
  const depNo = await createActor('c1214dno')
  const memberB = await createActor('c1214memb')
  const memberC = await createActor('c1214memc')
  const bAdmin = await createActor('c1214badm')
  const teamA = await createTeam(admin, `1214チームA${TAG}`, 'PUBLIC', LEDGER)
  const teamB = await createTeam(bAdmin, `1214チームB${TAG}`, 'PUBLIC', LEDGER)
  for (const u of [depMng, depNo, memberB, memberC]) await joinAsMember('teams', admin, teamA.slug, u)
  for (const u of [depMng, depNo]) {
    await must(admin, 'PATCH', `/api/v1/teams/${teamA.slug}/members/${u.id}/role`, { roleId: ROLE_ID.DEPUTY_ADMIN })
  }
  // MANAGE_SHIFTS 付き権限グループは depMng だけに付ける
  const catalog = await must(admin, 'GET', `/api/v1/permissions?scopeType=TEAM&scopeId=${teamA.numericId}`)
  const permissionId = (catalog.data as Array<{ id: number; name: string }>).find((p) => p.name === 'MANAGE_SHIFTS')?.id
  if (!permissionId) throw new Error('権限カタログに MANAGE_SHIFTS が無い')
  const group = await must(admin, 'POST', `/api/v1/teams/${teamA.slug}/permission-groups`, {
    name: `シフト管理${TAG}`, targetRole: 'DEPUTY_ADMIN', permissionIds: [permissionId],
  })
  await must(admin, 'PUT', `/api/v1/teams/${teamA.slug}/members/${depMng.id}/permission-groups`, { groupIds: [group.data.id] })

  // ポジション（シフト予算と同じく先行リリースの範囲外で閉鎖キーの内側）は使わず、枠に必要人数を直接持たせる
  const positionId = null

  const title = `1214再割当${TAG}`
  const r = await must(admin, 'POST', `/api/v1/shifts/schedules?teamId=${teamA.numericId}`, { title, startDate: jstDate(5), endDate: jstDate(12) })
  const id = r.data.id as number
  createdSchedules.push({ id, owner: admin })
  const day = jstDate(10)
  const slotA = await createSlot(admin, id, positionId, day, '09:00:00', '12:00:00', [memberB.id])
  const slotB = await createSlot(admin, id, positionId, day, '13:00:00', '16:00:00', [])
  const slotEnded = await createSlot(admin, id, positionId, jstDate(6), '09:00:00', '12:00:00', [])
  // 終わった枠（テスト専用の行だけを昨日へずらす）
  sql(`UPDATE shift_slots SET slot_date='${jstDate(-1)}' WHERE id=${slotEnded} AND schedule_id=${id};`)
  sql(`UPDATE shift_schedules SET start_date='${jstDate(-1)}' WHERE id=${id} AND title='${title}';`)
  await must(admin, 'POST', `/api/v1/shifts/schedules/${id}/transition?status=COLLECTING`)
  await must(admin, 'POST', `/api/v1/shifts/schedules/${id}/transition?status=ADJUSTING`)
  await must(admin, 'POST', `/api/v1/shifts/schedules/${id}/transition?status=PUBLISHED`)

  const sbTitle = `1214他チーム${TAG}`
  const sb = await must(bAdmin, 'POST', `/api/v1/shifts/schedules?teamId=${teamB.numericId}`, { title: sbTitle, startDate: jstDate(5), endDate: jstDate(12) })
  createdSchedules.push({ id: sb.data.id, owner: bAdmin })

  return {
    admin, depMng, depNo, memberB, memberC, bAdmin, teamA, teamB,
    s: { id, title }, slotA, slotB, slotEnded, sB: { id: sb.data.id, title: sbTitle },
  }
}

/** 枠×利用者の個人 ToDo（id・状態・取消理由）。 */
export function todoOf(slotId: number, userId: number): { id: number; status: string; cancelReason: string } | null {
  const row = sql(`SELECT id, status, IFNULL(cancel_reason,'NULL') FROM todos WHERE linked_shift_slot_id=${slotId} AND scope_type='PERSONAL' AND scope_id=${userId} AND deleted_at IS NULL;`)
  if (!row) return null
  const [id, status, cancelReason] = row.split('\t')
  return { id: Number(id), status: status!, cancelReason: cancelReason! }
}

export function notificationCount(userId: number, type: 'SHIFT_ASSIGNED' | 'SHIFT_UNASSIGNED'): number {
  return Number(sql(`SELECT COUNT(*) FROM notifications WHERE user_id=${userId} AND notification_type='${type}';`))
}

export async function teardownWorld(): Promise<{ failures: string[]; teams: number; schedules: number; scopeFlag: string }> {
  const failures: string[] = []
  for (const s of [...createdSchedules].reverse()) {
    const r = await apiAs(s.owner, 'DELETE', `/api/v1/shifts/schedules/${s.id}`)
    if (![200, 204, 404].includes(r.status)) failures.push(`schedule ${s.id} -> ${r.status} ${JSON.stringify(r.body)}`)
  }
  for (const record of [...readAssets(LEDGER)].reverse()) {
    const r = await apiAs(record.owner, 'DELETE', record.path)
    if (![200, 204, 404].includes(r.status)) failures.push(`${record.label} -> ${r.status} ${JSON.stringify(r.body)}`)
  }
  rmSync(LEDGER, { force: true })
  if (scopeFlagOriginal !== null) setScopeFlag(scopeFlagOriginal)
  const scopeFlag = sql(`SELECT is_enabled FROM feature_flags WHERE flag_key='${SCOPE_FLAG}';`)
  const teams = Number(sql(`SELECT COUNT(*) FROM teams WHERE deleted_at IS NULL AND name LIKE '%${TAG}%';`))
  const schedules = Number(sql(`SELECT COUNT(*) FROM shift_schedules WHERE deleted_at IS NULL AND title LIKE '%${TAG}%';`))
  return { failures, teams, schedules, scopeFlag: scopeFlagOriginal === null || scopeFlag === scopeFlagOriginal ? 'restored' : `changed(${scopeFlag})` }
}
