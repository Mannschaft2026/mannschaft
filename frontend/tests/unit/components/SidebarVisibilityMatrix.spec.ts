/**
 * 試練（CMP-261020-1531 PR-A1）AC-1531-01・AC-1531-07a: サイドバーの期待可視表と isSidebarItemVisible の総当たり一致。
 *
 * - 項目の定義は TeamSidebar / OrganizationSidebar を実際に描画し、BaseSidebar へ渡る categories から取る
 *   （BaseSidebar はスタブ。数値スコープ ID・学校の資格・ルートの利用可否はスタブで与える）。
 * - 期待は手書きの fixture（tests/unit/fixtures/sidebarVisibilityExpectations.ts）。定義に無い項目・表に無い項目は赤。
 * - 判定の入力（SidebarItemVisibilityContext）は BaseSidebar と同じ配線で、利用者の類型（/me/permissions の応答）から作る。
 * - 軸: ロール（類型）× { 基準, メンバーレンズ, モジュール全無効, URL ごとの利用不可, 機能の表示設定 OFF }、
 *   数値 ID（未解決・失敗・成功）、学校の資格、時給の切替、TEAM_LOYALTY_OPERATE だけの D、組織の M+BUDGET_VIEW。
 * - 許可リスト（MEMBER・DEPUTY_ADMIN・ADMIN）に無いロール（未知・null・SYSTEM_ADMIN・GUEST）は、
 *   判定材料がすべて真でも false（access の分岐より前で落とす。§3.3）。
 *   SUPPORTER は安否確認だけの例外（CMP-261226-0029。supporterAccess の付いた項目だけ true、ほかの全項目は false）。
 * - PR-A2（AC-1531-05）: クイック確認は access 'confirmable-manage'。判定の入力 canManageConfirmable は BaseSidebar と同じく
 *   useRoleAccess の規則（API の canManageConfirmable、旧 BE だけ代用の式）で作る。新 BE・旧 BE・明示 false の類型を含める。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'
import type { SidebarCategory, SidebarItem } from '~/types/sidebar'
import { isSidebarItemVisible, type SidebarItemVisibilityContext } from '~/composables/useSidebarItemVisibility'
import { featureForSidebar } from '~/constants/featureDisplay'
import { isLinkTargetOpen } from '~/constants/featureGates'
import {
  ALL_PERSONAS,
  ORGANIZATION_EXPECTATIONS,
  PERSONAS,
  TEAM_EXPECTATIONS,
  allowedPersonasOf,
  type PersonaKey,
  type SidebarExpectation,
} from '../fixtures/sidebarVisibilityExpectations'

vi.setConfig({ testTimeout: 30000 })

const { numericScopeId, adminMenuLoadError, school, closure } = vi.hoisted(() => ({
  closure: { value: 'open' as 'open' | 'closed' },
  numericScopeId: { value: 42 as number | null },
  adminMenuLoadError: { value: null as unknown },
  school: { ready: true, canView: true, canRecordPeriod: true },
}))

mockNuxtImport('useSidebarAdminMenuScope', () => () => ({
  alignedNumericScopeId: ref(numericScopeId.value),
  loadError: ref(adminMenuLoadError.value),
  retry: vi.fn(),
}))
mockNuxtImport('useAttendancePermissions', () => () => ({
  permissions: ref(null),
  loaded: ref(school.ready),
  forbidden: ref(false),
  loadFailed: ref(false),
  ready: ref(school.ready),
  canView: ref(school.canView),
  canRecordDaily: ref(false),
  canRecordPeriod: ref(school.canRecordPeriod),
  loadPermissions: vi.fn(),
}))
// 利用可否は本番と同じ判定関数（isLinkTargetOpen）で決める。機能別キーは全 ON にして、閉鎖状態だけを切り替える。
function isOpenUnder(state: 'open' | 'closed', to: string): boolean {
  return isLinkTargetOpen({ path: to.split(/[?#]/)[0]!, closure: state, enabled: () => true })
}
mockNuxtImport('useRouteAvailability', () => () => ({
  isRouteAvailable: (to: string) => isOpenUnder(closure.value, to),
  filterAvailable: <T>(items: T[]) => items,
}))

const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default
const OrganizationSidebar = (await import('~/components/OrganizationSidebar.vue')).default

type Scope = 'team' | 'organization'
const BaseSidebarStub = { name: 'BaseSidebar', props: ['categories', 'scopeType', 'scopeId', 'memberLensActive'], template: '<div />' }

async function definitions(scope: Scope): Promise<SidebarItem[]> {
  const wrapper = scope === 'team'
    ? await mountSuspended(TeamSidebar, {
        props: { teamId: 'sample', teamTemplate: 'SCHOOL', teamNumericId: 42 },
        global: { stubs: { BaseSidebar: BaseSidebarStub } },
      })
    : await mountSuspended(OrganizationSidebar, {
        props: { orgId: 'sample' },
        global: { stubs: { BaseSidebar: BaseSidebarStub } },
      })
  const categories = wrapper.findComponent({ name: 'BaseSidebar' }).props('categories') as SidebarCategory[]
  return categories.flatMap(category => category.items)
}

function linkOf(scope: Scope, item: SidebarItem): string | null {
  if (item.absolutePath !== undefined) return item.absolutePath
  if (item.path === '') return null
  return `/${scope === 'team' ? 'teams' : 'organizations'}/sample/${item.path}`
}

const ALL_TRUE_PERMISSIONS = (_permission: string) => true

/**
 * BaseSidebar と同じ配線で判定の入力を作る（useRoleAccess の算出規則に従う）。
 * stress=true は判定材料をすべて真にする（許可リストが access の分岐より前にあることの検査用）。
 */
function sidebarContext(scope: Scope, key: PersonaKey, overrides: Partial<SidebarItemVisibilityContext> = {}, stress = false): SidebarItemVisibilityContext {
  const persona = PERSONAS[key]
  const roleName = persona.roleName
  const permissions: readonly string[] = persona.permissions
  const can = stress ? ALL_TRUE_PERMISSIONS : (permission: string) => permissions.includes(permission)
  const isScopeAdmin = stress || ('scopeAdmin' in persona ? persona.scopeAdmin : roleName === 'ADMIN')
  const isAdmin = stress || roleName === 'ADMIN'
  const isAdminOrDeputy = stress || isAdmin || roleName === 'DEPUTY_ADMIN'
  const canManageScope = stress || ('scopeAdminOrDeputy' in persona ? persona.scopeAdminOrDeputy : (roleName === 'ADMIN' || roleName === 'DEPUTY_ADMIN'))
  // useLoyaltyStaffAccess: チームだけ roleName を渡す（組織は null）
  const loyaltyRole = scope === 'team' ? roleName : null
  const loyaltyAllowed = stress || isScopeAdmin || (loyaltyRole === 'DEPUTY_ADMIN' && can('TEAM_LOYALTY_OPERATE'))
  // クイック確認の資格（AC-1531-05）: API の canManageConfirmable をそのまま使い、値の無い旧 BE だけ代用の式
  const canManageConfirmable = stress || ('canManageConfirmable' in persona
    ? persona.canManageConfirmable
    : (isScopeAdmin || (roleName === 'DEPUTY_ADMIN' && can('SEND_NOTIFICATION'))))
  return {
    scopeType: scope,
    roleName,
    isScopeAdmin,
    isAdmin,
    isAdminOrDeputy,
    canManageScope,
    can,
    enabledModuleSlugs: new Set(MODULES),
    memberLensActive: false,
    deputyHourlyRateViewEnabled: stress || ('deputyHourlyRateViewEnabled' in persona ? persona.deputyHourlyRateViewEnabled : false),
    loyaltyAllowed,
    canManageConfirmable,
    isFeatureVisible: () => true,
    isRouteAvailable: () => true,
    linkTo: item => linkOf(scope, item),
    ...overrides,
  } as SidebarItemVisibilityContext
}

const EXPECTATIONS: Record<Scope, readonly SidebarExpectation[]> = { team: TEAM_EXPECTATIONS, organization: ORGANIZATION_EXPECTATIONS }
const MODULES = [...new Set([...TEAM_EXPECTATIONS, ...ORGANIZATION_EXPECTATIONS].flatMap(e => (e.moduleSlug === null ? [] : [e.moduleSlug])))]

function byLabel(items: readonly SidebarItem[]): Map<string, SidebarItem> {
  return new Map(items.map(item => [item.labelKey, item]))
}

beforeEach(() => {
  closure.value = 'open'
  numericScopeId.value = 42
  adminMenuLoadError.value = null
  school.ready = true
  school.canView = true
  school.canRecordPeriod = true
})

describe.each(['team', 'organization'] as const)('AC-1531-01: %s の期待可視表と定義・判定が総当たりで一致する', (scope) => {
  it('AC-1531-01: 定義の項目集合と期待表の項目集合が一致する（表に無い項目・定義の欠落は赤。labelKey は一意）', async () => {
    const items = await definitions(scope)
    const labels = items.map(item => item.labelKey)
    expect(new Set(labels).size, `labelKey の重複: ${labels.join(', ')}`).toBe(labels.length)
    expect([...labels].sort()).toEqual(EXPECTATIONS[scope].map(e => e.labelKey).sort())
    expect(items).toHaveLength(scope === 'team' ? 60 : 61)
    const defs = byLabel(items)
    const moduleMismatches = EXPECTATIONS[scope]
      .filter(e => defs.get(e.labelKey) !== undefined && defs.get(e.labelKey)!.moduleSlug !== e.moduleSlug)
      .map(e => `${e.labelKey}: 定義=${defs.get(e.labelKey)!.moduleSlug} 期待=${e.moduleSlug}`)
    expect(moduleMismatches).toEqual([])
  })

  it('求人管理はチーム管理者と権限を持つ副管理者だけに表示する', async () => {
    if (scope !== 'team') return
    const item = byLabel(await definitions(scope)).get('jobmatching.list.teamTitle')!
    expect(item).toBeDefined()
    for (const persona of ALL_PERSONAS) {
      const can = (permission: string) => permission === 'jobs.manage'
      expect(isSidebarItemVisible(item, sidebarContext(scope, persona, { can })), persona)
        .toBe(persona === 'A' || PERSONAS[persona].roleName === 'DEPUTY_ADMIN')
    }
  })

  it('AC-1531-05: クイック確認の項目は access \'confirmable-manage\'（BE の判定値で出す）で、モジュールを持たない', async () => {
    const defs = byLabel(await definitions(scope))
    const label = scope === 'team' ? 'teamSidebar.item.confirmableNotifications' : 'orgSidebar.confirmableNotifications'
    const item = defs.get(label)
    expect(item).toBeDefined()
    expect({ access: item!.access, moduleSlug: item!.moduleSlug, path: item!.path })
      .toEqual({ access: 'confirmable-manage', moduleSlug: null, path: 'settings/confirmable-notifications' })
  })

  it('AC-1531-05: クイック確認は資格だけで決まる（新 BE は D-=true・M+N=false・A=true・X=false、旧 BE は D-=false、明示 false は上書きしない）', async () => {
    const defs = byLabel(await definitions(scope))
    const item = defs.get(scope === 'team' ? 'teamSidebar.item.confirmableNotifications' : 'orgSidebar.confirmableNotifications')!
    const visible = (persona: PersonaKey) => isSidebarItemVisible(item, sidebarContext(scope, persona))
    expect({
      A: visible('A'), 'D-': visible('D-'), 'M+N': visible('M+N'), X: visible('X'),
      'D-old': visible('D-old'), 'D+N-old': visible('D+N-old'), 'M+N-old': visible('M+N-old'), 'D+N-false': visible('D+N-false'),
    }).toEqual({
      A: true, 'D-': true, 'M+N': false, X: false,
      'D-old': false, 'D+N-old': true, 'M+N-old': false, 'D+N-false': false,
    })
    // 資格が true でも、ロールの段（requiredRole）で代用しない: DEPUTY の段にいても資格 false なら出さない
    expect(isSidebarItemVisible(item, sidebarContext(scope, 'D-', { canManageConfirmable: false } as Partial<SidebarItemVisibilityContext>))).toBe(false)
    // サイドバーはレンズを最終の表示に加える
    expect(isSidebarItemVisible(item, sidebarContext(scope, 'A', { memberLensActive: true }))).toBe(false)
  })

  it('AC-1531-01: 基準の状態で、全項目 × 全類型の可視が期待表と一致する', async () => {
    const defs = byLabel(await definitions(scope))
    const mismatches: string[] = []
    for (const expectation of EXPECTATIONS[scope]) {
      const item = defs.get(expectation.labelKey)
      if (item === undefined) { mismatches.push(`${expectation.labelKey}: 定義が無い`); continue }
      const allowed = allowedPersonasOf(expectation)
      for (const persona of ALL_PERSONAS) {
        const actual = isSidebarItemVisible(item, sidebarContext(scope, persona))
        if (actual !== allowed.has(persona)) mismatches.push(`${expectation.labelKey} × ${persona}: 実際=${actual} 期待=${allowed.has(persona)}`)
      }
    }
    expect(mismatches).toEqual([])
  })

  it('AC-1531-01: メンバーレンズ中は一般項目（MEMBER_UP）だけを残し、管理項目・個別判定の項目は全類型で出さない', async () => {
    const defs = byLabel(await definitions(scope))
    const mismatches: string[] = []
    for (const expectation of EXPECTATIONS[scope]) {
      const item = defs.get(expectation.labelKey)
      if (item === undefined) { mismatches.push(`${expectation.labelKey}: 定義が無い`); continue }
      const allowed = expectation.visibleTo === 'MEMBER_UP' ? allowedPersonasOf(expectation) : new Set<PersonaKey>()
      for (const persona of ALL_PERSONAS) {
        const actual = isSidebarItemVisible(item, sidebarContext(scope, persona, { memberLensActive: true }))
        if (actual !== allowed.has(persona)) mismatches.push(`${expectation.labelKey} × ${persona}（レンズ）: 実際=${actual} 期待=${allowed.has(persona)}`)
      }
    }
    expect(mismatches).toEqual([])
  })

  it('AC-1531-01: モジュールが全無効なら、モジュールを持つ項目は全類型で出さず、持たない項目は基準のまま', async () => {
    const defs = byLabel(await definitions(scope))
    const mismatches: string[] = []
    for (const expectation of EXPECTATIONS[scope]) {
      const item = defs.get(expectation.labelKey)
      if (item === undefined) { mismatches.push(`${expectation.labelKey}: 定義が無い`); continue }
      const allowed = expectation.moduleSlug === null ? allowedPersonasOf(expectation) : new Set<PersonaKey>()
      for (const persona of ALL_PERSONAS) {
        const actual = isSidebarItemVisible(item, sidebarContext(scope, persona, { enabledModuleSlugs: new Set() }))
        if (actual !== allowed.has(persona)) mismatches.push(`${expectation.labelKey} × ${persona}（モジュール無効）: 実際=${actual} 期待=${allowed.has(persona)}`)
      }
    }
    expect(mismatches).toEqual([])
  })

  it('AC-1531-01: 項目のリンク先だけが利用不可（閉鎖・機能別キー OFF）なら、その項目は全類型で出さない（タブ遷移項目は対象外）', async () => {
    const defs = byLabel(await definitions(scope))
    const mismatches: string[] = []
    for (const expectation of EXPECTATIONS[scope]) {
      const item = defs.get(expectation.labelKey)
      if (item === undefined) { mismatches.push(`${expectation.labelKey}: 定義が無い`); continue }
      const link = linkOf(scope, item)
      const allowed = link === null ? allowedPersonasOf(expectation) : new Set<PersonaKey>()
      for (const persona of ALL_PERSONAS) {
        const actual = isSidebarItemVisible(item, sidebarContext(scope, persona, { isRouteAvailable: to => to !== link }))
        if (actual !== allowed.has(persona)) mismatches.push(`${expectation.labelKey} × ${persona}（URL 利用不可）: 実際=${actual} 期待=${allowed.has(persona)}`)
      }
    }
    expect(mismatches).toEqual([])
  })

  it("AC-1531-01: 全体が閉鎖中（closureState='closed'）なら、範囲外の画面の項目は全類型で出さず、範囲内の項目は基準のまま（全項目）", async () => {
    const all = await definitions(scope)
    expect(all).toHaveLength(scope === 'team' ? 60 : 61)
    closure.value = 'closed'
    const defs = byLabel(all)
    // 閉鎖中に描画した定義（共通定義の /admin/* は定義の段階でも絞られる）
    const closedDefs = byLabel(await definitions(scope))
    const mismatches: string[] = []
    for (const expectation of EXPECTATIONS[scope]) {
      const item = defs.get(expectation.labelKey)
      if (item === undefined) { mismatches.push(`${expectation.labelKey}: 定義が無い`); continue }
      const allowed = expectation.closedByScope === true ? new Set<PersonaKey>() : allowedPersonasOf(expectation)
      for (const persona of ALL_PERSONAS) {
        const context = sidebarContext(scope, persona, { isRouteAvailable: to => isOpenUnder('closed', to) })
        const actual = isSidebarItemVisible(item, context)
        if (actual !== allowed.has(persona)) mismatches.push(`${expectation.labelKey} × ${persona}（全体閉鎖）: 実際=${actual} 期待=${allowed.has(persona)}`)
        const rendered = closedDefs.get(expectation.labelKey)
        const shown = rendered !== undefined && isSidebarItemVisible(rendered, context)
        if (shown !== allowed.has(persona)) mismatches.push(`${expectation.labelKey} × ${persona}（全体閉鎖・描画時の定義）: 実際=${shown} 期待=${allowed.has(persona)}`)
      }
    }
    expect(mismatches).toEqual([])
  })

  it('AC-1531-01: 機能の表示設定で非表示の機能は、一般項目では全類型で出さない（設定の対象外の一般項目は基準のまま）', async () => {
    const defs = byLabel(await definitions(scope))
    const mismatches: string[] = []
    for (const expectation of EXPECTATIONS[scope].filter(e => e.visibleTo === 'MEMBER_UP')) {
      const item = defs.get(expectation.labelKey)
      if (item === undefined) { mismatches.push(`${expectation.labelKey}: 定義が無い`); continue }
      const governed = item.absolutePath === undefined && featureForSidebar(item.path, scope) !== undefined
      const allowed = governed ? new Set<PersonaKey>() : allowedPersonasOf(expectation)
      for (const persona of ALL_PERSONAS) {
        const actual = isSidebarItemVisible(item, sidebarContext(scope, persona, { isFeatureVisible: feature => feature === undefined }))
        if (actual !== allowed.has(persona)) mismatches.push(`${expectation.labelKey} × ${persona}（機能非表示）: 実際=${actual} 期待=${allowed.has(persona)}`)
      }
    }
    expect(mismatches).toEqual([])
  })

  it('AC-1531-01: 許可リストに無いロール（未知・null・SYSTEM_ADMIN・GUEST）は、判定材料がすべて真でも全項目 false（access の分岐より前で落とす）', async () => {
    const items = await definitions(scope)
    const outsiders: PersonaKey[] = ['UNKNOWN', 'X', 'SA', 'SA+', 'G']
    const leaked: string[] = []
    for (const persona of outsiders) {
      for (const item of items) {
        if (isSidebarItemVisible(item, sidebarContext(scope, persona, {}, true))) leaked.push(`${item.labelKey} × ${persona}`)
        if (isSidebarItemVisible(item, sidebarContext(scope, persona, { memberLensActive: true }, true))) leaked.push(`${item.labelKey} × ${persona}（レンズ）`)
      }
    }
    expect(leaked).toEqual([])
  })

  it('AC-1531-01 / 0029 A-4: SUPPORTER は、判定材料がすべて真でも安否確認だけ true（ほかの全項目は false）', async () => {
    const items = await definitions(scope)
    const safety = scope === 'team' ? 'teamSidebar.item.safety_check' : 'orgSidebar.safety'
    for (const memberLensActive of [false, true]) {
      const visible = items.filter(item => isSidebarItemVisible(item, sidebarContext(scope, 'S', { memberLensActive }, true)))
      expect(visible.map(item => item.labelKey), `レンズ=${memberLensActive}`).toEqual([safety])
    }
  })

  it('0029 A-4: supporterAccess を持つ項目定義は安否確認だけ', async () => {
    const items = await definitions(scope)
    expect(items.filter(item => item.supporterAccess !== undefined).map(item => item.labelKey))
      .toEqual([scope === 'team' ? 'teamSidebar.item.safety_check' : 'orgSidebar.safety'])
  })
})

describe('AC-1531-01: 数値スコープ ID・学校の資格の軸', () => {
  it.each([
    { label: '未解決', loadError: null },
    { label: '解決失敗', loadError: new Error('offline') },
  ])('AC-1531-01 / AC-1531-07a: 数値 ID が$label の間は、数値 ID で動く項目が定義に現れない（チーム・組織とも）', async ({ loadError }) => {
    numericScopeId.value = null
    adminMenuLoadError.value = loadError
    for (const scope of ['team', 'organization'] as const) {
      const labels = (await definitions(scope)).map(item => item.labelKey).sort()
      expect(labels, scope).toEqual(EXPECTATIONS[scope].filter(e => e.numeric !== true).map(e => e.labelKey).sort())
    }
  })

  it('AC-1531-01: 学校の資格が時限記録だけなら学校の項目は時限出欠だけ、資格の取得前は学校の項目を出さない', async () => {
    school.canView = false
    const periodOnly = (await definitions('team')).map(item => item.labelKey).filter(label => label.startsWith('school.'))
    expect(periodOnly).toEqual(['school.attendance.period.title'])
    school.ready = false
    const notReady = (await definitions('team')).map(item => item.labelKey).filter(label => label.startsWith('school.'))
    expect(notReady).toEqual([])
  })
})

describe('AC-1531-07a: 空・null', () => {
  it.each(['team', 'organization'] as const)('AC-1531-07a: %s で permissions が空の MEMBER には、個別判定（access）の項目が 1 つも出ない', async (scope) => {
    const items = await definitions(scope)
    const visible = items.filter(item => item.access !== undefined && isSidebarItemVisible(item, sidebarContext(scope, 'M'))).map(item => item.labelKey)
    expect(visible).toEqual([])
  })

  it.each(['team', 'organization'] as const)('AC-1531-07a: %s で未知のロール・roleName=null には全項目 false', async (scope) => {
    const items = await definitions(scope)
    for (const persona of ['UNKNOWN', 'X'] as const) {
      expect(items.filter(item => isSidebarItemVisible(item, sidebarContext(scope, persona))).map(item => item.labelKey), persona).toEqual([])
    }
  })

  it('AC-1531-07a: 数値 ID の解決前でも、組織のシフト予算（数値 ID 不要）は M+BUDGET_VIEW に出る', async () => {
    numericScopeId.value = null
    const items = byLabel(await definitions('organization'))
    const shiftBudget = items.get('admin.quickLinks.shiftBudget')
    expect(shiftBudget).toBeDefined()
    expect(isSidebarItemVisible(shiftBudget!, sidebarContext('organization', 'M+B'))).toBe(true)
    expect(isSidebarItemVisible(shiftBudget!, sidebarContext('organization', 'M'))).toBe(false)
  })

  it.each(['team', 'organization'] as const)('AC-1531-07a: %s で権限グループが空の DEPUTY_ADMIN（新 BE）は、委任なしの DEPUTY_ADMIN（旧 BE）と同じ結果', async (scope) => {
    const items = await definitions(scope)
    const visibleTo = (persona: PersonaKey) => items.filter(item => isSidebarItemVisible(item, sidebarContext(scope, persona))).map(item => item.labelKey)
    expect(visibleTo('D0')).toEqual(visibleTo('D-'))
  })
})
