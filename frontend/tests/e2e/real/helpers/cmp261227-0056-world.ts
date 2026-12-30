import path from 'node:path'
import {
  RUN, apiAs, createActor, createOrg, createTeam, joinAsMember, must, readAssets, recordAsset, sql, writeAssets,
  type Actor, type AssetRecord, type Scope,
} from './n1p1-world'

/**
 * TODO（メモ・ガント・マイTODO の状態変更）の実機 E2E の前提データ（CMP-261227-0056）。
 * API・SQL を使うのは前提データの作成・後始末と、画面の操作が DB に残ったかの照合だけ。
 *
 * 顔ぶれ（チーム・組織とも同じ）:
 *   admin(ADMIN) / member(MEMBER) / outsider(どちらにも所属しない)
 */
for (const name of ['API_BASE_URL', 'BASE_URL', 'N1P1_MYSQL_CONTAINER', 'N1P1_VALKEY_CONTAINER']) {
  // n1p1-world は未設定だと共有開発環境を既定にするため、ここで止める
  if (!process.env[name]) throw new Error(`環境変数 ${name} を指定してください（CMP-261227-0056 実機E2E）`)
}

export const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp261227-0056-assets.json')

export type SharedScopeType = 'TEAM' | 'ORGANIZATION'
export type ScopeType = SharedScopeType | 'PERSONAL'

export interface TodoScope extends Scope {
  type: SharedScopeType
  /** 画面のパス（/teams/{slug}）。 */
  page: string
  /** API のパス（/api/v1/teams/{slug}）。 */
  api: string
}

export interface World {
  admin: Actor
  member: Actor
  outsider: Actor
  team: TodoScope
  org: TodoScope
  /** admin だけが所属し、TODO を1件も持たないチーム・組織（ガントの0件用）。 */
  emptyTeam: TodoScope
  emptyOrg: TodoScope
}

export function withPaths(type: SharedScopeType, scope: Scope): TodoScope {
  const base = `/${type === 'TEAM' ? 'teams' : 'organizations'}/${scope.slug}`
  return { ...scope, type, page: base, api: `/api/v1${base}` }
}

export async function buildWorld(): Promise<World> {
  const admin = await createActor('c0056adm')
  const member = await createActor('c0056mem')
  const outsider = await createActor('c0056out')
  const team = withPaths('TEAM', await createTeam(admin, `0056チーム${RUN}`, 'PUBLIC', LEDGER))
  const org = withPaths('ORGANIZATION', await createOrg(admin, `0056組織${RUN}`, 'PUBLIC', LEDGER))
  const emptyTeam = withPaths('TEAM', await createTeam(admin, `0056空チーム${RUN}`, 'PUBLIC', LEDGER))
  const emptyOrg = withPaths('ORGANIZATION', await createOrg(admin, `0056空組織${RUN}`, 'PUBLIC', LEDGER))
  await joinAsMember('teams', admin, team.slug, member)
  await joinAsMember('organizations', admin, org.slug, member)
  return { admin, member, outsider, team, org, emptyTeam, emptyOrg }
}

/** 記録した前提データを逆順に消す。消せなかったものは記録に残し、理由を返す（隠さない）。 */
export async function teardownWorld(): Promise<string[]> {
  const failures: string[] = []
  const remaining: AssetRecord[] = []
  for (const record of [...readAssets(LEDGER)].reverse()) {
    let reason: string | null
    try {
      const r = await apiAs(record.owner, 'DELETE', record.path)
      reason = [200, 204, 404].includes(r.status) ? null : `${r.status} ${JSON.stringify(r.body)}`
    } catch (error) {
      reason = String(error)
    }
    if (reason === null) continue
    failures.push(`${record.label} -> ${reason}`)
    remaining.unshift(record)
  }
  writeAssets(remaining, LEDGER)
  return failures
}

/** 日本時間の暦日（offset 日後）。画面の「今月」と同じ基準。 */
export function day(offset = 0): string {
  return new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Tokyo' }).format(new Date(Date.now() + offset * 86_400_000))
}

export interface SeedTodo {
  id: number
  title: string
}

export interface SeedOptions {
  assignees?: Actor[]
  startDate?: string
  dueDate?: string
  /** 所属するプロジェクトとマイルストーン。 */
  projectId?: number
  milestoneId?: number
  parentId?: number
  /** 作成後に付けるラベル。 */
  labelId?: number
}

let serial = 0

/** 前提の TODO を作る（scope が null なら owner の個人 TODO）。題名は毎回一意。 */
export async function seedTodo(owner: Actor, scope: TodoScope | null, name: string, options: SeedOptions = {}): Promise<SeedTodo> {
  const title = `${name} ${RUN}-${++serial}`
  const base = scope ? `${scope.api}/todos` : '/api/v1/todos'
  const created = await must(owner, 'POST', base, {
    title,
    priority: 'MEDIUM',
    startDate: options.startDate,
    dueDate: options.dueDate,
    projectId: options.projectId,
    milestoneId: options.milestoneId,
    parentId: options.parentId,
    assigneeIds: (options.assignees ?? []).map(actor => actor.id),
  })
  const id = created.data.id as number
  // チーム・組織の TODO は、チーム・組織ごと消える
  if (!scope) recordAsset(`todo ${id}`, `/api/v1/todos/${id}`, owner, LEDGER)
  if (options.labelId !== undefined) await must(owner, 'PATCH', `${base}/${id}/status`, { statusLabelId: options.labelId })
  return { id, title }
}

export interface SeedLabel {
  id: number
  name: string
}

/** 前提の独自ラベルを作る（scope が null なら owner の個人ラベル）。 */
export async function seedLabel(owner: Actor, scope: TodoScope | null, name: string, bucket: 'OPEN' | 'IN_PROGRESS' | 'COMPLETED'): Promise<SeedLabel> {
  const full = `${name}${RUN}${++serial}`
  const base = scope ? `${scope.api}/todo-status-labels` : '/api/v1/users/me/todo-status-labels'
  const created = await must(owner, 'POST', base, { name: full, bucket, color: '#7c3aed', sortOrder: 10 })
  return { id: created.data.id as number, name: full }
}

export async function seedSharedMemo(author: Actor, scope: TodoScope, todoId: number, memo: string): Promise<void> {
  await must(author, 'POST', `${scope.api}/todos/${todoId}/memos`, { memo })
}

export async function seedPersonalMemo(author: Actor, scope: TodoScope, todoId: number, memo: string): Promise<void> {
  await must(author, 'PUT', `${scope.api}/todos/${todoId}/my-memo`, { memo })
}

// ── DB の照合 ─────────────────────────────────────────────────────────

/** `状態/ラベルID`（ラベル無しは NULL）。 */
export function todoRow(todoId: number): string {
  return sql(`SELECT CONCAT(status, '/', IFNULL(status_label_id, 'NULL')) FROM todos WHERE id=${todoId};`)
}

/** 残っている共有メモの本文（投稿順）。 */
export function sharedMemoBodies(todoId: number): string[] {
  const rows = sql(`SELECT body FROM todo_shared_memo_entries WHERE todo_id=${todoId} AND deleted_at IS NULL ORDER BY id;`)
  return rows === '' ? [] : rows.split('\n')
}

/** 個人メモの本文。無ければ null。 */
export function personalMemoBody(todoId: number, actor: Actor): string | null {
  const rows = sql(`SELECT CONCAT('=', body) FROM todo_personal_memos WHERE todo_id=${todoId} AND user_id=${actor.id};`)
  return rows === '' ? null : rows.slice(1)
}
