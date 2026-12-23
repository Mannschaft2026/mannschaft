import { execFileSync } from 'node:child_process'
import { rmSync } from 'node:fs'
import path from 'node:path'
import {
  RUN, apiAs, createActor, createTeam, joinAsMember, must, readAssets, sql,
  type Actor, type Scope,
} from './n1p1-world'

/**
 * CMP-261008-1253（シフト枠の版番号 Long 化＋割当済み chip の枠間ドラッグ移動。PR #5831）実機E2E の前提データ。
 * API を使うのは前提データの作成・後始末と、画面から届かない攻撃（権限の無い者の直打ち）の裏取りだけ。
 * 共有開発 DB には書かない: N1P1_MYSQL_DATABASE で複製 schema（mannschaft_e2e1253）を指す前提で実行する。
 *
 * チーム A: admin(ADMIN) / member(MEMBER・閲覧のみ) / m2・m3（割当対象の MEMBER）
 * チーム B（別テナント）: bAdmin(ADMIN)
 * シフト表 A（調整中）: 枠1 2/2 9-12 / 枠2 2/3 9-12 / 枠3 2/4 9-12（版を 2^31 超へ上げて受理を確かめる）。必要人数はどれも 2
 */
export const TAG = `R${RUN}`
export const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp2610081253-assets.json')

export interface World {
  admin: Actor
  member: Actor
  m2: Actor
  m3: Actor
  bAdmin: Actor
  teamA: Scope
  teamB: Scope
  scheduleA: number
  scheduleB: number
  slot1: number
  slot2: number
  slot3: number
  slotB: number
}

export const createdSchedules: Array<{ id: number; owner: Actor }> = []
export const createdPositions: Array<{ id: number; owner: Actor }> = []

/**
 * シフト表の作成・状態遷移 API は FEATURE_EXTENDED_SCOPE_ENABLED（既定 OFF）の機能ゲート下にある。
 * シフトボード画面そのものも同じフラグの閉鎖対象（OFF では「現在この機能は提供していません」）のため、
 * 複製 schema 上で実行の間だけ ON にし、後始末で元の値へ戻す。
 * フラグ値は Valkey にキャッシュされるため該当キーだけを消す（パターン削除はしない）。
 */
const EXT_FLAG = 'FEATURE_EXTENDED_SCOPE_ENABLED'
let extFlagOriginal: string | null = null
function setFlag(key: string, value: string): void {
  sql(`UPDATE feature_flags SET is_enabled=${value} WHERE flag_key='${key}';`)
  const db = process.env.N1P1_VALKEY_DB
  for (const k of [`mannschaft:cache:featureFlags:${key}`, 'mannschaft:cache:featureFlagsPublicList:SimpleKey []']) {
    const args = ['exec', 'mannschaft-valkey', 'valkey-cli', ...(db ? ['-n', db] : []), 'DEL', k]
    if (process.platform === 'win32') execFileSync('wsl.exe', ['-e', 'docker', ...args], { stdio: 'pipe', timeout: 60_000 })
    else execFileSync('docker', args, { stdio: 'pipe', timeout: 60_000 })
  }
}
export function restoreExtFlag(): void {
  if (extFlagOriginal !== null) setFlag(EXT_FLAG, extFlagOriginal)
}

export function assertCloneDb(): void {
  const db = process.env.N1P1_MYSQL_DATABASE
  if (!db || db === 'mannschaft') throw new Error('N1P1_MYSQL_DATABASE に複製 schema を指定すること（共有開発 DB へは書かない）')
}

export async function buildWorld(): Promise<World> {
  assertCloneDb()
  const admin = await createActor('c1253adm')
  const member = await createActor('c1253mem')
  const m2 = await createActor('c1253m2')
  const m3 = await createActor('c1253m3')
  const bAdmin = await createActor('c1253badm')
  const teamA = await createTeam(admin, `1253チームA${TAG}`, 'PUBLIC', LEDGER)
  const teamB = await createTeam(bAdmin, `1253チームB${TAG}`, 'PUBLIC', LEDGER)
  for (const u of [member, m2, m3]) await joinAsMember('teams', admin, teamA.slug, u)

  extFlagOriginal = sql(`SELECT is_enabled FROM feature_flags WHERE flag_key='${EXT_FLAG}';`)
  if (extFlagOriginal === '') throw new Error(`feature_flags に ${EXT_FLAG} が無い`)
  setFlag(EXT_FLAG, '1')
  const schA = await must(admin, 'POST', `/api/v1/shifts/schedules?teamId=${teamA.numericId}`, { title: `1253シフトA${TAG}`, startDate: '2027-02-01', endDate: '2027-02-07' })
  const schB = await must(bAdmin, 'POST', `/api/v1/shifts/schedules?teamId=${teamB.numericId}`, { title: `1253シフトB${TAG}`, startDate: '2027-02-01', endDate: '2027-02-07' })
  createdSchedules.push({ id: schA.data.id, owner: admin }, { id: schB.data.id, owner: bAdmin })
  const slot = async (owner: Actor, sch: number, pos: number | null, date: string) => (await must(owner, 'POST', `/api/v1/shifts/schedules/${sch}/slots`, {
    slotDate: date, startTime: '09:00:00', endTime: '12:00:00', positionId: pos, requiredCount: 2, note: null,
  })).data.id as number
  const slot1 = await slot(admin, schA.data.id, null, '2027-02-02')
  const slot2 = await slot(admin, schA.data.id, null, '2027-02-03')
  const slot3 = await slot(admin, schA.data.id, null, '2027-02-04')
  // ポジション API は FEATURE_EXTENDED_SCOPE_ENABLED（既定 OFF）の機能ゲート下にあるため、枠はポジションなしで作る
  const slotB = await slot(bAdmin, schB.data.id, null, '2027-02-02')
  for (const id of [schA.data.id, schB.data.id]) {
    const owner = id === schA.data.id ? admin : bAdmin
    await must(owner, 'POST', `/api/v1/shifts/schedules/${id}/transition?status=COLLECTING`)
    await must(owner, 'POST', `/api/v1/shifts/schedules/${id}/transition?status=ADJUSTING`)
  }
  // 前提: m2 を枠1 に割り当てておく（移動の元になる割当済み chip）
  await must(admin, 'PATCH', `/api/v1/shifts/slots/${slot1}/assignments`, { addUserIds: [m2.id], slotVersion: await versionOf(admin, schA.data.id, slot1) })
  return { admin, member, m2, m3, bAdmin, teamA, teamB, scheduleA: schA.data.id, scheduleB: schB.data.id, slot1, slot2, slot3, slotB }
}

export async function slotsOf(actor: Actor, scheduleId: number): Promise<Array<{ id: number; version: number; assignedUserIds: number[] }>> {
  return (await must(actor, 'GET', `/api/v1/shifts/schedules/${scheduleId}/slots`)).data
}

export async function versionOf(actor: Actor, scheduleId: number, slotId: number): Promise<number> {
  const hit = (await slotsOf(actor, scheduleId)).find((s) => s.id === slotId)
  if (!hit) throw new Error(`slot ${slotId} が見つからない`)
  return hit.version
}

/** 作成物の後始末と残件確認。失敗は文字列で返す（握りつぶさない）。 */
export async function teardownWorld(): Promise<{ failures: string[]; teams: number; schedules: number; extFlag: string }> {
  const failures: string[] = []
  // シフト表の削除も同じゲート下なので、後始末の間だけ ON にする
  if (extFlagOriginal !== null) setFlag(EXT_FLAG, '1')
  for (const s of [...createdSchedules].reverse()) {
    const r = await apiAs(s.owner, 'DELETE', `/api/v1/shifts/schedules/${s.id}`)
    if (![200, 204, 404].includes(r.status)) failures.push(`schedule ${s.id} -> ${r.status}`)
  }
  for (const p of [...createdPositions].reverse()) {
    const r = await apiAs(p.owner, 'DELETE', `/api/v1/shifts/positions/${p.id}`)
    if (![200, 204, 404].includes(r.status)) failures.push(`position ${p.id} -> ${r.status}`)
  }
  for (const record of [...readAssets(LEDGER)].reverse()) {
    const r = await apiAs(record.owner, 'DELETE', record.path)
    if (![200, 204, 404].includes(r.status)) failures.push(`${record.label} -> ${r.status}`)
  }
  restoreExtFlag()
  rmSync(LEDGER, { force: true })
  const teams = Number(sql(`SELECT COUNT(*) FROM teams WHERE deleted_at IS NULL AND name LIKE '%${TAG}%';`))
  const schedules = Number(sql(`SELECT COUNT(*) FROM shift_schedules WHERE deleted_at IS NULL AND title LIKE '%${TAG}%';`))
  const extFlag = sql(`SELECT is_enabled FROM feature_flags WHERE flag_key='${EXT_FLAG}';`)
  return { failures, teams, schedules, extFlag }
}
