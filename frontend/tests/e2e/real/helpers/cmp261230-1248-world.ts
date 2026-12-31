import { buildWorld, LEDGER, withPaths, type SeedTodo, type SharedScopeType, type TodoScope, type World } from './cmp261227-0056-world'
import { RUN, ROLE_ID, createActor, createOrg, createTeam, joinAsMember, must, sql, type Actor } from './n1p1-world'

/**
 * TODO の可否（CMP-261230-1248）の実機 E2E の顔ぶれ。cmp261227-0056-world に、チーム・組織とも次の人を足す。
 * もとの member は「担当者でも作成者でもない一般メンバー」として使う。outsider は別のチーム・組織の管理者にする。
 *   deputy(副管理者) / creator・assignee(一般メンバー) / supporter(サポーター)
 *   guest(ゲスト) / mixed(team・org ではサポーター、emptyTeam・emptyOrg では一般メンバー)
 *   leaver(一般メンバー。脱退と再加入を画面で確かめる) / left(脱退したまま)
 */
export interface PolicyWorld extends World {
  deputy: Actor
  creator: Actor
  assignee: Actor
  supporter: Actor
  guest: Actor
  mixed: Actor
  leaver: Actor
  left: Actor
  otherTeam: TodoScope
  otherOrg: TodoScope
  /** team・org の、サポーターにも公開したプロジェクト。 */
  projects: Record<SharedScopeType, SeedProject>
}

export interface SeedProject {
  id: number
  title: string
  milestoneId: number
}

const kindOf = (scope: TodoScope) => (scope.type === 'TEAM' ? 'teams' : 'organizations')

const scopeColumn = (scope: TodoScope) => (scope.type === 'TEAM' ? 'team_id' : 'organization_id')
export const PERSONAL_PROJECTS = '/api/v1/users/me/projects'

export const join = (world: World, scope: TodoScope, actor: Actor): Promise<void> => joinAsMember(kindOf(scope), world.admin, scope.slug, actor)
export const leave = (scope: TodoScope, actor: Actor): Promise<unknown> => must(actor, 'DELETE', `${scope.api}/me`)

export async function buildPolicyWorld(): Promise<PolicyWorld> {
  const base = await buildWorld()
  const [deputy, creator, assignee, supporter, leaver, left, guest, mixed] = [
    await createActor('c1248dep'), await createActor('c1248cre'), await createActor('c1248asg'),
    await createActor('c1248sup'), await createActor('c1248lvr'), await createActor('c1248lft'),
    await createActor('c1248gst'), await createActor('c1248mix'),
  ]
  for (const scope of [base.team, base.org]) {
    for (const actor of [deputy, creator, assignee, leaver, left]) await join(base, scope, actor)
    await must(base.admin, 'PATCH', `${scope.api}/members/${deputy.id}/role`, { roleId: ROLE_ID.DEPUTY_ADMIN })
    await leave(scope, left)
    // サポーターになる入口（フォロー・招待）は先行リリースで閉じているため、在籍の行を直接作る
    sql(`INSERT INTO memberships (user_id, scope_type, scope_id, role_kind)
      VALUES (${supporter.id}, '${scope.type}', ${scope.numericId}, 'SUPPORTER'), (${mixed.id}, '${scope.type}', ${scope.numericId}, 'SUPPORTER');`)
    // ゲストを付ける画面も閉じているため、権限の行を直接作る
    sql(`INSERT INTO user_roles (user_id, role_id, ${scopeColumn(scope)}, created_at, updated_at) VALUES (${guest.id}, 6, ${scope.numericId}, NOW(), NOW());`)
  }
  for (const scope of [base.emptyTeam, base.emptyOrg]) await join(base, scope, mixed)
  const otherTeam = withPaths('TEAM', await createTeam(base.outsider, `1248他チーム${RUN}`, 'PUBLIC', LEDGER))
  const otherOrg = withPaths('ORGANIZATION', await createOrg(base.outsider, `1248他組織${RUN}`, 'PUBLIC', LEDGER))
  const projects = {
    TEAM: await seedProject(base.admin, `${base.team.api}/projects`, 'PUBLIC'),
    ORGANIZATION: await seedProject(base.admin, `${base.org.api}/projects`, 'PUBLIC'),
  }
  return { ...base, deputy, creator, assignee, supporter, guest, mixed, leaver, left, otherTeam, otherOrg, projects }
}

let projectSerial = 0
/** マイルストーンを1つ持つプロジェクトを作る。 */
export async function seedProject(owner: Actor, api: string, visibility?: string): Promise<SeedProject> {
  const title = `1248企画 ${RUN}-${++projectSerial}`
  const id = (await must(owner, 'POST', api, { title, visibility })).data.id as number
  const milestone = await must(owner, 'POST', `${api}/${id}/milestones`, { title: `節目 ${RUN}` })
  return { id, title, milestoneId: milestone.data.id }
}

/** 正規の操作では付けられない担当（サポーター・脱退した人など、この変更より前のデータ）を直接作る。 */
export function forceAssign(todo: SeedTodo, actor: Actor, by: Actor): void {
  sql(`INSERT INTO todo_assignees (todo_id, user_id, assigned_by) VALUES (${todo.id}, ${actor.id}, ${by.id});`)
}

const CHILD_TABLES = ['todo_assignees', 'todo_comments', 'todo_shared_memo_entries', 'todo_personal_memos', 'todo_handoffs']
/** TODO に関わる行の全列。「DB が変わっていない」ことの照合に使う。 */
export function snapshot(todo: SeedTodo): string {
  return sql(['todos WHERE id', ...CHILD_TABLES.map(table => `${table} WHERE todo_id`)]
    .map(from => `SELECT * FROM ${from}=${todo.id} ORDER BY id; SELECT '--';`).join('\n'))
}
export const assigneeIds = (todo: SeedTodo): string => sql(`SELECT GROUP_CONCAT(user_id ORDER BY user_id) FROM todo_assignees WHERE todo_id=${todo.id};`)
export const titleInDb = (todo: SeedTodo): string => sql(`SELECT title FROM todos WHERE id=${todo.id};`)
export const isDeleted = (todo: SeedTodo): boolean => sql(`SELECT deleted_at IS NOT NULL FROM todos WHERE id=${todo.id};`) === '1'

/** チーム・組織を消しても残る TODO・プロジェクト・予定・メモなどの行を消す（作ったスコープと利用者のものだけ）。残数を返す。 */
export function purgeRows(world: PolicyWorld): number {
  const users = [world.admin, world.member, world.outsider, world.deputy, world.creator, world.assignee, world.supporter, world.guest, world.mixed, world.leaver, world.left]
    .map(actor => actor.id).join(',')
  const owned = [world.team, world.org, world.emptyTeam, world.emptyOrg, world.otherTeam, world.otherOrg]
  const scopes = owned.map(scope => `(scope_type='${scope.type}' AND scope_id=${scope.numericId})`).join(' OR ')
  const scoped = `(${scopes} OR (scope_type='PERSONAL' AND scope_id IN (${users})))`
  const columns = [`user_id IN (${users})`, ...owned.map(scope => `${scopeColumn(scope)}=${scope.numericId}`)].join(' OR ')
  const targets = [`action_memos WHERE user_id IN (${users})`, `quick_memos WHERE user_id IN (${users})`, `schedules WHERE ${columns}`,
    ...CHILD_TABLES.map(table => `${table} WHERE todo_id IN (SELECT id FROM todos WHERE ${scoped})`),
    `todos WHERE ${scoped}`, `project_milestones WHERE project_id IN (SELECT id FROM projects WHERE ${scoped})`, `projects WHERE ${scoped}`,
    `memberships WHERE ${scopes}`, `user_roles WHERE ${columns}`]
  sql(targets.map(target => `DELETE FROM ${target};`).join('\n'))
  return Number(sql(`SELECT ${targets.map(target => `(SELECT COUNT(*) FROM ${target})`).join(' + ')};`))
}
