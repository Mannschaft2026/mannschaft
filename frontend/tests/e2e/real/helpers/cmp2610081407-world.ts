import { execFileSync } from 'node:child_process'
import { rmSync } from 'node:fs'
import path from 'node:path'
import {
  RUN, apiAs, createActor, createTeam, joinAsMember, must, readAssets, sql,
  type Actor, type Scope,
} from './n1p1-world'

/**
 * CMP-261008-1407（シフト4表の version 列 BIGINT 化＋変更依頼審査 API の version を Long 化。PR #5835）実機E2E の前提データ。
 * API を使うのは前提データの作成・後始末と、画面から届かない攻撃（権限の無い者・他テナントの直打ち）の裏取りだけ。
 * 共有開発 DB には書かない: N1P1_MYSQL_DATABASE で複製 schema（mannschaft_e2e1407）を指す前提で実行する。
 *
 * チーム A: admin(ADMIN) / member(MEMBER・依頼者) / m2(MEMBER・交代の相手)
 * チーム B（別テナント）: bAdmin(ADMIN) / bMember(MEMBER)
 * シフト表 A（調整中）: 枠 a1。変更依頼の作成・審査に使う
 * シフト表 P（公開済み）: 枠 p1 に member を割当。交代依頼に使う
 * シフト表 B（調整中・チーム B）: 枠 b1。bMember の変更依頼（他テナントの依頼）
 */
export const TAG = `R${RUN}`
export const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp2610081407-assets.json')

export interface World {
  admin: Actor
  member: Actor
  m2: Actor
  bAdmin: Actor
  bMember: Actor
  teamA: Scope
  teamB: Scope
  scheduleA: number
  scheduleP: number
  scheduleB: number
  slotA1: number
  slotA2: number
  slotP1: number
  slotB1: number
}

export const createdSchedules: Array<{ id: number; owner: Actor }> = []

const FLAGS = ['FEATURE_EXTENDED_SCOPE_ENABLED', 'FEATURE_SHIFT_AUTO_ASSIGN_ENABLED']
const flagOriginal = new Map<string, string>()
function setFlag(key: string, value: string): void {
  sql(`UPDATE feature_flags SET is_enabled=${value} WHERE flag_key='${key}';`)
  const db = process.env.N1P1_VALKEY_DB
  for (const k of [`mannschaft:cache:featureFlags:${key}`, 'mannschaft:cache:featureFlagsPublicList:SimpleKey []']) {
    const args = ['exec', 'mannschaft-valkey', 'valkey-cli', ...(db ? ['-n', db] : []), 'DEL', k]
    if (process.platform === 'win32') execFileSync('wsl.exe', ['-e', 'docker', ...args], { stdio: 'pipe', timeout: 60_000 })
    else execFileSync('docker', args, { stdio: 'pipe', timeout: 60_000 })
  }
}
export function restoreFlags(): void {
  for (const [k, v] of flagOriginal) setFlag(k, v)
}

export function assertCloneDb(): void {
  const db = process.env.N1P1_MYSQL_DATABASE
  if (!db || db === 'mannschaft') throw new Error('N1P1_MYSQL_DATABASE に複製 schema を指定すること（共有開発 DB へは書かない）')
}

async function makeSchedule(owner: Actor, teamId: number, title: string, dates: string[]): Promise<{ id: number; slots: number[] }> {
  const sch = await must(owner, 'POST', `/api/v1/shifts/schedules?teamId=${teamId}`, { title, startDate: '2027-03-01', endDate: '2027-03-07' })
  createdSchedules.push({ id: sch.data.id, owner })
  const slots: number[] = []
  for (const d of dates) {
    slots.push((await must(owner, 'POST', `/api/v1/shifts/schedules/${sch.data.id}/slots`, {
      slotDate: d, startTime: '09:00:00', endTime: '12:00:00', positionId: null, requiredCount: 2, note: null,
    })).data.id)
  }
  await must(owner, 'POST', `/api/v1/shifts/schedules/${sch.data.id}/transition?status=COLLECTING`)
  await must(owner, 'POST', `/api/v1/shifts/schedules/${sch.data.id}/transition?status=ADJUSTING`)
  return { id: sch.data.id, slots }
}

export async function slotVersion(actor: Actor, scheduleId: number, slotId: number): Promise<number> {
  const hit = (await must(actor, 'GET', `/api/v1/shifts/schedules/${scheduleId}/slots`)).data.find((s: { id: number }) => s.id === slotId)
  if (!hit) throw new Error(`slot ${slotId} が見つからない`)
  return hit.version
}

export async function buildWorld(): Promise<World> {
  assertCloneDb()
  const admin = await createActor('c1407adm')
  const member = await createActor('c1407mem')
  const m2 = await createActor('c1407m2')
  const bAdmin = await createActor('c1407badm')
  const bMember = await createActor('c1407bmem')
  const teamA = await createTeam(admin, `1407チームA${TAG}`, 'PUBLIC', LEDGER)
  const teamB = await createTeam(bAdmin, `1407チームB${TAG}`, 'PUBLIC', LEDGER)
  for (const u of [member, m2]) await joinAsMember('teams', admin, teamA.slug, u)
  await joinAsMember('teams', bAdmin, teamB.slug, bMember)

  for (const k of FLAGS) {
    const v = sql(`SELECT is_enabled FROM feature_flags WHERE flag_key='${k}';`)
    if (v === '') throw new Error(`feature_flags に ${k} が無い`)
    flagOriginal.set(k, v)
    setFlag(k, '1')
  }
  const a = await makeSchedule(admin, teamA.numericId, `1407シフトA${TAG}`, ['2027-03-02', '2027-03-03'])
  const p = await makeSchedule(admin, teamA.numericId, `1407シフトP${TAG}`, ['2027-03-04'])
  const b = await makeSchedule(bAdmin, teamB.numericId, `1407シフトB${TAG}`, ['2027-03-02'])
  // 公開済みシフト表 P: 枠 p1 に member を割り当ててから公開する（交代依頼の元になる割当）
  await must(admin, 'PATCH', `/api/v1/shifts/slots/${p.slots[0]}/assignments`, { addUserIds: [member.id], slotVersion: await slotVersion(admin, p.id, p.slots[0]!) })
  await must(admin, 'POST', `/api/v1/shifts/schedules/${p.id}/transition?status=PUBLISHED`)
  return {
    admin, member, m2, bAdmin, bMember, teamA, teamB,
    scheduleA: a.id, scheduleP: p.id, scheduleB: b.id,
    slotA1: a.slots[0]!, slotA2: a.slots[1]!, slotP1: p.slots[0]!, slotB1: b.slots[0]!,
  }
}

/** 作成物の後始末と残件確認。失敗は文字列で返す（握りつぶさない）。 */
export async function teardownWorld(): Promise<{ failures: string[]; teams: number; schedules: number; flags: Record<string, string> }> {
  const failures: string[] = []
  // シフト表の削除も同じゲート下なので、後始末の間だけ ON にする
  if (flagOriginal.size) setFlag('FEATURE_EXTENDED_SCOPE_ENABLED', '1')
  for (const s of [...createdSchedules].reverse()) {
    const r = await apiAs(s.owner, 'DELETE', `/api/v1/shifts/schedules/${s.id}`)
    if (![200, 204, 404].includes(r.status)) failures.push(`schedule ${s.id} -> ${r.status} ${JSON.stringify(r.body)}`)
  }
  for (const record of [...readAssets(LEDGER)].reverse()) {
    const r = await apiAs(record.owner, 'DELETE', record.path)
    if (![200, 204, 404].includes(r.status)) failures.push(`${record.label} -> ${r.status}`)
  }
  restoreFlags()
  rmSync(LEDGER, { force: true })
  const teams = Number(sql(`SELECT COUNT(*) FROM teams WHERE deleted_at IS NULL AND name LIKE '%${TAG}%';`))
  const schedules = Number(sql(`SELECT COUNT(*) FROM shift_schedules WHERE deleted_at IS NULL AND title LIKE '%${TAG}%';`))
  const flags: Record<string, string> = {}
  for (const k of FLAGS) flags[k] = sql(`SELECT is_enabled FROM feature_flags WHERE flag_key='${k}';`)
  return { failures, teams, schedules, flags }
}
