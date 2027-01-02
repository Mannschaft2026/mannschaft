/**
 * 試練（CMP-261020-1531 PR-A1）: サイドバーを実際に描画して、ロールごとの項目・導線の資格・API 回数を固定する。
 *
 * モックは API 境界（useApi）だけ。useRoleAccess・BaseSidebar・可視判定・共通定義・ストアは本物を通す。
 *
 * - AC-1531-02: MEMBER の TeamSidebar の a[href] と遷移ボタン（カテゴリの開閉ボタンは数えない）が期待集合と一致する。
 *   MANAGE_CONTENT・SEND_NOTIFICATION 付きの MEMBER にも管理系の項目を出さない。
 * - AC-1531-04: 掲示板カテゴリの資格は ADMIN と MANAGE_CONTENT 委任の DEPUTY_ADMIN だけ。チーム／組織サイドバー・設定ハブで一致。
 *   陰性条件（モジュール無効・レンズ・URL の利用不可・数値 ID 未解決）はそれぞれ独立に検証する。全体の closed では表示する（既存維持）。
 * - AC-1531-06: 組織の支払い管理は ADMIN にだけ出す。payment が無効なら出さない。
 * - AC-1531-17: サイドバー 1 部品の mount あたりの API 回数が変更前と同じ。表示項目の数で回数が変わらない（維持の検査）。
 * - AC-1531-05（PR-A2）: クイック確認の資格は /me/permissions の canManageConfirmable（BE の判定値）。チーム・組織のサイドバーで
 *   新 BE は D-=true・M+N=false・A=true・X=false、旧 BE（値なし）は D-=false。明示的な false は代用の式で上書きしない。
 *   サイドバーだけ最終の表示にメンバーレンズを加える。判定値を足しても /me/permissions の回数は増えない（AC-1531-17）。
 */
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import type { SidebarItem } from '~/types/sidebar'
import { isSidebarItemVisible, type SidebarItemVisibilityContext } from '~/composables/useSidebarItemVisibility'
import { getScopeAdminMenuItems } from '~/composables/useScopeAdminMenuItems'
import { scopeRouteMountOptions, warmUpScopeRoute } from '../helpers/scopeRoute'

vi.setConfig({ testTimeout: 30000 })

const { apiMock } = vi.hoisted(() => ({ apiMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))

const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default
const OrganizationSidebar = (await import('~/components/OrganizationSidebar.vue')).default
const AdminSettingsHub = (await import('~/components/admin/AdminSettingsHub.vue')).default
const { useFeatureFlagStore } = await import('~/stores/featureFlags')
const { useTeamStore } = await import('~/stores/useTeamStore')
const { useOrganizationStore } = await import('~/stores/useOrganizationStore')

type Scope = 'team' | 'organization'
interface PermissionResponse { roleName: string | null, permissions?: string[], scopeAdmin?: boolean, scopeAdminOrDeputy?: boolean, canManageConfirmable?: boolean }

/** サイドバーの項目が参照する全モジュール */
const ALL_MODULES = [
  'chat', 'bulletin', 'schedule', 'shift', 'timetable', 'member_intro', 'circular', 'safety_check', 'todo', 'workflow', 'survey',
  'voting', 'budget', 'payment', 'ad_display', 'repair_longterm_plan', 'equipment', 'parking', 'digital_signage', 'file_sharing',
  'analytics', 'audit_log', 'timeline', 'blog_cms', 'form', 'committee', 'resident_register', 'tournament', 'direct_mail',
]
/** 機能別キー（GATE_ROUTE_MAP）はすべて ON（閉鎖・機能ゲートは別の検査で見る） */
const ALL_GATES = Object.fromEntries([
  'FEATURE_BILLING_PAYMENT_ENABLED', 'FEATURE_FACILITY_ENABLED', 'FEATURE_FAMILY_CARE_ENABLED', 'FEATURE_GAMIFICATION_ENABLED',
  'FEATURE_GDPR_DISCLOSURE_ENABLED', 'FEATURE_MARKET_ENABLED', 'FEATURE_MATCHING_ENABLED', 'FEATURE_MODERATION_INCIDENT_ENABLED',
  'FEATURE_PROMOTION_ENABLED', 'FEATURE_PROPERTY_REPAIRPLAN_ENABLED', 'FEATURE_RECRUITMENT_ENABLED', 'FEATURE_SHIFT_ENABLED',
  'FEATURE_SKILL_RESUME_ENABLED', 'FEATURE_SUCCESSION_PROXY_ENABLED', 'FEATURE_TRANSLATION_SEARCH_ENABLED',
  'FEATURE_WEBHOOK_SYNC_ENABLED', 'FEATURE_WORKFLOW_FORMS_ENABLED',
].map(key => [key, true]))

let permission: PermissionResponse | Error
let modules: string[]
let myScopesSlug: string

function installApi() {
  apiMock.mockReset().mockImplementation((url: string) => {
    if (url.endsWith('/me/permissions')) {
      if (permission instanceof Error) return Promise.reject(permission)
      return Promise.resolve({ data: { permissions: [], ...permission } })
    }
    if (url.endsWith('/modules')) return Promise.resolve({ data: modules.map(moduleSlug => ({ moduleSlug, isEnabled: true })) })
    if (url === '/api/v1/me/teams') return Promise.resolve({ data: [{ id: 42, slug: myScopesSlug, name: 'S', nickname1: null, iconUrl: null, role: 'ADMIN', template: 'x', memberCount: 1 }] })
    if (url === '/api/v1/me/organizations') return Promise.resolve({ data: [{ id: 7, slug: myScopesSlug, name: 'S', nickname1: null, iconUrl: null, role: 'ADMIN', orgType: 'x', memberCount: 1 }] })
    if (url.endsWith('/feature-display-policies')) return Promise.resolve({ data: { features: [] } })
    if (url.endsWith('/shift-settings')) return Promise.resolve({ deputyHourlyRateViewEnabled: false })
    if (url.endsWith('/attendance/permissions')) return Promise.resolve({ data: { canView: true, canRecordDaily: false, canRecordPeriod: false } })
    return Promise.resolve({ data: [] })
  })
}

beforeAll(warmUpScopeRoute, 30000)

beforeEach(() => {
  localStorage.clear()
  clearNuxtState('scope-feature-display-policies')
  permission = { roleName: 'MEMBER', scopeAdmin: false, scopeAdminOrDeputy: false }
  modules = ALL_MODULES
  myScopesSlug = 'sample'
  installApi()
  const flags = useFeatureFlagStore()
  flags.closureState = 'open'
  flags.flags = { ...ALL_GATES }
  flags.publicLoaded = true
  useTeamStore().$reset()
  useOrganizationStore().$reset()
})

async function settle() {
  for (let i = 0; i < 6; i++) await flushPromises()
}

interface SidebarOptions { memberLensActive?: boolean, teamTemplate?: string, teamNumericId?: number }

async function mountSidebar(scope: Scope, options: SidebarOptions = {}) {
  const routeOptions = scopeRouteMountOptions(scope, 'sample')
  const wrapper = scope === 'team'
    ? await mountSuspended(TeamSidebar, { ...routeOptions, props: { teamId: 'sample', ...options } })
    : await mountSuspended(OrganizationSidebar, { ...routeOptions, props: { orgId: 'sample', memberLensActive: options.memberLensActive } })
  await settle()
  return wrapper
}

async function mountHub(scope: Scope) {
  const wrapper = await mountSuspended(AdminSettingsHub, { ...scopeRouteMountOptions(scope, 'sample'), props: { scopeType: scope, slug: 'sample' } })
  await settle()
  return wrapper
}

type Wrapper = Awaited<ReturnType<typeof mountSidebar>>

function hrefs(wrapper: Wrapper): string[] {
  return wrapper.findAll('nav a[href]').map(a => a.attributes('href')!).sort()
}

/** 遷移用のボタン（カテゴリの開閉ボタンはシェブロンを持つので除く）の表示文字列 */
function navigationButtons(wrapper: Wrapper): string[] {
  return wrapper.findAll('nav button')
    .filter(button => !button.find('.pi-chevron-down').exists() && !button.find('.pi-chevron-right').exists())
    .map(button => button.text().trim())
    .sort()
}

const t = (key: string) => useNuxtApp().$i18n.t(key)

const MEMBER_TEAM_LINKS = [
  'announcements', 'chat', 'bulletin', 'schedule', 'shifts', 'timetable', 'duties', 'annual-plan', 'matches', 'match-analytics',
  'market', 'member-profiles', 'skills', 'circulation', 'corkboards', 'safety', 'todos', 'workflows', 'forms', 'voting', 'projects',
  'repair-plan', 'incidents', 'equipment', 'parking', 'files', 'analytics', 'league-transfers', 'guide', 'settings/billing',
].map(path => `/teams/sample/${path}`).sort()

describe('AC-1531-02: MEMBER の TeamSidebar はリンクと遷移ボタンが期待集合と一致する', () => {
  it.each([
    { label: 'MEMBER', perm: { roleName: 'MEMBER', scopeAdmin: false, scopeAdminOrDeputy: false } },
    { label: 'MANAGE_CONTENT 付き MEMBER', perm: { roleName: 'MEMBER', permissions: ['MANAGE_CONTENT'], scopeAdmin: false, scopeAdminOrDeputy: false } },
    { label: 'SEND_NOTIFICATION 付き MEMBER', perm: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: false } },
  ])('AC-1531-02: $label の a[href] と遷移ボタンは一般項目とダッシュボードだけ（管理系の項目を出さない）', async ({ perm }) => {
    permission = perm
    const wrapper = await mountSidebar('team')
    const links = hrefs(wrapper)
    // ダッシュボードはリンク（/teams/sample）でも遷移ボタンでもよい（AC-1531-14 の実装に任せる）。どちらか一方だけで出す。
    const dashboardAsLink = links.includes('/teams/sample')
    expect(links.filter(href => href !== '/teams/sample')).toEqual(MEMBER_TEAM_LINKS)
    expect(links.filter(href => href.startsWith('/admin/'))).toEqual([])
    expect(navigationButtons(wrapper)).toEqual(dashboardAsLink ? [] : [t('teamSidebar.item.dashboard')])
  })
})

const BULLETIN_CATEGORIES = '/admin/bulletin-categories?'

async function bulletinCategoriesVisibleIn(scope: Scope, where: 'sidebar' | 'hub'): Promise<boolean> {
  const wrapper = where === 'sidebar' ? await mountSidebar(scope) : await mountHub(scope)
  return wrapper.findAll('a[href]').some(a => a.attributes('href')!.startsWith(BULLETIN_CATEGORIES))
}

describe('AC-1531-04: 掲示板カテゴリの資格は ADMIN と MANAGE_CONTENT 委任の DEPUTY_ADMIN だけ（サイドバーと設定ハブで一致）', () => {
  it.each([
    { label: 'ADMIN', perm: { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true }, expected: true },
    { label: 'MANAGE_CONTENT 委任の DEPUTY_ADMIN', perm: { roleName: 'DEPUTY_ADMIN', permissions: ['MANAGE_CONTENT'], scopeAdmin: false, scopeAdminOrDeputy: true }, expected: true },
    { label: '委任なしの DEPUTY_ADMIN', perm: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: true }, expected: false },
    { label: 'MEMBER', perm: { roleName: 'MEMBER', scopeAdmin: false, scopeAdminOrDeputy: false }, expected: false },
    { label: 'MANAGE_CONTENT 付き MEMBER', perm: { roleName: 'MEMBER', permissions: ['MANAGE_CONTENT'], scopeAdmin: false, scopeAdminOrDeputy: false }, expected: false },
  ])('AC-1531-04: $label → チームのサイドバー・組織のサイドバー・チームと組織の設定ハブのすべてで $expected', async ({ perm, expected }) => {
    permission = perm
    const results = {
      teamSidebar: await bulletinCategoriesVisibleIn('team', 'sidebar'),
      organizationSidebar: await bulletinCategoriesVisibleIn('organization', 'sidebar'),
      teamHub: await bulletinCategoriesVisibleIn('team', 'hub'),
      organizationHub: await bulletinCategoriesVisibleIn('organization', 'hub'),
    }
    expect(results).toEqual({ teamSidebar: expected, organizationSidebar: expected, teamHub: expected, organizationHub: expected })
  })

  it('AC-1531-04: 全体が closed でも、掲示板カテゴリは範囲内の設定として ADMIN に出す（既存維持。サイドバー・ハブとも）', async () => {
    permission = { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true }
    useFeatureFlagStore().closureState = 'closed'
    expect(await bulletinCategoriesVisibleIn('team', 'sidebar')).toBe(true)
    expect(await bulletinCategoriesVisibleIn('organization', 'sidebar')).toBe(true)
    expect(await bulletinCategoriesVisibleIn('team', 'hub')).toBe(true)
  })

  it('AC-1531-04 陰性: bulletin モジュールが無効なら、資格のある ADMIN にも出さない（サイドバー・ハブとも）', async () => {
    permission = { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true }
    modules = ALL_MODULES.filter(slug => slug !== 'bulletin')
    expect(await bulletinCategoriesVisibleIn('team', 'sidebar')).toBe(false)
    expect(await bulletinCategoriesVisibleIn('team', 'hub')).toBe(false)
  })

  it('AC-1531-04 陰性: サイドバーでメンバーレンズが ON なら、資格のある ADMIN にも出さない', async () => {
    permission = { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true }
    const wrapper = await mountSidebar('team', { memberLensActive: true })
    expect(hrefs(wrapper).some(href => href.startsWith(BULLETIN_CATEGORIES))).toBe(false)
  })

  it('AC-1531-04 陰性: 数値スコープ ID が未解決（所属一覧に slug が無い）なら、資格のある ADMIN にも出さない', async () => {
    permission = { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true }
    myScopesSlug = 'another'
    expect(await bulletinCategoriesVisibleIn('team', 'sidebar')).toBe(false)
    expect(await bulletinCategoriesVisibleIn('team', 'hub')).toBe(false)
  })

  it('AC-1531-04: 純関数でも、陰性条件はそれぞれ単独で MANAGE_CONTENT 委任の DEPUTY_ADMIN を false にする（URL の利用不可を含む）', () => {
    const item = getScopeAdminMenuItems({ scopeType: 'team', slug: 'sample', numericScopeId: 42 }).find(i => i.key === 'bulletin-categories') as SidebarItem
    expect(item).toBeDefined()
    const link = item.absolutePath!
    const base = {
      scopeType: 'team',
      roleName: 'DEPUTY_ADMIN',
      isScopeAdmin: false,
      isAdmin: false,
      isAdminOrDeputy: true,
      canManageScope: true,
      canManageConfirmable: true,
      can: (permission: string) => permission === 'MANAGE_CONTENT',
      enabledModuleSlugs: new Set(['bulletin']),
      memberLensActive: false,
      deputyHourlyRateViewEnabled: false,
      loyaltyAllowed: false,
      isFeatureVisible: () => true,
      isRouteAvailable: () => true,
      linkTo: (i: SidebarItem) => i.absolutePath ?? null,
    } as SidebarItemVisibilityContext
    expect(isSidebarItemVisible(item, base)).toBe(true)
    expect(isSidebarItemVisible(item, { ...base, enabledModuleSlugs: new Set() })).toBe(false)
    expect(isSidebarItemVisible(item, { ...base, memberLensActive: true })).toBe(false)
    expect(isSidebarItemVisible(item, { ...base, isRouteAvailable: to => to !== link })).toBe(false)
    expect(getScopeAdminMenuItems({ scopeType: 'team', slug: 'sample', numericScopeId: null }).some(i => i.key === 'bulletin-categories')).toBe(false)
  })
})

const PAYMENTS = '/organizations/sample/payments'

describe('AC-1531-06: 組織の支払い管理は ADMIN にだけ出す', () => {
  it.each([
    { label: 'ADMIN', perm: { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true }, expected: true },
    { label: '委任なしの DEPUTY_ADMIN', perm: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: true }, expected: false },
    { label: 'RECEIPT_MANAGE 委任の DEPUTY_ADMIN', perm: { roleName: 'DEPUTY_ADMIN', permissions: ['RECEIPT_MANAGE'], scopeAdmin: false, scopeAdminOrDeputy: true }, expected: false },
    { label: 'MEMBER', perm: { roleName: 'MEMBER', scopeAdmin: false, scopeAdminOrDeputy: false }, expected: false },
  ])('AC-1531-06: $label → 支払い管理のリンク $expected', async ({ perm, expected }) => {
    permission = perm
    const wrapper = await mountSidebar('organization')
    expect(hrefs(wrapper).includes(PAYMENTS)).toBe(expected)
  })

  it('AC-1531-06: payment モジュールが無効なら ADMIN にも出さない', async () => {
    permission = { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true }
    modules = ALL_MODULES.filter(slug => slug !== 'payment')
    const wrapper = await mountSidebar('organization')
    expect(hrefs(wrapper).includes(PAYMENTS)).toBe(false)
  })
})

/** 呼ばれた API を種類ごとに数える */
function callCounts(): Record<string, number> {
  const urls = apiMock.mock.calls.map(c => String(c[0]))
  const count = (pattern: RegExp) => urls.filter(url => pattern.test(url)).length
  return {
    permissions: count(/\/me\/permissions$/),
    modules: count(/\/modules$/),
    shiftSettings: count(/\/shift-settings$/),
    schoolPermissions: count(/\/attendance\/permissions$/),
    featureDisplay: count(/\/feature-display-policies$/),
    myScopes: count(/^\/api\/v1\/me\/(teams|organizations)$/),
    total: urls.length,
  }
}

describe('AC-1531-17: サイドバー 1 部品の mount あたりの API 回数（変更前と同じ・項目数に比例しない）', () => {
  // 変更前（PR-A1 着手時の main）で採取した回数。同じロール・同じキャッシュ状態（ストアと状態を毎回初期化）で比べる。
  it.each([
    { label: 'チーム ADMIN', scope: 'team' as const, perm: { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true }, expected: { permissions: 1, modules: 1, shiftSettings: 0, schoolPermissions: 0, featureDisplay: 1, myScopes: 1 } },
    { label: 'チーム 委任なしの DEPUTY_ADMIN', scope: 'team' as const, perm: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: true }, expected: { permissions: 1, modules: 1, shiftSettings: 1, schoolPermissions: 0, featureDisplay: 1, myScopes: 1 } },
    { label: 'チーム MEMBER', scope: 'team' as const, perm: { roleName: 'MEMBER', scopeAdmin: false, scopeAdminOrDeputy: false }, expected: { permissions: 1, modules: 1, shiftSettings: 0, schoolPermissions: 0, featureDisplay: 1, myScopes: 1 } },
    // CMP-261226-0029: SUPPORTER は安否確認だけの例外としてメニューを出すので、メンバーと同じ回数だけ取得する
    { label: '組織 SUPPORTER', scope: 'organization' as const, perm: { roleName: 'SUPPORTER', scopeAdmin: false, scopeAdminOrDeputy: false }, expected: { permissions: 1, modules: 1, shiftSettings: 0, schoolPermissions: 0, featureDisplay: 1, myScopes: 1 } },
    { label: 'チーム SUPPORTER', scope: 'team' as const, perm: { roleName: 'SUPPORTER', scopeAdmin: false, scopeAdminOrDeputy: false }, expected: { permissions: 1, modules: 1, shiftSettings: 0, schoolPermissions: 0, featureDisplay: 1, myScopes: 1 } },
    { label: 'チーム GUEST', scope: 'team' as const, perm: { roleName: 'GUEST', scopeAdmin: false, scopeAdminOrDeputy: false }, expected: { permissions: 1, modules: 0, shiftSettings: 0, schoolPermissions: 0, featureDisplay: 0, myScopes: 1 } },
    { label: 'チーム 未知のロール', scope: 'team' as const, perm: { roleName: 'OWNER', scopeAdmin: false, scopeAdminOrDeputy: false }, expected: { permissions: 1, modules: 0, shiftSettings: 0, schoolPermissions: 0, featureDisplay: 0, myScopes: 1 } },
    { label: 'チーム SYSTEM_ADMIN の roleName', scope: 'team' as const, perm: { roleName: 'SYSTEM_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: false }, expected: { permissions: 1, modules: 0, shiftSettings: 0, schoolPermissions: 0, featureDisplay: 0, myScopes: 1 } },
    { label: '組織 ADMIN', scope: 'organization' as const, perm: { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true }, expected: { permissions: 1, modules: 1, shiftSettings: 0, schoolPermissions: 0, featureDisplay: 1, myScopes: 1 } },
    { label: '組織 MEMBER', scope: 'organization' as const, perm: { roleName: 'MEMBER', scopeAdmin: false, scopeAdminOrDeputy: false }, expected: { permissions: 1, modules: 1, shiftSettings: 0, schoolPermissions: 0, featureDisplay: 1, myScopes: 1 } },
  ])('AC-1531-17: $label', async ({ scope, perm, expected }) => {
    permission = perm
    await mountSidebar(scope)
    const counts = callCounts()
    expect({ ...counts, total: undefined }).toEqual({ ...expected, total: undefined })
  })

  it('AC-1531-17: 権限の取得に失敗したらモジュールは取得しない（/me/permissions 1 回・モジュール 0 回）', async () => {
    permission = Object.assign(new Error('server error'), { statusCode: 500 })
    await mountSidebar('team')
    const counts = callCounts()
    expect(counts.permissions).toBe(1)
    expect(counts.modules).toBe(0)
    expect(counts.shiftSettings).toBe(0)
  })

  it('AC-1531-17: 学校テンプレートでは学校の権限を 1 回だけ取得する', async () => {
    await mountSidebar('team', { teamTemplate: 'SCHOOL', teamNumericId: 42 })
    expect(callCounts().schoolPermissions).toBe(1)
    expect(callCounts().permissions).toBe(1)
  })

  it.each([
    { label: 'チーム ADMIN', scope: 'team' as const, perm: { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true } },
    { label: 'チーム MEMBER', scope: 'team' as const, perm: { roleName: 'MEMBER', scopeAdmin: false, scopeAdminOrDeputy: false } },
    { label: '組織 ADMIN', scope: 'organization' as const, perm: { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true } },
  ])('AC-1531-17: $label で、表示項目の数（有効なモジュール数）を変えても API 呼び出しの総数は変わらない', async ({ scope, perm }) => {
    permission = perm
    modules = ALL_MODULES
    const many = await mountSidebar(scope)
    const manyLinks = hrefs(many).length
    const withAllModules = callCounts()
    many.unmount()
    installApi()
    useTeamStore().$reset()
    useOrganizationStore().$reset()
    clearNuxtState('scope-feature-display-policies')
    modules = []
    const few = await mountSidebar(scope)
    expect(hrefs(few).length).toBeLessThan(manyLinks)
    expect(callCounts()).toEqual(withAllModules)
  })
})

const confirmableLink = (scope: Scope) => `/${scope === 'team' ? 'teams' : 'organizations'}/sample/settings/confirmable-notifications`

describe('AC-1531-05: クイック確認の資格は /me/permissions の canManageConfirmable（チーム・組織のサイドバー）', () => {
  it.each([
    { label: '新 BE の ADMIN', perm: { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true, canManageConfirmable: true }, expected: true },
    { label: '新 BE の委任なしの DEPUTY_ADMIN（V216 の既定付与で true）', perm: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true }, expected: true },
    { label: '新 BE の SEND_NOTIFICATION 付き MEMBER（false。BE の送信は 403）', perm: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false }, expected: false },
    { label: '新 BE の非所属', perm: { roleName: null, scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false }, expected: false },
    { label: '新 BE の明示 false の DEPUTY_ADMIN（SEND_NOTIFICATION があっても代用の式で上書きしない）', perm: { roleName: 'DEPUTY_ADMIN', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: false }, expected: false },
    { label: '旧 BE の ADMIN', perm: { roleName: 'ADMIN' }, expected: true },
    { label: '旧 BE の SEND_NOTIFICATION を持つ DEPUTY_ADMIN', perm: { roleName: 'DEPUTY_ADMIN', permissions: ['SEND_NOTIFICATION'] }, expected: true },
    { label: '旧 BE の委任なしの DEPUTY_ADMIN（既知の制約）', perm: { roleName: 'DEPUTY_ADMIN' }, expected: false },
    { label: '旧 BE の SEND_NOTIFICATION 付き MEMBER', perm: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'] }, expected: false },
  ])('AC-1531-05: $label → チームと組織のサイドバーのクイック確認 $expected', async ({ perm, expected }) => {
    permission = perm
    const team = hrefs(await mountSidebar('team')).includes(confirmableLink('team'))
    const organization = hrefs(await mountSidebar('organization')).includes(confirmableLink('organization'))
    expect({ team, organization }).toEqual({ team: expected, organization: expected })
  })

  it('AC-1531-05: サイドバーはメンバーレンズ中、資格のある人にもクイック確認を出さない（最終の表示でレンズを加えるのはサイドバーだけ）', async () => {
    permission = { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true }
    expect(hrefs(await mountSidebar('team', { memberLensActive: true })).includes(confirmableLink('team'))).toBe(false)
    expect(hrefs(await mountSidebar('organization', { memberLensActive: true })).includes(confirmableLink('organization'))).toBe(false)
  })

  it('AC-1531-05(c): 権限の取得に失敗したら（5xx）クイック確認を出さない', async () => {
    permission = Object.assign(new Error('server error'), { statusCode: 500 })
    expect(hrefs(await mountSidebar('team')).includes(confirmableLink('team'))).toBe(false)
  })
})

describe('AC-1531-17（PR-A2）: 判定値 canManageConfirmable を足しても /me/permissions の回数は増えない', () => {
  // A2 の前（canManageConfirmable を返さない旧 BE の応答）と後（返す新 BE の応答）で、同じロール・同じキャッシュ状態の回数を比べる。
  it.each([
    { label: 'チーム 委任なしの DEPUTY_ADMIN', scope: 'team' as const, before: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: true }, after: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true } },
    { label: 'チーム ADMIN', scope: 'team' as const, before: { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true }, after: { roleName: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true, canManageConfirmable: true } },
    { label: '組織 委任なしの DEPUTY_ADMIN', scope: 'organization' as const, before: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: true }, after: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true } },
    { label: '組織 SEND_NOTIFICATION 付き MEMBER', scope: 'organization' as const, before: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: false }, after: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false } },
  ])('AC-1531-17: $label', async ({ scope, before, after }) => {
    permission = before
    const first = await mountSidebar(scope)
    const beforeCounts = callCounts()
    first.unmount()
    installApi()
    useTeamStore().$reset()
    useOrganizationStore().$reset()
    clearNuxtState('scope-feature-display-policies')
    permission = after
    await mountSidebar(scope)
    const afterCounts = callCounts()
    expect(afterCounts.permissions).toBe(1)
    expect({ ...afterCounts, total: undefined }).toEqual({ ...beforeCounts, total: undefined })
  })
})
