/**
 * 試練（CMP-261226-0029）: サポーターの安否確認の入口。サイドバーと個別ページの枠（layouts）を実際に描画して確かめる。
 * モックは API 境界（useApi）だけ。useRoleAccess・BaseSidebar・可視判定・表示設定・ストアは本物を通す。
 * トップなどの枠（pages/teams|organizations/[slug].vue）は tests/unit/pages/supporter-shell-sidebar-*.spec.ts で見る。
 */
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { signInForScopeRoute, warmUpScopeRoute } from '../helpers/scopeRoute'

vi.setConfig({ testTimeout: 30000 })

const { apiMock } = vi.hoisted(() => ({ apiMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))

const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default
const OrganizationSidebar = (await import('~/components/OrganizationSidebar.vue')).default
const TeamLayout = (await import('~/layouts/team.vue')).default
const OrganizationLayout = (await import('~/layouts/organization.vue')).default
const { useFeatureFlagStore } = await import('~/stores/featureFlags')
const { useTeamStore } = await import('~/stores/useTeamStore')
const { useOrganizationStore } = await import('~/stores/useOrganizationStore')

type Scope = 'team' | 'organization'
const SCOPES = ['team', 'organization'] as const
type Reply = () => Promise<unknown>
const fail = (status: number): Reply => () => Promise.reject(Object.assign(new Error(`HTTP ${status}`), { statusCode: status }))
const modules = (...slugs: string[]): Reply => () => Promise.resolve({ data: slugs.map(moduleSlug => ({ moduleSlug, isEnabled: true })) })
const policies = (features: unknown[]): Reply => () => Promise.resolve({ data: { features } })

let roleName: string | null
let replies: Record<'permissions' | 'modules' | 'policies' | 'myScopes' | 'attendance' | 'team', Reply>

beforeAll(warmUpScopeRoute, 30000)

beforeEach(() => {
  localStorage.clear()
  clearNuxtState('scope-feature-display-policies')
  roleName = 'SUPPORTER'
  replies = {
    permissions: () => Promise.resolve({ data: { roleName, permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false } }),
    modules: modules('safety_check', 'chat', 'bulletin', 'schedule', 'timeline'),
    policies: policies([]),
    myScopes: () => Promise.resolve({ data: [] }),
    attendance: () => Promise.resolve({ data: { canView: true, canRecordDaily: true, canRecordPeriod: true } }),
    team: () => Promise.resolve({ data: { numericId: 42, location: { template: 'SCHOOL' } } }),
  }
  apiMock.mockReset().mockImplementation((url: string) => {
    if (url.endsWith('/me/permissions')) return replies.permissions()
    if (url.endsWith('/modules')) return replies.modules()
    if (url.endsWith('/feature-display-policies')) return replies.policies()
    if (url === '/api/v1/me/teams' || url === '/api/v1/me/organizations') return replies.myScopes()
    if (url.endsWith('/attendance/permissions')) return replies.attendance()
    if (/\/teams\/sample$/.test(url)) return replies.team()
    return Promise.resolve({ data: [] })
  })
  const flags = useFeatureFlagStore()
  flags.closureState = 'open'
  flags.flags = { FEATURE_FAMILY_CARE_ENABLED: true }
  flags.publicLoaded = true
  useTeamStore().$reset()
  useOrganizationStore().$reset()
  signInForScopeRoute()
})

/** 取得中のままにした表示設定の要求を完了させる。要求は画面をまたいで共有されるので、失敗した試験の後にも残さない */
let finishPolicies = () => {}
afterEach(async () => {
  finishPolicies()
  finishPolicies = () => {}
  await flushPromises()
})

async function settle() {
  for (let i = 0; i < 6; i++) await flushPromises()
}
const base = (scope: Scope) => `/${scope === 'team' ? 'teams' : 'organizations'}/sample`
const DrawerStub = { name: 'Drawer', template: '<div data-testid="drawer-stub"><slot name="header" /><slot /></div>' }
const NuxtLayoutStub = { name: 'NuxtLayout', template: '<div><slot /></div>' }

async function mountSidebar(scope: Scope, extra: Record<string, unknown> = {}) {
  const wrapper = scope === 'team'
    ? await mountSuspended(TeamSidebar, { route: base(scope), props: { teamId: 'sample', roleName: 'SUPPORTER', ...extra } })
    : await mountSuspended(OrganizationSidebar, { route: base(scope), props: { orgId: 'sample', ...extra } })
  await settle()
  return wrapper
}
/** 安否確認の画面（個別ページ）の枠 */
async function mountLayout(scope: Scope) {
  const wrapper = await mountSuspended(scope === 'team' ? TeamLayout : OrganizationLayout, {
    route: `${base(scope)}/safety`,
    global: { stubs: { Drawer: DrawerStub, NuxtLayout: NuxtLayoutStub } },
  })
  await settle()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof mountSuspended>>
const links = (wrapper: Wrapper) => wrapper.findAll('nav a[href]').map((a: DOMWrapper<Element>) => a.attributes('href'))
const errors = (wrapper: Wrapper) => wrapper.findAllComponents({ name: 'DashboardErrorState' })
const EMPTY = '[data-testid="scope-sidebar-empty"]'
const MENU_ERROR = '[data-testid="scope-menu-load-error"]'
const TOGGLE = '[data-testid="scope-sidebar-toggle"]'

describe.each(SCOPES)('CMP-261226-0029: %s のサポーターのメニュー', (scope) => {
  it('A-1 / A-2 / A-4 / A-5: 開いた時点で安否確認のリンクだけが、分類の見出しなしで見える', async () => {
    const wrapper = await mountSidebar(scope)
    expect(links(wrapper)).toEqual([`${base(scope)}/safety`])
    expect(wrapper.findAll('nav button')).toHaveLength(0)
    expect(wrapper.get('nav a').isVisible()).toBe(true)
    expect(wrapper.find(EMPTY).exists()).toBe(false)
  })

  it('A-5: 分類をすべて閉じた状態が端末に保存されていても見える', async () => {
    localStorage.setItem(`mannschaft:${scope}Sidebar:sample:openCategories`, '[]')
    const wrapper = await mountSidebar(scope)
    expect(wrapper.get('nav a').isVisible()).toBe(true)
  })

  it('A-8: 表示設定でサポーターに非表示なら、項目を出さず空の案内を出す（メンバー向けの設定には影響されない）', async () => {
    replies.policies = policies([{ featureKey: 'safety', memberVisible: true, supporterVisible: false }])
    const hidden = await mountSidebar(scope)
    expect(links(hidden)).toEqual([])
    expect(hidden.get(EMPTY).text()).toBe(useNuxtApp().$i18n.t('common.noAvailableMenu'))
    hidden.unmount()
    clearNuxtState('scope-feature-display-policies')
    replies.policies = policies([{ featureKey: 'safety', memberVisible: false, supporterVisible: true }])
    expect(links(await mountSidebar(scope))).toEqual([`${base(scope)}/safety`])
  })

  it('A-8: 安否確認のモジュールが無効（0件を含む）なら、項目を出さず空の案内を出す', async () => {
    for (const reply of [modules('chat'), modules()]) {
      replies.modules = reply
      const wrapper = await mountSidebar(scope)
      expect(links(wrapper)).toEqual([])
      expect(wrapper.find(EMPTY).exists()).toBe(true)
      wrapper.unmount()
    }
  })

  it('A-8: 表示設定の読み込み中は、項目も空の案内も出さない', async () => {
    replies.policies = () => new Promise((resolve) => { finishPolicies = () => resolve({ data: { features: [] } }) })
    const wrapper = await mountSidebar(scope)
    expect(wrapper.find('nav').exists()).toBe(true)
    expect(links(wrapper)).toEqual([])
    expect(wrapper.find(EMPTY).exists()).toBe(false)
    finishPolicies()
    await settle()
    expect(links(wrapper)).toEqual([`${base(scope)}/safety`])
  })

  it('A-8 / A-9: 表示設定の取得に失敗したら、空の案内ではなくエラーを出し、再試行で項目が出る', async () => {
    replies.policies = fail(500)
    const wrapper = await mountSidebar(scope)
    expect(wrapper.find(EMPTY).exists()).toBe(false)
    expect(errors(wrapper)).toHaveLength(1)
    replies.policies = policies([])
    errors(wrapper)[0]!.vm.$emit('retry')
    await settle()
    expect(errors(wrapper)).toHaveLength(0)
    expect(links(wrapper)).toEqual([`${base(scope)}/safety`])
  })

  it.each(['permissions', 'modules'] as const)('A-9: %s の取得に失敗したら、エラーを出し、再試行で項目が出る', async (key) => {
    const ok = replies[key]
    replies[key] = fail(500)
    const wrapper = await mountSidebar(scope)
    expect(errors(wrapper)).toHaveLength(1)
    expect(wrapper.find(EMPTY).exists()).toBe(false)
    replies[key] = ok
    errors(wrapper)[0]!.vm.$emit('retry')
    await settle()
    expect(errors(wrapper)).toHaveLength(0)
    expect(links(wrapper)).toEqual([`${base(scope)}/safety`])
  })

  it('A-9: 管理メニュー用の所属一覧の取得失敗は、サポーターに出さない（メンバーには従来どおり出す）', async () => {
    replies.myScopes = fail(500)
    const supporter = await mountSidebar(scope)
    expect(supporter.find('[data-testid="scope-sidebar-admin-menu-error"]').exists()).toBe(false)
    expect(links(supporter)).toEqual([`${base(scope)}/safety`])
    supporter.unmount()
    clearNuxtState('scope-feature-display-policies')
    roleName = 'MEMBER'
    const member = await mountSidebar(scope, scope === 'team' ? { roleName: 'MEMBER' } : {})
    expect(member.find('[data-testid="scope-sidebar-admin-menu-error"]').exists()).toBe(true)
  })

  it('A-7: MEMBER には分類の見出しつきで従来の項目が出て、空の案内は出ない', async () => {
    roleName = 'MEMBER'
    const wrapper = await mountSidebar(scope, scope === 'team' ? { roleName: 'MEMBER' } : {})
    expect(wrapper.findAll('nav button').length).toBeGreaterThan(1)
    expect(links(wrapper)).toContain(`${base(scope)}/safety`)
    expect(links(wrapper)).toContain(`${base(scope)}/chat`)
    expect(wrapper.find(EMPTY).exists()).toBe(false)
  })

  it.each(['GUEST', 'SYSTEM_ADMIN', 'OWNER', null])('A-6: roleName=%s にはメニューも空の案内も出さず、モジュールも取らない', async (role) => {
    roleName = role
    const wrapper = await mountSidebar(scope)
    expect(wrapper.find('nav').exists()).toBe(false)
    expect(wrapper.find(EMPTY).exists()).toBe(false)
    expect(apiMock.mock.calls.some(([url]) => String(url).endsWith('/modules'))).toBe(false)
  })

  it('A-12: 項目はタップできる高さ（min-h-11 = 44px）を持つ', async () => {
    expect((await mountSidebar(scope)).get('nav a').classes()).toContain('min-h-11')
  })
})

describe('A-9: 学校チームの出欠権限', () => {
  const school = { teamTemplate: 'SCHOOL', teamNumericId: 42 }
  const attendanceCalls = () => apiMock.mock.calls.filter(([url]) => String(url).endsWith('/attendance/permissions')).length

  it('サポーターでは取得せず、失敗のエラーも出さない', async () => {
    replies.attendance = fail(500)
    const wrapper = await mountSidebar('team', school)
    expect(attendanceCalls()).toBe(0)
    expect(errors(wrapper)).toHaveLength(0)
    expect(links(wrapper)).toEqual(['/teams/sample/safety'])
  })

  it('A-7: メンバーでは従来どおり取得し、失敗のエラーを出す', async () => {
    roleName = 'MEMBER'
    replies.attendance = fail(500)
    const wrapper = await mountSidebar('team', { ...school, roleName: 'MEMBER' })
    expect(attendanceCalls()).toBe(1)
    expect(wrapper.find('[data-testid="school-sidebar-permission-error"]').exists()).toBe(true)
  })
})

describe.each(SCOPES)('CMP-261226-0029: 個別ページの枠（layouts、%s）', (scope) => {
  it('A-3 / A-12: 安否確認の画面で、サポーターに 44px 以上のハンバーガーと安否確認だけのメニューを出す', async () => {
    const wrapper = await mountLayout(scope)
    expect(wrapper.get(TOGGLE).classes()).toEqual(expect.arrayContaining(['min-h-11', 'min-w-11']))
    expect(links(wrapper)).toEqual([`${base(scope)}/safety`])
    expect(apiMock.mock.calls.some(([url]) => String(url).endsWith('/attendance/permissions'))).toBe(false)
  })

  it.each(['GUEST', 'SYSTEM_ADMIN', 'OWNER', null])('A-6 / A-11: roleName=%s にはハンバーガーもメニューも出さない', async (role) => {
    roleName = role
    const wrapper = await mountLayout(scope)
    expect(wrapper.find(TOGGLE).exists()).toBe(false)
    expect(wrapper.find('[data-testid="drawer-stub"]').exists()).toBe(false)
  })

  it.each(['ADMIN', 'DEPUTY_ADMIN', 'MEMBER'])('A-7: %s には従来どおりハンバーガーを出す', async (role) => {
    roleName = role
    expect((await mountLayout(scope)).find(TOGGLE).exists()).toBe(true)
  })

  it.each(['SUPPORTER', 'MEMBER', 'ADMIN'])('A-9: %s の権限の取得に失敗したら、枠にエラーと再試行を出し、再試行に成功したらハンバーガーが出る', async (role) => {
    roleName = role
    const ok = replies.permissions
    replies.permissions = fail(503)
    const wrapper = await mountLayout(scope)
    expect(wrapper.find(TOGGLE).exists()).toBe(false)
    expect(wrapper.get(MENU_ERROR).text()).toContain(useNuxtApp().$i18n.t('common.menuLoadFailed'))
    // 失敗が続く間はエラーを残す
    await wrapper.get(`${MENU_ERROR} button`).trigger('click')
    await settle()
    expect(wrapper.find(MENU_ERROR).exists()).toBe(true)
    replies.permissions = ok
    await wrapper.get(`${MENU_ERROR} button`).trigger('click')
    await settle()
    expect(wrapper.find(TOGGLE).exists()).toBe(true)
    expect(wrapper.find(MENU_ERROR).exists()).toBe(false)
  })

  it.each([401, 403, 404])('A-9 / A-11: 権限の取得が %s のスコープでは、エラーもハンバーガーも出さない（存在を漏らさない）', async (status) => {
    replies.permissions = fail(status)
    const wrapper = await mountLayout(scope)
    expect(wrapper.find(MENU_ERROR).exists()).toBe(false)
    expect(wrapper.find(TOGGLE).exists()).toBe(false)
  })

  it('A-9: 正常な未所属（roleName=null）ではエラーを出さない', async () => {
    roleName = null
    expect((await mountLayout(scope)).find(MENU_ERROR).exists()).toBe(false)
  })
})

describe('A-9: 個別ページの枠（チーム）が学校の判定のために取るチーム詳細', () => {
  it('取得に失敗しても、サポーターにはエラーを出さず安否確認を出す（メンバーには従来どおり出す）', async () => {
    replies.team = fail(500)
    const supporter = await mountLayout('team')
    expect(errors(supporter)).toHaveLength(0)
    expect(links(supporter)).toEqual(['/teams/sample/safety'])
    supporter.unmount()
    clearNuxtState('scope-feature-display-policies')
    roleName = 'MEMBER'
    expect(errors(await mountLayout('team')).length).toBeGreaterThan(0)
  })
})
