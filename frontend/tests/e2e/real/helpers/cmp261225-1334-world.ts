import { execFileSync } from 'node:child_process'
import { rmSync } from 'node:fs'
import path from 'node:path'
import {
  RUN, ROLE_ID, apiAs, createActor, createOrg, createTeam, joinAsMember, must, readAssets, refreshActorToken, sql,
  type Actor, type Scope,
} from './n1p1-world'

/**
 * 安否確認（/teams/{slug}/safety・/organizations/{slug}/safety）の実機 E2E の前提データ（CMP-261225-1334）。
 * API・SQL を使うのは前提データの作成・後始末と、画面に出ない事実（通知の受信者）の確認だけ。
 *
 * チーム・組織とも同じ顔ぶれ。対象者（分母）は 5 人:
 *   admin(ADMIN) / deputy(DEPUTY_ADMIN) / member(MEMBER) / silent(MEMBER・表示言語 en・回答しない) / supporter(SUPPORTER)
 * 対象外:
 *   guest(GUEST・在籍なし。API でロールを変えた今の形) / enrolledGuest(GUEST・在籍行あり。過去のデータの形)
 *   outsider(別チームの ADMIN) / operator(SYSTEM_ADMIN のみ)
 */
export const TAG = `Q${RUN}`
const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp261225-1334-assets.json')
const GUEST_ROLE_ID = 6
const SYSTEM_ADMIN_ROLE_ID = 1
export const TARGET_COUNT = 5

export type ScopeType = 'TEAM' | 'ORGANIZATION'
export interface SafetyScope extends Scope {
  type: ScopeType
  /** 安否確認の画面のパス。 */
  path: string
}

export interface World {
  admin: Actor
  deputy: Actor
  member: Actor
  silent: Actor
  supporter: Actor
  guest: Actor
  enrolledGuest: Actor
  outsider: Actor
  operator: Actor
  team: SafetyScope
  org: SafetyScope
  /** outsider が ADMIN のチーム。所属は outsider だけ。 */
  otherTeam: SafetyScope
  /** admin だけが所属し、安否確認の記録が無いチーム。 */
  soloTeam: SafetyScope
}

const withPath = (type: ScopeType, scope: Scope): SafetyScope => ({
  ...scope, type, path: `/${type === 'TEAM' ? 'teams' : 'organizations'}/${scope.slug}/safety`,
})

/** サポーター機能は先行リリースで閉鎖中（招待・ロール変更とも 403）のため、在籍行を直接作る。 */
function enroll(scope: SafetyScope, user: Actor, kind: 'MEMBER' | 'SUPPORTER'): void {
  sql(`INSERT INTO memberships (user_id, scope_type, scope_id, role_kind) VALUES (${user.id}, '${scope.type}', ${scope.numericId}, '${kind}');`)
}

async function populate(w: Omit<World, 'team' | 'org' | 'otherTeam' | 'soloTeam'>, scope: SafetyScope): Promise<void> {
  const kind = scope.type === 'TEAM' ? 'teams' : 'organizations'
  for (const u of [w.deputy, w.member, w.silent, w.guest]) await joinAsMember(kind, w.admin, scope.slug, u)
  const setRole = (u: Actor, roleId: number) =>
    must(w.admin, 'PATCH', `/api/v1/${kind}/${scope.slug}/members/${u.id}/role`, { roleId })
  await setRole(w.deputy, ROLE_ID.DEPUTY_ADMIN)
  await setRole(w.guest, GUEST_ROLE_ID)
  enroll(scope, w.supporter, 'SUPPORTER')
  enroll(scope, w.enrolledGuest, 'MEMBER')
  const column = scope.type === 'TEAM' ? 'team_id' : 'organization_id'
  sql(`INSERT INTO user_roles (user_id, role_id, ${column}, created_at, updated_at) VALUES (${w.enrolledGuest.id}, ${GUEST_ROLE_ID}, ${scope.numericId}, NOW(), NOW());`)
}

export async function buildWorld(): Promise<World> {
  const actors = {
    admin: await createActor('c1334adm'),
    deputy: await createActor('c1334dep'),
    member: await createActor('c1334mem'),
    silent: await createActor('c1334sil'),
    supporter: await createActor('c1334sup'),
    guest: await createActor('c1334gst'),
    enrolledGuest: await createActor('c1334egs'),
    outsider: await createActor('c1334out'),
    operator: await createActor('c1334opr'),
  }
  sql(`UPDATE users SET locale='en' WHERE id=${actors.silent.id};`)
  sql(`INSERT INTO user_roles (user_id, role_id, created_at, updated_at) VALUES (${actors.operator.id}, ${SYSTEM_ADMIN_ROLE_ID}, NOW(), NOW());`)
  const team = withPath('TEAM', await createTeam(actors.admin, `1334チーム${TAG}`, 'PUBLIC', LEDGER))
  const org = withPath('ORGANIZATION', await createOrg(actors.admin, `1334組織${TAG}`, 'PUBLIC', LEDGER))
  const otherTeam = withPath('TEAM', await createTeam(actors.outsider, `1334他チーム${TAG}`, 'PUBLIC', LEDGER))
  const soloTeam = withPath('TEAM', await createTeam(actors.admin, `1334ひとり${TAG}`, 'PUBLIC', LEDGER))
  for (const scope of [team, org]) await populate(actors, scope)
  // 前提を SQL で作った分を含め、以後の API は新しい資格で呼ぶ
  for (const actor of Object.values(actors)) await refreshActorToken(actor)
  return { ...actors, team, org, otherTeam, soloTeam }
}

/** 専用のスコープを作り、members を一般メンバーとして所属させる（顔ぶれを変えるテスト用）。 */
export async function createSafetyScope(owner: Actor, type: ScopeType, name: string, members: Actor[]): Promise<SafetyScope> {
  const scope = withPath(type, await (type === 'TEAM' ? createTeam : createOrg)(owner, `${name}${TAG}`, 'PUBLIC', LEDGER))
  for (const member of members) await joinScope(owner, scope, member)
  return scope
}

export const joinScope = (owner: Actor, scope: SafetyScope, member: Actor): Promise<void> =>
  joinAsMember(scope.type === 'TEAM' ? 'teams' : 'organizations', owner, scope.slug, member)

/** 前提としての発動（画面での発動そのものを確かめるテストでは使わない）。 */
export async function seedCheck(owner: Actor, scope: SafetyScope, title: string): Promise<number> {
  const body = await must(owner, 'POST', '/api/v1/safety-checks', { title, scopeType: scope.type, scopeId: scope.numericId })
  return body.data.id as number
}

/** この安否確認の通知を受け取った利用者（昇順）。 */
export function recipients(checkId: number, type: 'SAFETY_CHECK' | 'SAFETY_CHECK_REMINDER'): number[] {
  const rows = sql(`SELECT user_id FROM notifications WHERE source_type='SAFETY_CHECK' AND source_id=${checkId} AND notification_type='${type}' ORDER BY user_id;`)
  return rows === '' ? [] : rows.split('\n').map(Number)
}

export const ids = (...actors: Actor[]): number[] => actors.map((a) => a.id).sort((a, b) => a - b)

export async function teardownWorld(world: World | undefined): Promise<string[]> {
  const failures: string[] = []
  for (const record of [...readAssets(LEDGER)].reverse()) {
    const r = await apiAs(record.owner, 'DELETE', record.path)
    if (![200, 204, 404].includes(r.status)) failures.push(`${record.label} -> ${r.status} ${JSON.stringify(r.body)}`)
  }
  rmSync(LEDGER, { force: true })
  // 運営ロールを付けた合成利用者を残さない
  if (world) sql(`DELETE FROM user_roles WHERE user_id=${world.operator.id} AND role_id=${SYSTEM_ADMIN_ROLE_ID};`)
  return failures
}

/**
 * 画面の失敗報告（POST /error-reports）は IP ごとに 1 分 10 件まで。1 台から何人分も続けて開くこのスペックでは
 * 実利用では当たらない上限に当たるので、検証用 Valkey のこの計数だけを消す。
 */
export function resetErrorReportLimit(): void {
  const db = process.env.N1P1_VALKEY_DB
  const cli = `valkey-cli${db ? ` -n ${Number(db)}` : ''}`
  const args = ['exec', process.env.N1P1_VALKEY_CONTAINER || 'mannschaft-valkey', 'sh', '-c',
    `${cli} --scan --pattern 'mannschaft:rate:errorreport:create:*' | xargs -r ${cli} DEL`]
  if (process.platform === 'win32') execFileSync('wsl.exe', ['-e', 'docker', ...args], { stdio: 'pipe', timeout: 60_000 })
  else execFileSync('docker', args, { stdio: 'pipe', timeout: 60_000 })
}
