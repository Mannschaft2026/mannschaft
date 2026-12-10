import { execFileSync } from 'node:child_process'
import { rmSync } from 'node:fs'
import path from 'node:path'
import {
  RUN, ROLE_ID, apiAs, createActor, createTeam, joinAsMember, must, readAssets, sql,
  type Actor, type Scope,
} from './n1p1-world'

/**
 * シフト詳細画面の確定公開・アーカイブの確認ダイアログ（定員割れの警告を含む）と、チーム一覧側の確認との整合を確かめる
 * 実機E2E の前提データ。API を使うのは前提データの作成・後始末だけ。確認対象の操作は spec 側で必ず画面から行う。
 *
 * チーム A: admin(ADMIN) / depNo(DEPUTY_ADMIN・MANAGE_SHIFTS 無し) / member(MEMBER・各枠の担当者)
 * チーム B（別テナント）: bAdmin(ADMIN)
 *
 * シフト表（すべて ADJUSTING。公開は spec が画面から行う）:
 *  - sShort: 枠 1 つ（必要 2 人・担当 1 人）＝定員割れ 1 件。詳細画面から公開・アーカイブする
 *  - sFull : 枠 1 つ（必要 1 人・担当 1 人）＝定員割れなし。詳細・一覧の両方で確認だけ開いてキャンセルする
 *  - sList : 枠 1 つ（必要 2 人・担当 1 人）＝定員割れ 1 件。一覧から公開する
 * 枠の日付は表ごとに変える（同じ担当者の時間の重なりを作らない）。
 */
export const TAG = `P${RUN}`
export const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp261203-1212-assets.json')

/** JST の暦日（yyyy-MM-dd）を基準日からずらして返す。 */
export function jstDate(offsetDays: number): string {
  return new Date(Date.now() + 9 * 3600_000 + offsetDays * 86_400_000).toISOString().slice(0, 10)
}

export interface Sched { id: number; slotId: number; title: string }

export interface World {
  admin: Actor
  depNo: Actor
  member: Actor
  bAdmin: Actor
  teamA: Scope
  teamB: Scope
  sShort: Sched
  sFull: Sched
  sList: Sched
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

async function adjustingWithSlot(admin: Actor, team: Scope, title: string, positionId: number | null, date: string, required: number, assignees: number[]): Promise<Sched> {
  const r = await must(admin, 'POST', `/api/v1/shifts/schedules?teamId=${team.numericId}`, { title, startDate: jstDate(5), endDate: jstDate(12) })
  const id = r.data.id as number
  createdSchedules.push({ id, owner: admin })
  const slot = await must(admin, 'POST', `/api/v1/shifts/schedules/${id}/slots`, {
    slotDate: date, startTime: '09:00:00', endTime: '12:00:00', positionId, requiredCount: required, note: null,
  })
  const slotId = slot.data.id as number
  await must(admin, 'PATCH', `/api/v1/shifts/slots/${slotId}/assignments`, { addUserIds: assignees, slotVersion: slot.data.version })
  await must(admin, 'POST', `/api/v1/shifts/schedules/${id}/transition?status=COLLECTING`)
  await must(admin, 'POST', `/api/v1/shifts/schedules/${id}/transition?status=ADJUSTING`)
  return { id, slotId, title }
}

export async function buildWorld(): Promise<World> {
  scopeFlagOriginal = sql(`SELECT is_enabled FROM feature_flags WHERE flag_key='${SCOPE_FLAG}';`)
  if (scopeFlagOriginal === '') throw new Error(`feature_flags に ${SCOPE_FLAG} が無い`)
  setScopeFlag('1')
  const admin = await createActor('c1212adm')
  const depNo = await createActor('c1212dno')
  const member = await createActor('c1212mem')
  const bAdmin = await createActor('c1212badm')
  const teamA = await createTeam(admin, `1212チームA${TAG}`, 'PUBLIC', LEDGER)
  const teamB = await createTeam(bAdmin, `1212チームB${TAG}`, 'PUBLIC', LEDGER)
  for (const u of [depNo, member]) await joinAsMember('teams', admin, teamA.slug, u)
  // 副管理者に昇格させるが、MANAGE_SHIFTS を含む権限グループは付けない（権限なしの副管理者）
  await must(admin, 'PATCH', `/api/v1/teams/${teamA.slug}/members/${depNo.id}/role`, { roleId: ROLE_ID.DEPUTY_ADMIN })

  // ポジション（シフト予算と同じく先行リリースの範囲外で閉鎖キーの内側）は使わず、枠に必要人数を直接持たせる
  const positionId = null

  const sShort = await adjustingWithSlot(admin, teamA, `1212定員割れ${TAG}`, positionId, jstDate(6), 2, [member.id])
  const sFull = await adjustingWithSlot(admin, teamA, `1212充足${TAG}`, positionId, jstDate(7), 1, [member.id])
  const sList = await adjustingWithSlot(admin, teamA, `1212一覧公開${TAG}`, positionId, jstDate(8), 2, [member.id])

  const sbTitle = `1212他チーム${TAG}`
  const sb = await must(bAdmin, 'POST', `/api/v1/shifts/schedules?teamId=${teamB.numericId}`, { title: sbTitle, startDate: jstDate(5), endDate: jstDate(12) })
  createdSchedules.push({ id: sb.data.id, owner: bAdmin })

  return { admin, depNo, member, bAdmin, teamA, teamB, sShort, sFull, sList, sB: { id: sb.data.id, title: sbTitle } }
}

export function statusOf(scheduleId: number): string {
  return sql(`SELECT status FROM shift_schedules WHERE id=${scheduleId};`)
}

/** 枠×利用者の個人 ToDo の状態（無ければ NONE）。 */
export function todoStatusOf(slotId: number, userId: number): string {
  return sql(`SELECT status FROM todos WHERE linked_shift_slot_id=${slotId} AND scope_type='PERSONAL' AND scope_id=${userId} AND deleted_at IS NULL;`) || 'NONE'
}

/** 作成物の後始末と残件確認。失敗は文字列で返す（握りつぶさない）。 */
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
