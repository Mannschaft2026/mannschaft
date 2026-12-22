import { execFileSync } from 'node:child_process'
import { rmSync } from 'node:fs'
import path from 'node:path'
import { apiAs, createActor, createOrg, createTeam, openAs, refreshActorToken, sql, type Actor } from './n1p1-world'

/** この spec は共有DB/WSL を決して対象にしない。 */
export function requireDedicatedBatchWorld(): void {
  const expected = 'cmp_260910_1608'
  const api = process.env.API_BASE_URL
  const frontend = process.env.BASE_URL
  const dbHost = process.env.CMP_260910_1608_DB_HOST || '127.0.0.1'
  const loopback = (value: string | undefined): boolean => {
    if (!value) return false
    try {
      return ['localhost', '127.0.0.1', '[::1]', '::1'].includes(new URL(value).hostname)
    } catch {
      return false
    }
  }
  if (
    process.env.CMP_260910_1608_REAL_DB !== expected ||
    process.env.N1P1_MYSQL_DATABASE !== expected ||
    process.env.N1P1_MYSQL_CONTAINER !== 'cmp-260910-1608-mysql' ||
    !process.env.N1P1_VALKEY_CONTAINER ||
    !loopback(api) ||
    !loopback(frontend) ||
    !['localhost', '127.0.0.1', '::1'].includes(dbHost)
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
  teamSlug: string
  teamId: number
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
  await refreshActorToken(sysAdmin)
  const otherOrg = await createOrg(
    otherOrgAdmin,
    `260910 別組織 ${Date.now().toString(36)}`,
    'PUBLIC',
    LEDGER,
  )
  const team = await createTeam(
    otherOrgAdmin,
    `260910 失敗fixture ${Date.now().toString(36)}`,
    'PUBLIC',
    LEDGER,
  )
  return {
    sysAdmin,
    member,
    otherOrgAdmin,
    otherOrgSlug: otherOrg.slug,
    teamSlug: team.slug,
    teamId: team.numericId,
    sysAdminRoleRowId,
  }
}

export async function removeBatchWorld(world: BatchWorld): Promise<void> {
  const team = await apiAs(world.otherOrgAdmin, 'DELETE', `/api/v1/teams/${world.teamSlug}`)
  if (![200, 204, 404].includes(team.status))
    throw new Error(`fixture team の後始末失敗: ${team.status}`)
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

/** CLI 退避の互換対象となる、過去の成功通知だけを専用DBへ入れる。 */
export function insertLegacyCompletedFixture(userId: number, name: string): FixtureNotification {
  const title = `旧バッチ完了: ${name}`
  const id = Number(
    sql(
      `INSERT INTO batch_job_logs (job_name, status, started_at, finished_at, processed_count) VALUES (${quote(name)}, 'SUCCESS', NOW(), NOW(), 0);
     SET @cmp260910_log_id = LAST_INSERT_ID();
     INSERT INTO notifications (user_id, organization_id, notification_type, priority, title, body, source_type, source_id, scope_type, scope_id, actor_id, is_read, created_at) VALUES (${userId}, NULL, 'BATCH_COMPLETED', 'LOW', ${quote(title)}, '旧配送済み完了通知', 'BATCH_JOB_LOG', @cmp260910_log_id, 'SYSTEM', NULL, NULL, FALSE, NOW());
     SELECT LAST_INSERT_ID();`,
    ),
  )
  if (!id) throw new Error('成功通知fixture の採番取得に失敗しました')
  return { id, title }
}

export interface FailureFixture {
  triggerName: string
  triggerDbName: string
}

/**
 * cleanup が必ず DELETE する期限切れ WAITING 行と、当該行だけを拒否する DB trigger を用意する。
 * BatchExecutionAspect が例外を受けて FAILED log/Event を作るため、通知/履歴を直接 seed しない。
 */
export function installDeterministicFailureFixture(world: BatchWorld): FailureFixture {
  const triggerName = `cmp260910_waitlist_delete_fail_${Date.now().toString(36)}`
  const entryHex = sql(
    `SET @cmp260910_entry = UNHEX(REPLACE(UUID(), '-', ''));
     INSERT INTO reservation_slots (team_id, title, slot_date, end_date, start_time, end_time, booked_count, capacity, slot_status, created_by, created_at, updated_at) VALUES (${world.teamId}, 'CMP-260910 failure fixture', '2000-01-01', '2000-01-01', '00:00:00', '01:00:00', 0, 1, 'FULL', ${world.otherOrgAdmin.id}, NOW(), NOW());
     SET @cmp260910_slot = LAST_INSERT_ID();
     INSERT INTO reservation_waitlist_entries (id, team_id, slot_id, user_id, status, created_at, updated_at) VALUES (@cmp260910_entry, ${world.teamId}, @cmp260910_slot, ${world.member.id}, 'WAITING', NOW(), NOW());
     SELECT HEX(@cmp260910_entry);`,
  )
  if (!/^[0-9A-F]{32}$/.test(entryHex)) throw new Error(`失敗fixture UUID取得失敗: ${entryHex}`)
  sql(`DELIMITER //
CREATE TRIGGER ${triggerName} BEFORE DELETE ON reservation_waitlist_entries FOR EACH ROW
BEGIN
  IF HEX(OLD.id) = '${entryHex}' THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'CMP-260910 deterministic cleanup failure';
  END IF;
END//
DELIMITER ;`)
  return { triggerName, triggerDbName: triggerName }
}

export function removeDeterministicFailureFixture(fixture: FailureFixture): void {
  sql(`DROP TRIGGER IF EXISTS ${fixture.triggerDbName}`)
}

export function unreadCount(userId: number): number {
  return Number(sql(`SELECT COUNT(*) FROM notifications WHERE user_id=${userId} AND is_read=FALSE`))
}
/** ログイン済み利用者の実APIを主判定に使う。DB件数は fixture の補助だけに留める。 */
export async function unreadCountFromApi(actor: Actor): Promise<number> {
  const result = await apiAs(actor, 'GET', '/api/v1/notifications/unread-count')
  if (result.status !== 200) throw new Error(`unread-count API失敗: ${result.status}`)
  return Number(result.body.data.unreadCount)
}
/** ShedLock の DB 時刻で、直前の手動実行が次の起動を拒まないことを確認する。 */
export function waitlistCleanupLockReleased(): boolean {
  return (
    sql(
      "SELECT IFNULL((SELECT lock_until <= CURRENT_TIMESTAMP(3) FROM shedlock WHERE name='reservationWaitlistCleanupBatch'), 1)",
    ) === '1'
  )
}
export function notificationExists(id: number): boolean {
  return Number(sql(`SELECT COUNT(*) FROM notifications WHERE id=${id}`)) === 1
}
export function notificationPriority(id: number): string {
  return sql(`SELECT priority FROM notifications WHERE id=${id}`)
}
export function failureNotificationId(userId: number, logId: number): number {
  return Number(
    sql(
      `SELECT id FROM notifications WHERE user_id=${userId} AND notification_type='BATCH_FAILED' AND source_type='BATCH_JOB_LOG' AND source_id=${logId} ORDER BY id DESC LIMIT 1`,
    ),
  )
}
export function completedNotificationCount(logId: number): number {
  return Number(
    sql(
      `SELECT COUNT(*) FROM notifications WHERE notification_type='BATCH_COMPLETED' AND source_type='BATCH_JOB_LOG' AND source_id=${logId}`,
    ),
  )
}
export function batchFailureErrorReportCount(): number {
  return Number(
    sql(
      "SELECT COUNT(*) FROM error_reports WHERE page_url='batch://reservation-waitlist-cleanup' AND severity='HIGH'",
    ),
  )
}
export function latestBatchFailureErrorReportId(): number {
  return Number(
    sql(
      "SELECT id FROM error_reports WHERE page_url='batch://reservation-waitlist-cleanup' AND severity='HIGH' ORDER BY id DESC LIMIT 1",
    ),
  )
}
export function errorReportNotificationId(userId: number, reportId: number): number {
  return Number(
    sql(
      `SELECT id FROM notifications WHERE user_id=${userId} AND notification_type='ERROR_REPORT_CRITICAL' AND source_type='ERROR_REPORT' AND source_id=${reportId} ORDER BY id DESC LIMIT 1`,
    ),
  )
}
export function notificationUnread(id: number): boolean {
  return sql(`SELECT is_read FROM notifications WHERE id=${id}`) === '0'
}
/** CLI対象外の通常通知。退避前後に無関係な通知を巻き込まないことの画面確認に使う。 */
export function insertOrdinaryNotificationFixture(userId: number): FixtureNotification {
  const title = `通常通知 CMP-260910-${Date.now().toString(36)}`
  const id = Number(
    sql(
      `INSERT INTO notifications (user_id, organization_id, notification_type, priority, title, body, source_type, source_id, scope_type, scope_id, actor_id, is_read, created_at) VALUES (${userId}, NULL, 'CMP_260910_ORDINARY', 'NORMAL', ${quote(title)}, '退避対象外の通常通知', 'CMP_260910_FIXTURE', NULL, 'SYSTEM', NULL, NULL, FALSE, NOW()); SELECT LAST_INSERT_ID();`,
    ),
  )
  if (!id) throw new Error('通常通知fixture の採番取得に失敗しました')
  return { id, title }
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
