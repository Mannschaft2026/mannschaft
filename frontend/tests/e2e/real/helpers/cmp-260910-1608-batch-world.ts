import { execFileSync } from 'node:child_process'
import { rmSync } from 'node:fs'
import path from 'node:path'
import { apiAs, createActor, createOrg, openAs, sql, type Actor } from './n1p1-world'

/** この spec は共有DB/WSL を決して対象にしない。 */
export function requireDedicatedBatchWorld(): void {
  const expected = 'cmp_260910_1608'
  if (
    process.env.CMP_260910_1608_REAL_DB !== expected ||
    process.env.N1P1_MYSQL_DATABASE !== expected ||
    process.env.N1P1_MYSQL_CONTAINER !== 'cmp-260910-1608-mysql'
  ) {
    throw new Error('CMP-260910-1608 専用DB設定がありません（共有DBでの実行は禁止）')
  }
}

const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp-260910-1608-assets.json')
export interface BatchWorld {
  sysAdmin: Actor
  member: Actor
  otherOrgAdmin: Actor
  otherOrgSlug: string
  sysAdminRoleRowId: number
}

export async function buildBatchWorld(): Promise<BatchWorld> {
  requireDedicatedBatchWorld()
  const sysAdmin = await createActor('c260910sys')
  const member = await createActor('c260910mem')
  const otherOrgAdmin = await createActor('c260910org')
  sql(
    `INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) VALUES (${sysAdmin.id}, 1, NULL, NULL, NOW(), NOW())`,
  )
  const sysAdminRoleRowId = Number(
    sql(`SELECT id FROM user_roles WHERE user_id=${sysAdmin.id} AND role_id=1`),
  )
  if (!sysAdminRoleRowId) throw new Error('SYSTEM_ADMIN fixture の作成に失敗しました')
  const otherOrg = await createOrg(
    otherOrgAdmin,
    `260910 別組織 ${Date.now().toString(36)}`,
    'PUBLIC',
    LEDGER,
  )
  return { sysAdmin, member, otherOrgAdmin, otherOrgSlug: otherOrg.slug, sysAdminRoleRowId }
}

export async function removeBatchWorld(world: BatchWorld): Promise<void> {
  const result = await apiAs(
    world.otherOrgAdmin,
    'DELETE',
    `/api/v1/organizations/${world.otherOrgSlug}`,
  )
  if (![200, 204, 404].includes(result.status))
    throw new Error(`別組織の後始末失敗: ${result.status}`)
  sql(
    `DELETE FROM user_roles WHERE id=${world.sysAdminRoleRowId} AND user_id=${world.sysAdmin.id} AND role_id=1`,
  )
  rmSync(LEDGER, { force: true })
}

export interface FixtureNotification {
  id: number
  title: string
}
function quote(value: string): string {
  return `'${value.replace(/'/g, "''")}'`
}

/** 管理画面の GET status/latest log と業務通知表示を、外部副作用無しで再現する専用 fixture。 */
export function insertBatchFixture(
  userId: number,
  name: string,
  status: 'SUCCESS' | 'FAILED',
): FixtureNotification {
  const title = status === 'FAILED' ? `バッチ失敗: ${name}` : `旧バッチ完了: ${name}`
  const priority = status === 'FAILED' ? 'HIGH' : 'LOW'
  const error = status === 'FAILED' ? 'CMP-260910-1608 fixture failure' : null
  sql(
    `INSERT INTO batch_job_logs (job_name, status, started_at, finished_at, processed_count, error_message) VALUES (${quote(name)}, '${status}', NOW(), NOW(), 0, ${error ? quote(error) : 'NULL'})`,
  )
  const logId = Number(sql('SELECT LAST_INSERT_ID()'))
  sql(
    `INSERT INTO notifications (user_id, organization_id, notification_type, priority, title, body, source_type, source_id, scope_type, scope_id, actor_id, is_read, created_at) VALUES (${userId}, NULL, 'BATCH_${status === 'FAILED' ? 'FAILED' : 'COMPLETED'}', '${priority}', ${quote(title)}, ${quote(status === 'FAILED' ? error! : '旧配送済み完了通知')}, 'BATCH_JOB_LOG', ${logId}, 'SYSTEM', NULL, NULL, FALSE, NOW())`,
  )
  return { id: Number(sql('SELECT LAST_INSERT_ID()')), title }
}

export function unreadCount(userId: number): number {
  return Number(sql(`SELECT COUNT(*) FROM notifications WHERE user_id=${userId} AND is_read=FALSE`))
}
export function notificationExists(id: number): boolean {
  return Number(sql(`SELECT COUNT(*) FROM notifications WHERE id=${id}`)) === 1
}
export function notificationPriority(id: number): string {
  return sql(`SELECT priority FROM notifications WHERE id=${id}`)
}

export function archiveCompletedThrough(id: number): void {
  requireDedicatedBatchWorld()
  execFileSync(
    process.execPath,
    [
      '../backend/scripts/archive-batch-success-notifications.cjs',
      '--apply',
      '--through-id',
      String(id),
      '--confirm-database',
      'cmp_260910_1608',
    ],
    {
      cwd: process.cwd(),
      env: {
        ...process.env,
        DB_HOST: process.env.CMP_260910_1608_DB_HOST || '127.0.0.1',
        DB_PORT: process.env.CMP_260910_1608_DB_PORT || '13316',
        DB_NAME: 'cmp_260910_1608',
        DB_USER: process.env.CMP_260910_1608_DB_USER || 'root',
        DB_PASSWORD: process.env.CMP_260910_1608_DB_PASSWORD || 'root',
      },
      stdio: 'pipe',
      timeout: 60_000,
    },
  )
}

export { openAs }
