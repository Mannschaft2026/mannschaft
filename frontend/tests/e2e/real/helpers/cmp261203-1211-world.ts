import { execFileSync } from 'node:child_process'
import { rmSync } from 'node:fs'
import path from 'node:path'
import {
  API, RUN, ROLE_ID, apiAs, createActor, createOrg, createTeam, joinAsMember, must, readAssets, sql,
  type Actor, type ApiBody, type Scope,
} from './n1p1-world'

/**
 * シフト戦役（CMP-261203-1211 アーカイブ解除 ほか、公開通知リンク・一覧アーカイブ・再割当）実機E2E の前提データ。
 * API を使うのは前提データの作成・後始末だけ。確認対象の操作は spec 側で必ず画面から行う。
 *
 * 組織 O（予算の計上先。シフト予算の会計年度・費目・チーム割当を持つ）
 * チーム A（O に加盟）: admin(ADMIN) / depMng(DEPUTY_ADMIN・MANAGE_SHIFTS 付与) / memberA(MEMBER・1211/1210 の担当者)
 *                      / memberB(MEMBER・1214 の外される担当者)
 * チーム B（別テナント）: bAdmin(ADMIN)
 *
 * 時刻の前提（期間終了から 8 日以上過ぎた・一度も公開していない）は画面からも API からも作れないため、
 * テスト専用に作ったシフト表の行だけを SQL で直接書き換える（タイトルに TAG を含む行だけを対象にする）。
 */
export const TAG = `R${RUN}`
export const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp261203-1211-assets.json')

/** JST の暦日（yyyy-MM-dd）を基準日からずらして返す。 */
export function jstDate(offsetDays: number): string {
  const now = new Date(Date.now() + 9 * 3600_000 + offsetDays * 86_400_000)
  return now.toISOString().slice(0, 10)
}

export interface World {
  admin: Actor
  depMng: Actor
  memberA: Actor
  memberB: Actor
  bAdmin: Actor
  org: Scope
  teamA: Scope
  teamB: Scope
  positionA: number
  /** 1211/1210: 解除の主シナリオ（担当 memberA。画面から公開・アーカイブ・解除する） */
  s1: { id: number; slotId: number; title: string }
  /** 1211: 期間終了から 8 日以上過ぎた ARCHIVED（SQL で期間を過去へずらしたテスト専用データ） */
  sExpired: { id: number; title: string }
  /** 1211: 一度も公開していない ARCHIVED（SQL で状態だけ ARCHIVED にしたテスト専用データ） */
  sNever: { id: number; title: string }
  /** 1212: 一覧からアーカイブする PUBLISHED（成功系） */
  sList: { id: number; title: string }
  /** 1212: 一覧のアーカイブが失敗する（確認中に別の管理者が先にアーカイブする）PUBLISHED */
  sListFail: { id: number; title: string }
  /** 1214: 公開済みで memberB を割り当てた表 */
  s6: { id: number; slotId: number; title: string }
  /** チーム B のシフト表（他テナントの一覧に A の表が出ないことの対照） */
  sB: { id: number; title: string }
  allocationId: number
  fiscalYearId: number
  categoryId: number
  /** 枠の日付（JST の今日 + 10 日。まだ終わっていない枠） */
  slotDate: string
}

/**
 * シフト予算（F08.7）の API・画面は先行リリースの範囲外で、閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED（既定 OFF）で閉じている。
 * 「解除で予算を計上し直す」を画面と DB で確かめるため、検証用 DB でだけ実行中に ON にし、後始末で元の値へ戻す。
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

export const createdSchedules: Array<{ id: number; owner: Actor }> = []
const createdPositions: Array<{ id: number; owner: Actor }> = []
let budget: { orgId: number; owner: Actor; allocationId?: number; categoryId?: number; fiscalYearId?: number } | null = null

/** X-Organization-Id 付きの API（予算の前提作成・後始末用）。 */
async function apiOrg(actor: Actor, orgId: number, method: string, p: string, body?: unknown): Promise<{ status: number; body: ApiBody }> {
  const login = await fetch(`${API}/api/v1/auth/login`, {
    method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ email: actor.email, password: actor.password }),
  })
  if (!login.ok) throw new Error(`login ${actor.email} -> ${login.status}`)
  const token = (await login.json()).data.accessToken as string
  const res = await fetch(`${API}${p}`, {
    method,
    headers: { 'content-type': 'application/json', authorization: `Bearer ${token}`, 'X-Organization-Id': String(orgId) },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  const text = await res.text()
  let parsed: ApiBody = text
  try {
    parsed = text ? JSON.parse(text) : null
  } catch {
    parsed = text
  }
  return { status: res.status, body: parsed }
}

async function createSchedule(admin: Actor, team: Scope, title: string, start: string, end: string): Promise<number> {
  const r = await must(admin, 'POST', `/api/v1/shifts/schedules?teamId=${team.numericId}`, { title, startDate: start, endDate: end })
  createdSchedules.push({ id: r.data.id, owner: admin })
  return r.data.id as number
}

async function toAdjusting(admin: Actor, id: number): Promise<void> {
  await must(admin, 'POST', `/api/v1/shifts/schedules/${id}/transition?status=COLLECTING`)
  await must(admin, 'POST', `/api/v1/shifts/schedules/${id}/transition?status=ADJUSTING`)
}

async function createAssignedSlot(admin: Actor, scheduleId: number, positionId: number, date: string, userIds: number[]): Promise<number> {
  const slot = await must(admin, 'POST', `/api/v1/shifts/schedules/${scheduleId}/slots`, {
    slotDate: date, startTime: '09:00:00', endTime: '12:00:00', positionId, requiredCount: 2, note: null,
  })
  const slotId = slot.data.id as number
  if (userIds.length > 0) {
    await must(admin, 'PATCH', `/api/v1/shifts/slots/${slotId}/assignments`, { addUserIds: userIds, slotVersion: slot.data.version })
  }
  return slotId
}

export async function buildWorld(): Promise<World> {
  scopeFlagOriginal = sql(`SELECT is_enabled FROM feature_flags WHERE flag_key='${SCOPE_FLAG}';`)
  if (scopeFlagOriginal === '') throw new Error(`feature_flags に ${SCOPE_FLAG} が無い`)
  setScopeFlag('1')
  const admin = await createActor('c1211adm')
  const depMng = await createActor('c1211dmg')
  const memberA = await createActor('c1211mema')
  const memberB = await createActor('c1211memb')
  const bAdmin = await createActor('c1211badm')

  // 組織とチーム（台帳の逆順で消すので、組織を先に作る）
  const org = await createOrg(admin, `1211組織${TAG}`, 'PRIVATE', LEDGER)
  const teamA = await createTeam(admin, `1211チームA${TAG}`, 'PUBLIC', LEDGER)
  const teamB = await createTeam(bAdmin, `1211チームB${TAG}`, 'PUBLIC', LEDGER)
  for (const u of [depMng, memberA, memberB]) await joinAsMember('teams', admin, teamA.slug, u)
  await must(admin, 'PATCH', `/api/v1/teams/${teamA.slug}/members/${depMng.id}/role`, { roleId: ROLE_ID.DEPUTY_ADMIN })

  // MANAGE_SHIFTS 付き権限グループ（depMng 用）
  const catalog = await must(admin, 'GET', `/api/v1/permissions?scopeType=TEAM&scopeId=${teamA.numericId}`)
  const permissionId = (catalog.data as Array<{ id: number; name: string }>).find((p) => p.name === 'MANAGE_SHIFTS')?.id
  if (!permissionId) throw new Error('権限カタログに MANAGE_SHIFTS が無い')
  const group = await must(admin, 'POST', `/api/v1/teams/${teamA.slug}/permission-groups`, {
    name: `シフト管理${TAG}`, targetRole: 'DEPUTY_ADMIN', permissionIds: [permissionId],
  })
  await must(admin, 'PUT', `/api/v1/teams/${teamA.slug}/members/${depMng.id}/permission-groups`, { groupIds: [group.data.id] })

  // チーム A を組織 O に加盟させる（組織の招待をチームが承諾）
  await must(admin, 'POST', `/api/v1/organizations/${org.slug}/team-invites`, { teamSlug: teamA.slug })
  const invites = await must(admin, 'GET', `/api/v1/teams/${teamA.slug}/org-invites`)
  const invite = (invites.data as Array<{ id: string; organization?: { slug: string } }>).find((row) => row.organization?.slug === org.slug)
  if (!invite) throw new Error('組織→チームの招待が見つからない')
  await must(admin, 'POST', `/api/v1/teams/${teamA.slug}/org-invites/${invite.id}/accept`)

  const slotDate = jstDate(10)
  const monthStart = `${slotDate.slice(0, 7)}-01`
  const [y, m] = slotDate.split('-').map(Number)
  const monthEnd = new Date(Date.UTC(y!, m!, 0)).toISOString().slice(0, 10)

  // シフト予算: 会計年度・費目・チーム A の当月割当
  budget = { orgId: org.numericId, owner: admin }
  const fy = await apiOrg(admin, org.numericId, 'POST', `/api/v1/organizations/${org.numericId}/budget/fiscal-years`, {
    name: `会計年度${TAG}`, startDate: `${y}-01-01`, endDate: `${y}-12-31`,
  })
  if (fy.status !== 201) throw new Error(`会計年度作成 ${fy.status} ${JSON.stringify(fy.body)}`)
  budget.fiscalYearId = fy.body.data.id
  const cat = await apiOrg(admin, org.numericId, 'POST',
    `/api/v1/budget/fiscal-years/${fy.body.data.id}/categories?scopeId=${org.numericId}&scopeType=ORGANIZATION`,
    { fiscalYearId: fy.body.data.id, name: `人件費${TAG}`, categoryType: 'EXPENSE' })
  if (cat.status !== 201) throw new Error(`費目作成 ${cat.status} ${JSON.stringify(cat.body)}`)
  budget.categoryId = cat.body.data.id
  const alloc = await apiOrg(admin, org.numericId, 'POST', '/api/v1/shift-budget/allocations', {
    team_id: teamA.numericId, fiscal_year_id: fy.body.data.id, budget_category_id: cat.body.data.id,
    period_start: monthStart, period_end: monthEnd, allocated_amount: 1_000_000,
  })
  if (alloc.status !== 201) throw new Error(`予算割当作成 ${alloc.status} ${JSON.stringify(alloc.body)}`)
  budget.allocationId = alloc.body.data.id

  // 時給（公開時の検証 SHIFT_047 と予算計上の単価）
  for (const [u, rate] of [[memberA, 1200], [memberB, 1100]] as const) {
    await must(admin, 'POST', `/api/v1/shifts/hourly-rate?teamId=${teamA.numericId}`, { userId: u.id, hourlyRate: rate, effectiveFrom: jstDate(-30) })
  }

  const pos = await must(admin, 'POST', `/api/v1/shifts/positions?teamId=${teamA.numericId}`, { name: `受付${TAG}`, displayOrder: 1 })
  createdPositions.push({ id: pos.data.id, owner: admin })
  const positionA = pos.data.id as number

  const periodStart = jstDate(5)
  const periodEnd = jstDate(11)

  // s1: ADJUSTING まで進め、公開は画面から行う
  const s1Title = `1211解除${TAG}`
  const s1 = await createSchedule(admin, teamA, s1Title, periodStart, periodEnd)
  const s1Slot = await createAssignedSlot(admin, s1, positionA, slotDate, [memberA.id])
  await toAdjusting(admin, s1)

  // sExpired: 公開→アーカイブまで API で進め、期間だけを 8 日以上前へずらす（テスト専用データ）
  const exTitle = `1211期限切れ${TAG}`
  const sExpired = await createSchedule(admin, teamA, exTitle, periodStart, periodEnd)
  await toAdjusting(admin, sExpired)
  await must(admin, 'POST', `/api/v1/shifts/schedules/${sExpired}/transition?status=PUBLISHED`)
  await must(admin, 'POST', `/api/v1/shifts/schedules/${sExpired}/transition?status=ARCHIVED`)
  sql(`UPDATE shift_schedules SET start_date='${jstDate(-20)}', end_date='${jstDate(-14)}' WHERE id=${sExpired} AND title='${exTitle}' AND status='ARCHIVED';`)

  // sNever: 作成したまま（一度も公開していない）の表を、状態だけ ARCHIVED にする（テスト専用データ）
  const nvTitle = `1211未公開${TAG}`
  const sNever = await createSchedule(admin, teamA, nvTitle, periodStart, periodEnd)
  sql(`UPDATE shift_schedules SET status='ARCHIVED' WHERE id=${sNever} AND title='${nvTitle}' AND published_at IS NULL;`)

  // sList / sListFail: 枠なしで PUBLISHED（一覧のアーカイブ対象）
  const lTitle = `1212一覧${TAG}`
  const sList = await createSchedule(admin, teamA, lTitle, periodStart, periodEnd)
  await toAdjusting(admin, sList)
  await must(admin, 'POST', `/api/v1/shifts/schedules/${sList}/transition?status=PUBLISHED`)
  const lfTitle = `1212失敗${TAG}`
  const sListFail = await createSchedule(admin, teamA, lfTitle, periodStart, periodEnd)
  await toAdjusting(admin, sListFail)
  await must(admin, 'POST', `/api/v1/shifts/schedules/${sListFail}/transition?status=PUBLISHED`)

  // s6: memberB を割り当てて公開（公開で ToDo が作られる）
  const s6Title = `1214再割当${TAG}`
  const s6 = await createSchedule(admin, teamA, s6Title, periodStart, periodEnd)
  const s6Slot = await createAssignedSlot(admin, s6, positionA, slotDate, [memberB.id])
  await toAdjusting(admin, s6)
  await must(admin, 'POST', `/api/v1/shifts/schedules/${s6}/transition?status=PUBLISHED`)

  const sbTitle = `1211他チーム${TAG}`
  const sB = await createSchedule(bAdmin, teamB, sbTitle, periodStart, periodEnd)

  return {
    admin, depMng, memberA, memberB, bAdmin, org, teamA, teamB, positionA,
    s1: { id: s1, slotId: s1Slot, title: s1Title },
    sExpired: { id: sExpired, title: exTitle },
    sNever: { id: sNever, title: nvTitle },
    sList: { id: sList, title: lTitle },
    sListFail: { id: sListFail, title: lfTitle },
    s6: { id: s6, slotId: s6Slot, title: s6Title },
    sB: { id: sB, title: sbTitle },
    allocationId: budget.allocationId!,
    fiscalYearId: budget.fiscalYearId!,
    categoryId: budget.categoryId!,
    slotDate,
  }
}

/** 予算割当の消化額（DB の正本）。 */
export function consumedOf(allocationId: number): number {
  return Number(sql(`SELECT consumed_amount FROM shift_budget_allocations WHERE id=${allocationId};`))
}

/** 枠×利用者の ToDo（id・状態・取消理由）。 */
export function todoOf(slotId: number, userId: number): { id: number; status: string; cancelReason: string } | null {
  const row = sql(`SELECT id, status, IFNULL(cancel_reason,'NULL') FROM todos WHERE linked_shift_slot_id=${slotId} AND scope_type='PERSONAL' AND scope_id=${userId} AND deleted_at IS NULL;`)
  if (!row) return null
  const [id, status, cancelReason] = row.split('\t')
  return { id: Number(id), status: status!, cancelReason: cancelReason! }
}

/** 作成物の後始末と残件確認。失敗は文字列で返す（握りつぶさない）。 */
export async function teardownWorld(): Promise<{ failures: string[]; teams: number; schedules: number; orgs: number; allocations: number; scopeFlag: string }> {
  const failures: string[] = []
  for (const s of [...createdSchedules].reverse()) {
    const r = await apiAs(s.owner, 'DELETE', `/api/v1/shifts/schedules/${s.id}`)
    if (![200, 204, 404].includes(r.status)) failures.push(`schedule ${s.id} -> ${r.status} ${JSON.stringify(r.body)}`)
  }
  for (const p of [...createdPositions].reverse()) {
    const r = await apiAs(p.owner, 'DELETE', `/api/v1/shifts/positions/${p.id}`)
    if (![200, 204, 404].includes(r.status)) failures.push(`position ${p.id} -> ${r.status}`)
  }
  if (budget) {
    const { orgId, owner } = budget
    if (budget.allocationId) {
      const r = await apiOrg(owner, orgId, 'DELETE', `/api/v1/shift-budget/allocations/${budget.allocationId}`)
      if (![200, 204, 404].includes(r.status)) failures.push(`allocation ${budget.allocationId} -> ${r.status} ${JSON.stringify(r.body)}`)
    }
    if (budget.categoryId) {
      const r = await apiOrg(owner, orgId, 'DELETE', `/api/v1/budget/categories/${budget.categoryId}?scopeId=${orgId}&scopeType=ORGANIZATION`)
      if (![200, 204, 404].includes(r.status)) failures.push(`category ${budget.categoryId} -> ${r.status} ${JSON.stringify(r.body)}`)
    }
    if (budget.fiscalYearId) {
      const r = await apiOrg(owner, orgId, 'DELETE', `/api/v1/budget/fiscal-years/${budget.fiscalYearId}?scopeId=${orgId}&scopeType=ORGANIZATION`)
      if (![200, 204, 404].includes(r.status)) failures.push(`fiscal-year ${budget.fiscalYearId} -> ${r.status} ${JSON.stringify(r.body)}`)
    }
  }
  for (const record of [...readAssets(LEDGER)].reverse()) {
    const r = await apiAs(record.owner, 'DELETE', record.path)
    if (![200, 204, 404].includes(r.status)) failures.push(`${record.label} -> ${r.status} ${JSON.stringify(r.body)}`)
  }
  rmSync(LEDGER, { force: true })
  if (scopeFlagOriginal !== null) setScopeFlag(scopeFlagOriginal)
  const teams = Number(sql(`SELECT COUNT(*) FROM teams WHERE deleted_at IS NULL AND name LIKE '%${TAG}%';`))
  const orgs = Number(sql(`SELECT COUNT(*) FROM organizations WHERE deleted_at IS NULL AND name LIKE '%${TAG}%';`))
  const schedules = Number(sql(`SELECT COUNT(*) FROM shift_schedules WHERE deleted_at IS NULL AND title LIKE '%${TAG}%';`))
  const allocations = budget?.allocationId
    ? Number(sql(`SELECT COUNT(*) FROM shift_budget_allocations WHERE id=${budget.allocationId} AND deleted_at IS NULL;`))
    : 0
  const scopeFlag = sql(`SELECT is_enabled FROM feature_flags WHERE flag_key='${SCOPE_FLAG}';`)
  return { failures, teams, schedules, orgs, allocations, scopeFlag: scopeFlagOriginal === null || scopeFlag === scopeFlagOriginal ? 'restored' : `changed(${scopeFlag})` }
}
