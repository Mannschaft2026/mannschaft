import { existsSync, rmSync } from 'node:fs'
import path from 'node:path'
import {
  createActor,
  createTeam,
  joinAsMember,
  must,
  type Actor,
  type Scope,
} from './n1p1-world'

/**
 * CMP-260930-2346 の実機試験だけで使う、他の real spec と共有しない世界。
 *
 * n1p1-world は利用者をアプリ API で作成し（認証有効化だけは既存ヘルパーの
 * 限定 SQL）、チームの作成・参加・削除は API で行う。この spec は専用 DB を
 * 明示した環境だけで実行し、既定の共有開発 DB に混在させない。
 */
export const CMP_260930_2346_LEDGER = path.resolve(
  'tests',
  'e2e',
  '.auth',
  'cmp-260930-2346-assets.json',
)

export interface AttendanceStartWorld {
  recorder: Actor
  teacher: Actor
  student: Actor
  deniedMember: Actor
  otherTeamOwner: Actor
  team: Scope
  otherTeam: Scope
}

/**
 * 実DBの取り違えは既存データを汚すため、専用DB名を二重に明示しない限り止める。
 * `N1P1_MYSQL_*` は n1p1-world の利用者有効化 SQL にも使うため、検証BEのDBと
 * 同じ専用コンテナ・DBを指定すること。
 */
export function requireDedicatedAttendanceEnvironment(): void {
  const required = [
    'BASE_URL',
    'API_BASE_URL',
    'N1P1_MYSQL_CONTAINER',
    'N1P1_MYSQL_DATABASE',
    'CMP_260930_2346_REAL_DB',
  ] as const
  const missing = required.filter((name) => !process.env[name])
  if (missing.length > 0) {
    throw new Error(`CMP-260930-2346 実機E2Eには専用環境の指定が必要です: ${missing.join(', ')}`)
  }
  if (process.env.CMP_260930_2346_REAL_DB !== process.env.N1P1_MYSQL_DATABASE) {
    throw new Error('CMP_260930_2346_REAL_DB と N1P1_MYSQL_DATABASE は同じ専用DB名にしてください')
  }
  if (process.env.N1P1_MYSQL_DATABASE === 'mannschaft') {
    throw new Error('共有開発DB「mannschaft」では CMP-260930-2346 実機E2Eを実行できません')
  }
}

export async function createAttendanceStartWorld(): Promise<AttendanceStartWorld> {
  const recorder = await createActor('Attendance Recorder')
  const teacher = await createActor('Attendance Teacher')
  const student = await createActor('Attendance Student')
  const deniedMember = await createActor('Attendance Denied')
  const otherTeamOwner = await createActor('Attendance Other')

  const suffix = Date.now().toString(36)
  const team = await createTeam(recorder, `点呼初回 ${suffix}`, 'MEMBERS_AND_ABOVE', CMP_260930_2346_LEDGER)
  await joinAsMember('teams', recorder, team.slug, teacher)
  await joinAsMember('teams', recorder, team.slug, student)
  await joinAsMember('teams', recorder, team.slug, deniedMember)
  const today = new Date()
  const year = today.getUTCFullYear() - (today.getUTCMonth() < 3 ? 1 : 0)
  await must(recorder, 'POST', `/api/v1/teams/${team.slug}/homerooms`, {
    homeroomTeacherUserId: teacher.id,
    academicYear: year,
    effectiveFrom: `${year}-04-01`,
  })
  const otherTeam = await createTeam(otherTeamOwner, `点呼他学級 ${suffix}`, 'MEMBERS_AND_ABOVE', CMP_260930_2346_LEDGER)

  return { recorder, teacher, student, deniedMember, otherTeamOwner, team, otherTeam }
}

/** チームは API で論理削除する。利用者は既存 n1p1-world の方針どおり専用ドメインに残る。 */
export async function cleanupAttendanceStartWorld(world: AttendanceStartWorld | undefined): Promise<void> {
  try {
    if (world) {
      await must(world.recorder, 'DELETE', `/api/v1/teams/${world.team.slug}`, undefined, [200, 204, 404])
      await must(world.otherTeamOwner, 'DELETE', `/api/v1/teams/${world.otherTeam.slug}`, undefined, [200, 204, 404])
    }
  } finally {
    if (existsSync(CMP_260930_2346_LEDGER)) rmSync(CMP_260930_2346_LEDGER)
  }
}
