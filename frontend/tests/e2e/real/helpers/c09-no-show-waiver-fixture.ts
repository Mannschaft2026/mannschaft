import { randomUUID } from 'node:crypto'
import { createRequire } from 'node:module'
import { expect, type APIRequestContext, type APIResponse } from '@playwright/test'
import {
  authHeaders,
  createNoShowFixture,
  loginForNoShow,
  type NoShowCredentials,
  type NoShowScope,
} from './cmp019-wave12-no-show-fixture'

type Result = { affectedRows: number, insertId: number }
type FixtureDb = {
  execute<T>(sql: string, values?: (number | string | null)[]): Promise<[T, unknown]>
  end(): Promise<void>
}
type Actor = NoShowCredentials & { token: string, userId: number, name: string }
type Mark = {
  id: number
  listingId: number
  participantId: number
  userId: number
  reason: string
  confirmed: boolean
}
type Penalty = {
  id: number
  scopeType: string
  scopeId: number | null
  settingId: number
  recordedCount: number
  lifted: number
  liftReason: string | null
}
type FeatureFlag = { flagKey: string, isEnabled: boolean, description: string | null }

export const scopeTypes = ['TEAM', 'ORGANIZATION'] as const
export const gateKey = 'FEATURE_RECRUITMENT_ENABLED'
const setupRequire = createRequire(new URL('../../../../../backend/scripts/seed-e2e-data.js', import.meta.url))

export type WaiverFixture = {
  a: NoShowScope
  b: NoShowScope
  aAdmin: Actor
  bAdmin: Actor
  deputy: Actor
  target: Actor
  aMarks: Mark[]
  bMark: Mark
  bSettingId: number
  orgGrant: { waiverPermissionId: number, existingGroupId: number } | null
}

function databaseEnv(name: string): string {
  const value = process.env[name]
  if (!value) throw new Error('Set ' + name + ' for the C09-owned database')
  return value
}

export async function openFixtureDb(): Promise<FixtureDb> {
  expect(process.env.API_BASE_URL, 'C09 BE').toBe('http://localhost:8085')
  expect(process.env.BASE_URL, 'C09 FE').toBe('http://localhost:3005')
  const database = databaseEnv('E2E_DB_NAME')
  expect(database, 'C09-owned schema').toMatch(/^(mannschaft_)?c09_[a-z0-9_]+$/)
  const port = Number(databaseEnv('E2E_DB_PORT'))
  expect(port, 'C09-owned MySQL port').toBe(33308)
  // 既存 E2E シードと同じ backend/scripts の固定依存関係を使う。
  const mysql = setupRequire('mysql2/promise') as {
    createConnection(options: Record<string, string | number>): Promise<FixtureDb>
  }
  return await mysql.createConnection({
    host: '127.0.0.1',
    port,
    database,
    user: databaseEnv('E2E_DB_USER'),
    password: databaseEnv('E2E_DB_PASSWORD'),
  })
}

export async function apiData<T>(response: APIResponse): Promise<T> {
  return ((await response.json()) as { data: T }).data
}

async function api(
  request: APIRequestContext,
  actor: Actor,
  method: string,
  path: string,
  status: number,
  data?: object,
): Promise<APIResponse> {
  const response = await request.fetch(process.env.API_BASE_URL + '/api/v1' + path, {
    method,
    headers: authHeaders(actor.token),
    data,
  })
  expect(response.status(), method + ' ' + path).toBe(status)
  return response
}

export function scopePath(scope: NoShowScope): string {
  return (scope.type === 'TEAM' ? '/teams/' : '/organizations/') + scope.slug
}

async function createActor(db: FixtureDb, tag: string, label: string): Promise<NoShowCredentials & { id: number, name: string }> {
  const credentials = {
    email: tag + '-' + label + '@test.mannschaft.local',
    password: randomUUID(),
  }
  const name = tag + '-' + label
  const bcrypt = setupRequire('bcryptjs') as { hashSync(plaintext: string, rounds: number): string }
  const passwordHash = bcrypt.hashSync(credentials.password, 8).replace('$2b$', '$2a$')
  // Reuse the synthetic, encrypted name columns from the official E2E seed with this database's key.
  const [insert] = await db.execute<Result>(
    "INSERT INTO users (email, password_hash, last_name, first_name, display_name, is_searchable, "
    + "encryption_key_version, locale, timezone, status, reporting_restricted, created_at, updated_at) "
    + "SELECT ?, ?, last_name, first_name, ?, 1, encryption_key_version, 'ja', 'Asia/Tokyo', 'ACTIVE', 0, "
    + "UTC_TIMESTAMP(), UTC_TIMESTAMP() FROM users WHERE email = 'e2e-user@test.mannschaft.local'",
    [credentials.email, passwordHash, name],
  )
  expect(insert.affectedRows, 'The official E2E user seed must exist').toBe(1)
  return { ...credentials, id: insert.insertId, name }
}

async function createScope(db: FixtureDb, type: NoShowScope['type'], slug: string): Promise<NoShowScope> {
  // 公式シードと同じ独立スコープ行を作り、機能有効化と権限準備は HTTP で行う。
  const sql = type === 'TEAM'
    ? "INSERT INTO teams (slug, name, template, prefecture, city, visibility, supporter_enabled, "
      + "version, created_at, updated_at) VALUES (?, ?, 'SPORTS', '東京都', '調布市', 'PUBLIC', 1, 1, UTC_TIMESTAMP(), UTC_TIMESTAMP())"
    : "INSERT INTO organizations (slug, name, org_type, prefecture, city, visibility, hierarchy_visibility, "
      + "supporter_enabled, version, created_at, updated_at) "
      + "VALUES (?, ?, 'COMMUNITY', '東京都', '調布市', 'PUBLIC', 'FULL', 1, 1, UTC_TIMESTAMP(), UTC_TIMESTAMP())"
  const [insert] = await db.execute<Result>(sql, [slug, slug])
  expect(insert.affectedRows).toBe(1)
  return { type, slug, numericId: insert.insertId }
}

async function giveRole(
  db: FixtureDb,
  userId: number,
  role: 'SYSTEM_ADMIN' | 'ADMIN' | 'DEPUTY_ADMIN',
  grantedBy: number,
  scope?: NoShowScope,
): Promise<void> {
  const [insert] = await db.execute<Result>(
    'INSERT INTO user_roles (user_id, role_id, team_id, organization_id, granted_by, created_at, updated_at) '
    + 'SELECT ?, id, ?, ?, ?, UTC_TIMESTAMP(), UTC_TIMESTAMP() FROM roles WHERE name = ?',
    [userId, scope?.type === 'TEAM' ? scope.numericId : null,
      scope?.type === 'ORGANIZATION' ? scope.numericId : null, grantedBy, role],
  )
  expect(insert.affectedRows).toBe(1)
}

async function joinScope(db: FixtureDb, userId: number, scope: NoShowScope, invitedBy: number): Promise<void> {
  await db.execute<Result>(
    "INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, invited_by, created_at, updated_at) "
    + "VALUES (?, ?, ?, 'MEMBER', UTC_TIMESTAMP(), ?, UTC_TIMESTAMP(), UTC_TIMESTAMP())",
    [userId, scope.type, scope.numericId, invitedBy],
  )
}

async function login(
  request: APIRequestContext,
  actor: NoShowCredentials & { id: number, name: string },
): Promise<Actor> {
  const authenticated = await loginForNoShow(request, actor)
  expect(authenticated.userId).toBe(actor.id)
  return { email: actor.email, password: actor.password, name: actor.name, ...authenticated }
}

export async function createSystemActor(db: FixtureDb, request: APIRequestContext): Promise<Actor> {
  const actor = await createActor(db, 'c09-' + randomUUID().slice(0, 10), 'system')
  await giveRole(db, actor.id, 'SYSTEM_ADMIN', actor.id)
  return await login(request, actor)
}

export async function recruitmentFlag(request: APIRequestContext, system: Actor): Promise<FeatureFlag> {
  const flags = await apiData<FeatureFlag[]>(await api(request, system, 'GET', '/system-admin/feature-flags', 200))
  const flag = flags.find(item => item.flagKey === gateKey)
  expect(flag, 'Flyway recruitment feature flag').toBeDefined()
  return flag!
}

export async function changeRecruitmentFlag(
  request: APIRequestContext,
  system: Actor,
  flag: FeatureFlag,
  isEnabled: boolean,
): Promise<void> {
  await api(request, system, 'PUT', '/system-admin/feature-flags/' + gateKey, 200, {
    isEnabled,
    description: flag.description,
  })
  expect((await recruitmentFlag(request, system)).isEnabled).toBe(isEnabled)
}

export async function prepareWaiverFixture(
  db: FixtureDb,
  request: APIRequestContext,
  type: NoShowScope['type'],
  system: Actor,
  registerScope: (scope: NoShowScope, admin: Actor) => void,
  globalThreshold: 2 | 3 = 3,
): Promise<WaiverFixture> {
  const tag = 'c09-' + randomUUID().slice(0, 10)
  const a = await createScope(db, type, tag + '-a')
  const b = await createScope(db, type, tag + '-b')
  const aAdminRow = await createActor(db, tag, 'admin-a')
  const bAdminRow = await createActor(db, tag, 'admin-b')
  const deputyRow = await createActor(db, tag, 'deputy')
  const targetRow = await createActor(db, tag, 'member')

  await giveRole(db, aAdminRow.id, 'ADMIN', system.userId, a)
  await giveRole(db, bAdminRow.id, 'ADMIN', system.userId, b)
  await giveRole(db, deputyRow.id, 'DEPUTY_ADMIN', system.userId, a)
  await joinScope(db, aAdminRow.id, a, system.userId)
  await joinScope(db, bAdminRow.id, b, system.userId)
  await joinScope(db, deputyRow.id, a, system.userId)
  await joinScope(db, targetRow.id, a, system.userId)
  await joinScope(db, targetRow.id, b, system.userId)

  const aAdmin = await login(request, aAdminRow)
  registerScope(a, aAdmin)
  const bAdmin = await login(request, bAdminRow)
  registerScope(b, bAdmin)
  const deputy = await login(request, deputyRow)
  const target = await login(request, targetRow)

  const catalog = await apiData<{ id: number, name: string, adminOnlyGrantable: boolean }[]>(
    await api(request, aAdmin, 'GET', '/permissions?scopeType=' + a.type + '&scopeId=' + a.numericId, 200),
  )
  const permission = catalog.find(item => item.name === 'MANAGE_RECRUITMENT_PENALTIES')
  expect(permission?.adminOnlyGrantable).toBe(true)

  const [modules] = await db.execute<{ id: number }[]>("SELECT id FROM module_definitions WHERE slug = 'recruitment'")
  expect(modules).toHaveLength(1)
  const moduleId = modules[0]!.id
  for (const [scope, admin] of [[a, aAdmin], [b, bAdmin]] as const) {
    const modulePath = scopePath(scope) + '/modules'
    await api(request, admin, 'PATCH', modulePath + '/' + moduleId + '/toggle', 200, { moduleId, enabled: true })
    const enabled = await apiData<{ moduleSlug: string, isEnabled: boolean }[]>(
      await api(request, admin, 'GET', modulePath, 200),
    )
    expect(enabled).toContainEqual(expect.objectContaining({ moduleSlug: 'recruitment', isEnabled: true }))
  }

  // 組織は通常のグループだけを事前割当し、免除権限の作成・編集・追加割当は画面で行う。
  const isOrganization = a.type === 'ORGANIZATION'
  const initialPermission = isOrganization ? catalog.find(item => item.name === 'MANAGE_CONTENT') : permission
  expect(initialPermission?.adminOnlyGrantable).toBe(!isOrganization)
  const group = await apiData<{ id: number }>(
    await api(request, aAdmin, 'POST', scopePath(a) + '/permission-groups', 201, {
      name: tag + (isOrganization ? '-content' : '-waivers'),
      targetRole: 'DEPUTY_ADMIN',
      permissionIds: [initialPermission!.id],
    }),
  )
  await api(request, aAdmin, 'PUT', scopePath(a) + '/members/' + deputy.userId + '/permission-groups', 200, {
    groupIds: [group.id],
  })
  const orgGrant = isOrganization ? { waiverPermissionId: permission!.id, existingGroupId: group.id } : null
  expect(await activePenalties(request, target)).toEqual([])
  const setting = await apiData<{ id: number }>(await api(
    request, bAdmin, 'PUT', '/scopes/' + b.type + '/' + b.numericId + '/penalty-settings', 200,
    { isEnabled: true, applyScope: 'ALL_SCOPES', thresholdCount: globalThreshold, thresholdPeriodDays: 180, penaltyDurationDays: 30 },
  ))

  const aListings = await createNoShowFixture(request, a, aAdmin.token, target.token, target.userId, tag + '-a')
  const bListings = await createNoShowFixture(request, b, bAdmin.token, target.token, target.userId, tag + '-b')
  const mark = async (scope: NoShowScope, actor: Actor, listingId: number, participantId: number) => {
    const path = '/scopes/' + scope.type + '/' + scope.numericId + '/recruitment-listings/' + listingId
      + '/participants/' + participantId + '/no-show'
    const result = await apiData<Mark>(await api(request, actor, 'POST', path, 201))
    expect(result).toMatchObject({ listingId, participantId, userId: target.userId, confirmed: false, reason: 'ADMIN_MARKED' })
    return result
  }
  const aMarks: Mark[] = []
  for (let i = 0; i < aListings.listingIds.length; i++) {
    aMarks.push(await mark(a, aAdmin, aListings.listingIds[i]!, aListings.participantIds[i]!))
  }
  const bMark = await mark(b, bAdmin, bListings.listingId, bListings.participantId)
  const ids = [...aMarks.map(item => item.id), bMark.id]
  expect(new Set(ids).size).toBe(3)
  const [aged] = await db.execute<Result>(
    'UPDATE recruitment_no_show_records SET recorded_at = UTC_TIMESTAMP() - INTERVAL 25 HOUR '
    + 'WHERE id IN (?, ?, ?) AND user_id = ? AND confirmed = FALSE',
    [...ids, target.userId],
  )
  expect(aged.affectedRows, 'API が返した仮欠席記録3件だけを過去にする').toBe(3)

  return { a, b, aAdmin, bAdmin, deputy, target, aMarks, bMark, bSettingId: setting.id, orgGrant }
}

export async function confirmPendingFixtures(request: APIRequestContext, system: Actor): Promise<void> {
  const name = '/api/v1/system-admin/batch/recruitment-no-show-confirm-hourly/trigger?sync=true'
  await expect.poll(async () => {
    const response = await request.post(process.env.API_BASE_URL + name, { headers: authHeaders(system.token) })
    const result = await apiData<{ status: string }>(response)
    if (response.status() === 409 && result.status === 'LOCKED') return result.status
    expect(response.status(), '欠席確定バッチを同期実行する').toBe(200)
    return result.status
  }, { timeout: 325_000, intervals: [2000, 10_000, 20_000] }).toBe('COMPLETED')
}

export async function activePenalties(request: APIRequestContext, target: Actor) {
  const response = await api(request, target, 'GET', '/recruitment/penalties/me', 200)
  const history = await apiData<{ id: number, scopeType: string, active: boolean }[]>(response)
  return history.filter(item => item.active)
}

export async function penaltyRows(db: FixtureDb, fixture: WaiverFixture): Promise<Penalty[]> {
  const [rows] = await db.execute<Penalty[]>(
    'SELECT id, scope_type AS scopeType, scope_id AS scopeId, triggered_by_setting_id AS settingId, '
    + 'triggered_no_show_count AS recordedCount, lifted_at IS NOT NULL AS lifted, lift_reason AS liftReason '
    + 'FROM recruitment_user_penalties WHERE user_id = ? ORDER BY id',
    [fixture.target.userId],
  )
  return rows
}

export async function archiveAMarkedListings(db: FixtureDb, request: APIRequestContext, fixture: WaiverFixture) {
  const aListingIds = fixture.aMarks.map(mark => mark.listingId)
  const listingIds = [...aListingIds, fixture.bMark.listingId]
  expect(aListingIds).toHaveLength(2)
  expect(new Set(listingIds).size).toBe(3)

  const readListings = async () => {
    const [rows] = await db.execute<{ id: number, scopeId: number, archived: number }[]>(
      'SELECT id, scope_id AS scopeId, deleted_at IS NOT NULL AS archived '
      + 'FROM recruitment_listings WHERE scope_type = ? AND id IN (?, ?, ?) ORDER BY id',
      [fixture.a.type, ...listingIds],
    )
    return rows
  }
  const before = [
    ...aListingIds.map(id => ({ id, scopeId: fixture.a.numericId, archived: 0 })),
    { id: fixture.bMark.listingId, scopeId: fixture.b.numericId, archived: 0 },
  ].sort((left, right) => left.id - right.id)
  expect(await readListings(), '欠席記録から取得した募集IDが専用スコープA・Bに属すること').toEqual(before)

  for (const id of aListingIds) {
    await api(request, fixture.aAdmin, 'POST', '/recruitment-listings/' + id + '/archive', 204)
  }
  expect(await readListings(), 'Aの対象募集2件だけが論理削除されていること').toEqual(before.map(row => ({
    ...row,
    archived: row.scopeId === fixture.a.numericId ? 1 : 0,
  })))
}

export async function noShowFacts(db: FixtureDb, fixture: WaiverFixture) {
  const [facts] = await db.execute<{
    id: number, listingId: number, participantId: number, userId: number,
    reason: string, confirmed: number, disputed: number, disputeResolution: string | null,
    recordedAt: string, scopeType: string, scopeId: number,
  }[]>(
    'SELECT n.id, n.listing_id AS listingId, n.participant_id AS participantId, n.user_id AS userId, '
    + 'n.reason, n.confirmed, n.disputed, n.dispute_resolution AS disputeResolution, '
    + 'DATE_FORMAT(n.recorded_at, \'%Y-%m-%dT%H:%i:%s.%f\') AS recordedAt, l.scope_type AS scopeType, l.scope_id AS scopeId '
    + 'FROM recruitment_no_show_records n JOIN recruitment_listings l ON l.id = n.listing_id '
    + 'WHERE n.user_id = ? ORDER BY n.id',
    [fixture.target.userId],
  )
  return facts
}

export async function waiverLinks(db: FixtureDb, operationId: string): Promise<number[]> {
  const [links] = await db.execute<{ id: number }[]>(
    'SELECT no_show_record_id AS id FROM recruitment_no_show_waiver_records WHERE waiver_id = UUID_TO_BIN(?) ORDER BY id',
    [operationId],
  )
  return links.map(link => link.id)
}

export async function resultNotice(db: FixtureDb, fixture: WaiverFixture, targetPath: string) {
  const [notices] = await db.execute<{ id: number, body: string }[]>(
    "SELECT id, body FROM notifications WHERE user_id = ? AND notification_type = 'RECRUITMENT_WAIVER_RESULT' AND action_url = ?",
    [fixture.target.userId, targetPath],
  )
  return notices
}

export async function projectedWaiverMetadata(db: FixtureDb, fixture: WaiverFixture, operationId: string) {
  const scopeMatch = fixture.a.type === 'TEAM'
    ? 'team_id = ? AND organization_id IS NULL'
    : 'organization_id = ? AND team_id IS NULL'
  const [rows] = await db.execute<{ metadata: string }[]>(
    "SELECT CAST(metadata AS CHAR) AS metadata FROM audit_logs WHERE event_type = 'RECRUITMENT_NO_SHOW_WAIVED' "
    + 'AND user_id = ? AND target_user_id = ? AND ' + scopeMatch,
    [fixture.deputy.userId, fixture.target.userId, fixture.a.numericId],
  )
  return rows
    .map(row => JSON.parse(row.metadata) as Record<string, unknown>)
    .filter(metadata => metadata.operationId === operationId)
}

export async function cleanUpScope(request: APIRequestContext, scope: NoShowScope, actor: Actor): Promise<void> {
  await api(request, actor, 'DELETE', scopePath(scope), 204)
}
