import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { markRaw } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { scopeRouteMountOptions, visitScopeRoute, warmUpScopeRoute } from '../../tests/unit/helpers/scopeRoute'

const { apiMock, policyMock, handleApiErrorMock } = vi.hoisted(() => ({ apiMock: vi.fn(), policyMock: vi.fn(), handleApiErrorMock: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: handleApiErrorMock }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => url.endsWith('/feature-display-policies') ? policyMock(url, ...args) : apiMock(url, ...args) }))
const BaseSidebar = (await import('./BaseSidebar.vue')).default
const TeamSidebar = (await import('./TeamSidebar.vue')).default
const OrganizationSidebar = (await import('./OrganizationSidebar.vue')).default
const ScopePageShell = (await import('./scope/ScopePageShell.vue')).default
const { useFeatureFlagStore } = await import('~/stores/featureFlags')

beforeAll(warmUpScopeRoute, 30000)

const categories = [{ key: 'home', labelKey: 'common.menu', icon: 'pi pi-home', items: [
  { labelKey: 'common.menu', icon: 'pi pi-home', path: 'admin', moduleSlug: null, requiredRole: 'ADMIN' as const },
] }]

function permissions(roleName = 'ADMIN') {
  return { data: { roleName, permissions: [] } }
}

async function mountSidebar() {
  return await mountSuspended(BaseSidebar, {
    props: { scopeType: 'team', scopeId: 'team-a', categories },
  })
}

describe('BaseSidebar の取得状態', () => {
  beforeEach(() => {
    localStorage.clear()
    useFeatureFlagStore().flags = {}
    clearNuxtState('scope-feature-display-policies')
    policyMock.mockReset().mockResolvedValue({ data: { features: [] } })
    apiMock.mockReset()
    handleApiErrorMock.mockReset()
    apiMock.mockImplementation((url: string) => Promise.resolve(
      url.endsWith('/me/permissions') ? permissions() : { data: [] },
    ))
    // 既存の各ケースは先行リリースの閉鎖（A4-2）を開・シフトの機能別キーを ON にした状態で検証する。
    // 閉鎖中・未取得の挙動は専用ケースで切り替える。
    const featureFlags = useFeatureFlagStore()
    featureFlags.closureState = 'open'
    featureFlags.flags = { FEATURE_SHIFT_ENABLED: true }
  })

  // 先行リリース A4-2（CMP-261201-2347）: 相対パスの項目もスコープの絶対パスで閉鎖表と照合し、閉鎖中・未取得なら出さない。
  it.each(['closed', 'unknown'] as const)('閉鎖状態 %s では閉鎖先の項目を出さず、範囲内の項目は出す', async (state) => {
    useFeatureFlagStore().closureState = state
    const wrapper = await mountSuspended(BaseSidebar, { props: { scopeType: 'team', scopeId: 'team-closure', categories: [{ key: 'home', labelKey: 'common.menu', icon: '', items: [
      { labelKey: 'common.menu', icon: '', path: 'events', moduleSlug: null, requiredRole: 'ADMIN' as const },
      { labelKey: 'common.cancel', icon: '', path: 'admin', moduleSlug: null, requiredRole: 'ADMIN' as const },
    ] }] } })
    await flushPromises()
    expect(wrapper.find('a[href="/teams/team-closure/events"]').exists()).toBe(false)
    expect(wrapper.find('a[href="/teams/team-closure/admin"]').exists()).toBe(true)
  })

  it('(AC-2) 閉鎖が開なら閉鎖先の項目も従来どおり出す', async () => {
    const wrapper = await mountSuspended(BaseSidebar, { props: { scopeType: 'team', scopeId: 'team-open', categories: [{ key: 'home', labelKey: 'common.menu', icon: '', items: [
      { labelKey: 'common.menu', icon: '', path: 'events', moduleSlug: null, requiredRole: 'ADMIN' as const },
    ] }] } })
    await flushPromises()
    expect(wrapper.find('a[href="/teams/team-open/events"]').exists()).toBe(true)
  })

  it('機能別キーは項目に手書きせずパスから解決する（シフト OFF ならシフト設定を出さない）', async () => {
    useFeatureFlagStore().flags = { FEATURE_SHIFT_ENABLED: false }
    const wrapper = await mountSuspended(BaseSidebar, { props: { scopeType: 'team', scopeId: 'team-gate', categories: [{ key: 'settings', labelKey: 'common.menu', icon: '', items: [
      { labelKey: 'common.menu', icon: '', path: 'shifts', moduleSlug: null, requiredRole: 'ADMIN' as const },
      { labelKey: 'common.cancel', icon: '', path: 'admin', moduleSlug: null, requiredRole: 'ADMIN' as const },
    ] }] } })
    await flushPromises()
    expect(wrapper.find('a[href="/teams/team-gate/shifts"]').exists()).toBe(false)
    expect(wrapper.find('a[href="/teams/team-gate/admin"]').exists()).toBe(true)
  })

  it.each(['MEMBER', 'SUPPORTER', 'ADMIN'])('%sの一般項目は既存権限と表示policyのANDを維持する', async role => {
    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions') ? permissions(role) : { data: [] }))
    policyMock.mockResolvedValue({ data: { features: [{ featureKey: 'duties', memberVisible: false, supporterVisible: true }] } })
    const wrapper = await mountSuspended(BaseSidebar, { props: { scopeType: 'team', scopeId: 'team-policy', categories: [{ key: 'home', labelKey: 'common.menu', icon: '', items: [{ labelKey: 'common.menu', icon: '', path: 'duties', moduleSlug: null, requiredRole: 'MEMBER' }] }] } })
    await flushPromises()
    expect(wrapper.find('a[href="/teams/team-policy/duties"]').exists()).toBe(role === 'ADMIN')
  })

  it.each([
    ['MEMBER担任', 'MEMBER', true, true, false],
    ['MEMBERへのVIEW_ATTENDANCEのみ委任', 'MEMBER', true, false, false],
    ['MEMBER未委任', 'MEMBER', false, false, false],
    ['ADMIN通常', 'ADMIN', true, true, false],
    ['ADMINの一般MEMBERプレビュー', 'ADMIN', true, true, true],
  ] as const)('%sを実BaseSidebarの表示条件まで通す', async (_name, roleName, canView, canRecordDaily, memberLensActive) => {
    useFeatureFlagStore().flags = { FEATURE_FAMILY_CARE_ENABLED: true }
    apiMock.mockImplementation((url: string) => Promise.resolve(
      url.endsWith('/attendance/permissions')
        ? { data: { canView, canRecordDaily, canRecordPeriod: canRecordDaily } }
        : url.endsWith('/me/permissions')
          ? { data: { roleName, permissions: canView && !canRecordDaily ? ['VIEW_ATTENDANCE'] : [] } }
          : { data: [] },
    ))
    const wrapper = await mountSuspended(TeamSidebar, {
      props: { teamId: 'class-blue', teamNumericId: 42, teamTemplate: 'CLASS', memberLensActive },
    })
    await flushPromises()
    const link = wrapper.find('a[href="/teams/class-blue/school-attendance/daily-roll-call"]')
    expect(link.exists()).toBe(canView && !memberLensActive)
    if (canView && !memberLensActive) {
      await wrapper.get('button:has(i.pi-building)').trigger('click')
      expect(link.isVisible()).toBe(true)
      for (const path of ['period-attendance', 'transition-alerts', 'statistics', 'notices']) {
        expect(wrapper.get(`a[href="/teams/class-blue/school-attendance/${path}"]`).isVisible()).toBe(true)
      }
    }
    if (!memberLensActive) expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/42/attendance/permissions')
  })

  it('SYSTEM_ADMIN単独は既存ロールバイパスがあっても学校リンクを表示しない', async () => {
    useFeatureFlagStore().flags = { FEATURE_FAMILY_CARE_ENABLED: true }
    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/attendance/permissions')
      ? { data: { canView: false, canRecordDaily: false, canRecordPeriod: false } }
      : url.endsWith('/me/permissions') ? permissions('SYSTEM_ADMIN') : { data: [] }))
    const wrapper = await mountSuspended(TeamSidebar, {
      props: { teamId: 'class-blue', teamNumericId: 42, teamTemplate: 'CLASS' },
    })
    await flushPromises()
    expect(wrapper.find('a[href="/teams/class-blue/school-attendance/daily-roll-call"]').exists()).toBe(false)
  })

  it.each([
    ['MEMBER', true, true],
    ['MEMBER', false, false],
    ['SUPPORTER', true, false],
  ] as const)('チーム投票は%s・voting有効%sで既存module/role条件を維持する', async (role, enabled, visible) => {
    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions')
      ? permissions(role) : { data: [{ moduleSlug: 'voting', isEnabled: enabled }] }))
    const wrapper = await mountSuspended(TeamSidebar, { props: { teamId: 'vote-team' } })
    await flushPromises()
    expect(wrapper.find('a[href="/teams/vote-team/voting"]').exists()).toBe(visible)
  })

  // CMP-261125-2114: シフト設定の導線は ADMIN と MANAGE_SHIFTS 付き DEPUTY_ADMIN だけ。SYSTEM_ADMIN は特別扱いしない。
  it.each([
    { label: 'ADMIN', response: { roleName: 'ADMIN', scopeAdmin: true, permissions: [] }, visible: true },
    { label: 'MANAGE_SHIFTS 付き DEPUTY_ADMIN', response: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: ['MANAGE_SHIFTS'] }, visible: true },
    { label: 'MANAGE_SHIFTS 無しの DEPUTY_ADMIN', response: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: [] }, visible: false },
    { label: 'MEMBER', response: { roleName: 'MEMBER', scopeAdmin: false, permissions: [] }, visible: false },
    { label: 'MANAGE_SHIFTS が権限グループで付いた MEMBER（BE は 403）', response: { roleName: 'MEMBER', scopeAdmin: false, permissions: ['MANAGE_SHIFTS'] }, visible: false },
    { label: 'チームロール無しの SYSTEM_ADMIN', response: { roleName: 'SYSTEM_ADMIN', scopeAdmin: false, permissions: [] }, visible: false },
  ])('シフト設定の導線: $label は $visible', async ({ response, visible }) => {
    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions') ? { data: response } : { data: [] }))
    const wrapper = await mountSuspended(BaseSidebar, {
      props: {
        scopeType: 'team',
        scopeId: 'team-shift',
        categories: [{ key: 'settings', labelKey: 'common.menu', icon: '', items: [
          { labelKey: 'common.menu', icon: '', path: 'settings/shift', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN' as const, access: 'shift-manage' as const },
        ] }],
      },
    })
    await flushPromises()
    expect(wrapper.find('a[href="/teams/team-shift/settings/shift"]').exists()).toBe(visible)
  })

  // CMP-261207-0833: ブログ設定の導線は ADMIN と MANAGE_CONTENT 付き DEPUTY_ADMIN だけ（BE の BlogScopeSettingsAccessGuard と同じ）。
  it.each([
    { label: 'ADMIN', scopeType: 'team' as const, response: { roleName: 'ADMIN', scopeAdmin: true, permissions: [] }, visible: true },
    { label: 'MANAGE_CONTENT 付き DEPUTY_ADMIN', scopeType: 'team' as const, response: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: ['MANAGE_CONTENT'] }, visible: true },
    { label: 'MANAGE_CONTENT 無しの DEPUTY_ADMIN', scopeType: 'team' as const, response: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: [] }, visible: false },
    { label: 'MEMBER', scopeType: 'team' as const, response: { roleName: 'MEMBER', scopeAdmin: false, permissions: [] }, visible: false },
    { label: 'MANAGE_CONTENT が権限グループで付いた MEMBER（BE は 403）', scopeType: 'team' as const, response: { roleName: 'MEMBER', scopeAdmin: false, permissions: ['MANAGE_CONTENT'] }, visible: false },
    { label: 'ロール無しの SYSTEM_ADMIN', scopeType: 'team' as const, response: { roleName: 'SYSTEM_ADMIN', scopeAdmin: false, permissions: [] }, visible: false },
    { label: '組織の MANAGE_CONTENT 付き DEPUTY_ADMIN', scopeType: 'organization' as const, response: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: ['MANAGE_CONTENT'] }, visible: true },
    { label: '組織の MEMBER', scopeType: 'organization' as const, response: { roleName: 'MEMBER', scopeAdmin: false, permissions: [] }, visible: false },
  ])('ブログ設定の導線: $label は $visible', async ({ scopeType, response, visible }) => {
    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions') ? { data: response } : { data: [] }))
    const wrapper = await mountSuspended(BaseSidebar, {
      props: {
        scopeType,
        scopeId: 'scope-blog',
        categories: [{ key: 'settings', labelKey: 'common.menu', icon: '', items: [
          { labelKey: 'common.menu', icon: '', path: 'settings/blog', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN' as const, access: 'content-manage' as const },
        ] }],
      },
    })
    await flushPromises()
    const base = scopeType === 'team' ? '/teams' : '/organizations'
    expect(wrapper.find(`a[href="${base}/scope-blog/settings/blog"]`).exists()).toBe(visible)
  })

  // CMP-261125-2114: 時給設定の導線は ADMIN・MANAGE_SHIFTS 付き副管理者・時給閲覧切替 ON の副管理者だけ（OFF の副管理者は行き止まりになるので出さない）。
  it.each([
    { label: 'ADMIN', response: { roleName: 'ADMIN', scopeAdmin: true, permissions: [] }, toggle: false, visible: true },
    { label: 'MANAGE_SHIFTS 付き DEPUTY_ADMIN（切替 OFF）', response: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: ['MANAGE_SHIFTS'] }, toggle: false, visible: true },
    { label: '切替 ON の DEPUTY_ADMIN', response: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: [] }, toggle: true, visible: true },
    { label: '切替 OFF の DEPUTY_ADMIN', response: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: [] }, toggle: false, visible: false },
    { label: 'MEMBER（切替 ON でも）', response: { roleName: 'MEMBER', scopeAdmin: false, permissions: [] }, toggle: true, visible: false },
  ])('時給設定の導線: $label は $visible', async ({ response, toggle, visible }) => {
    apiMock.mockImplementation((url: string) => {
      if (url.endsWith('/me/permissions')) return Promise.resolve({ data: response })
      if (url.endsWith('/shift-settings')) return Promise.resolve({ deputyShiftViewEnabled: false, deputyHourlyRateViewEnabled: toggle })
      return Promise.resolve({ data: [] })
    })
    const wrapper = await mountSuspended(BaseSidebar, {
      props: {
        scopeType: 'team',
        scopeId: 'team-hourly',
        categories: [{ key: 'settings', labelKey: 'common.menu', icon: '', items: [
          { labelKey: 'common.menu', icon: '', path: 'settings/hourly-rate', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN' as const, access: 'shift-hourly-rate' as const },
        ] }],
      },
    })
    await flushPromises()
    expect(wrapper.find('a[href="/teams/team-hourly/settings/hourly-rate"]').exists()).toBe(visible)
  })

  const hourlyCategories = [{ key: 'settings', labelKey: 'common.menu', icon: '', items: [
    { labelKey: 'common.menu', icon: '', path: 'settings/hourly-rate', moduleSlug: null, requiredRole: 'DEPUTY_ADMIN' as const, access: 'shift-hourly-rate' as const },
  ] }]
  const hourlyLink = 'a[href="/teams/team-hourly/settings/hourly-rate"]'
  const mockHourly = (response: Record<string, unknown>, shiftSettings: () => Promise<unknown>) => apiMock.mockImplementation((url: string) => {
    if (url.endsWith('/me/permissions')) return Promise.resolve({ data: response })
    if (url.endsWith('/shift-settings')) return shiftSettings()
    return Promise.resolve({ data: [] })
  })
  const deputyNoManage = { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: [] }
  const shiftSettingsCalls = () => apiMock.mock.calls.filter(([url]) => String(url).endsWith('/shift-settings'))

  // CMP-261125-2114: 時給閲覧切替は MANAGE_SHIFTS 無しの副管理者のときだけ取得する（他ロールには無駄な要求を撃たない）。
  it.each([
    { label: 'ADMIN', response: { roleName: 'ADMIN', scopeAdmin: true, permissions: [] } },
    { label: 'MANAGE_SHIFTS 付き DEPUTY_ADMIN', response: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: ['MANAGE_SHIFTS'] } },
    { label: 'MEMBER', response: { roleName: 'MEMBER', scopeAdmin: false, permissions: [] } },
  ])('時給閲覧切替: $label では /shift-settings を呼ばない', async ({ response }) => {
    mockHourly(response, () => Promise.resolve({ deputyHourlyRateViewEnabled: true }))
    await mountSuspended(BaseSidebar, { props: { scopeType: 'team', scopeId: 'team-hourly', categories: hourlyCategories } })
    await flushPromises()
    expect(shiftSettingsCalls()).toHaveLength(0)
  })

  it('時給閲覧切替: チームロール無しの SYSTEM_ADMIN には導線が出ず、取得もしない', async () => {
    mockHourly({ roleName: 'SYSTEM_ADMIN', scopeAdmin: false, permissions: [] }, () => Promise.resolve({ deputyHourlyRateViewEnabled: true }))
    const wrapper = await mountSuspended(BaseSidebar, { props: { scopeType: 'team', scopeId: 'team-hourly', categories: hourlyCategories } })
    await flushPromises()
    expect(wrapper.find(hourlyLink).exists()).toBe(false)
    expect(shiftSettingsCalls()).toHaveLength(0)
  })

  it('時給閲覧切替: メンバーレンズ中は切替 ON の副管理者にも導線が出ない', async () => {
    mockHourly(deputyNoManage, () => Promise.resolve({ deputyHourlyRateViewEnabled: true }))
    const wrapper = await mountSuspended(BaseSidebar, { props: { scopeType: 'team', scopeId: 'team-hourly', categories: hourlyCategories, memberLensActive: true } })
    await flushPromises()
    expect(wrapper.find(hourlyLink).exists()).toBe(false)
  })

  it.each([403, 404])('時給閲覧切替の取得が %i のときは通知せず導線も出さない（閲覧不可は正常な結果）', async status => {
    mockHourly(deputyNoManage, () => Promise.reject(Object.assign(new Error('forbidden'), { statusCode: status })))
    const wrapper = await mountSuspended(BaseSidebar, { props: { scopeType: 'team', scopeId: 'team-hourly', categories: hourlyCategories } })
    await flushPromises()
    expect(handleApiErrorMock).not.toHaveBeenCalled()
    expect(wrapper.find(hourlyLink).exists()).toBe(false)
  })

  it('時給閲覧切替の取得が 500 のときは通知を 1 回だけ出し、導線は出さない', async () => {
    mockHourly(deputyNoManage, () => Promise.reject(Object.assign(new Error('boom'), { statusCode: 500 })))
    const wrapper = await mountSuspended(BaseSidebar, { props: { scopeType: 'team', scopeId: 'team-hourly', categories: hourlyCategories } })
    await flushPromises()
    expect(handleApiErrorMock).toHaveBeenCalledTimes(1)
    expect(wrapper.find(hourlyLink).exists()).toBe(false)
  })

  it('時給閲覧切替の取得がアンマウント後に失敗しても通知しない', async () => {
    let rejectSettings: (e: unknown) => void = () => {}
    mockHourly(deputyNoManage, () => new Promise((_, reject) => { rejectSettings = reject }))
    const wrapper = await mountSuspended(BaseSidebar, { props: { scopeType: 'team', scopeId: 'team-hourly', categories: hourlyCategories } })
    await flushPromises()
    wrapper.unmount()
    rejectSettings(Object.assign(new Error('boom'), { statusCode: 500 }))
    await flushPromises()
    expect(handleApiErrorMock).not.toHaveBeenCalled()
  })

  it('実際の権限composableでADMIN応答を受けるとメニューリンクを描画する', async () => {
    const wrapper = await mountSidebar()
    await flushPromises()

    expect(wrapper.find('nav').exists()).toBe(true)
    expect(wrapper.find('a[href="/teams/team-a/admin"]').exists()).toBe(true)
    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-a/me/permissions')
  })

  it.each([null, 'GUEST', 'SYSTEM_ADMIN'])('メンバーでもサポーターでもない roleName=%s はモジュールAPIを呼ばず、メニューもエラー面も出さない（戦役Z-A PR5）', async (role) => {
    apiMock.mockImplementation((url: string) => url.endsWith('/me/permissions')
      ? Promise.resolve(permissions(role as unknown as string))
      : Promise.reject(Object.assign(new Error('membership required'), { statusCode: 403 })))
    const wrapper = await mountSidebar()
    await flushPromises()

    expect(wrapper.find('a[href="/teams/team-a/admin"]').exists()).toBe(false)
    expect(wrapper.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(false)
    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-a/me/permissions')
    expect(apiMock).not.toHaveBeenCalledWith('/api/v1/teams/team-a/modules')
  })

  // CMP-261226-0029: SUPPORTER は安否確認（supporterAccess）だけの例外。モジュールは取得し、取得失敗は再試行できるエラー面へ送る。
  it('SUPPORTER はモジュールAPIを呼び、取得失敗はエラー面を表示する（安否確認の例外）', async () => {
    apiMock.mockImplementation((url: string) => url.endsWith('/me/permissions')
      ? Promise.resolve(permissions('SUPPORTER'))
      : Promise.reject(Object.assign(new Error('membership required'), { statusCode: 403 })))
    const wrapper = await mountSidebar()
    await flushPromises()

    expect(wrapper.find('a[href="/teams/team-a/admin"]').exists()).toBe(false)
    expect(wrapper.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(true)
    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-a/modules')
  })

  it('メンバー（MEMBER）のモジュール取得失敗はエラー面を表示する（回帰）', async () => {
    apiMock.mockImplementation((url: string) => url.endsWith('/me/permissions')
      ? Promise.resolve(permissions('MEMBER'))
      : Promise.reject(Object.assign(new Error('boom'), { statusCode: 500 })))
    const wrapper = await mountSidebar()
    await flushPromises()

    expect(wrapper.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(true)
    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-a/modules')
  })

  it.each(['SYSTEM_ADMIN', 'GUEST', 'UNKNOWN_ROLE'])('列挙外・非メンバーの roleName=%s はメンバー扱いにせず、メニューを描画しない（fail-closed）', async (role) => {
    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions') ? permissions(role) : { data: [] }))
    const wrapper = await mountSidebar()
    await flushPromises()

    expect(wrapper.find('nav').exists()).toBe(false)
    expect(wrapper.find('a[href="/teams/team-a/admin"]').exists()).toBe(false)
  })

  it('ADMINもメンバーレンズ中のモジュール取得失敗をエラーとして表示する', async () => {
    apiMock.mockImplementation((url: string) => url.endsWith('/me/permissions')
      ? Promise.resolve(permissions('ADMIN'))
      : Promise.reject(Object.assign(new Error('membership required'), { statusCode: 403 })))
    const wrapper = await mountSuspended(BaseSidebar, {
      props: { scopeType: 'team', scopeId: 'team-a', categories, memberLensActive: true },
    })
    await flushPromises()

    expect(wrapper.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(true)
    expect(wrapper.find('nav').exists()).toBe(false)
    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-a/modules')
  })

  it('Drawerを開いたとき実TeamSidebarが権限を取得しリンクを描画する', async () => {
    const wrapper = await mountSuspended(ScopePageShell, {
      props: { tabs: [], activeTab: 'dashboard', sidebar: markRaw(TeamSidebar), sidebarProps: { teamId: 'team-a' } },
      attachTo: document.body,
    })
    await wrapper.get('[data-testid="scope-sidebar-toggle"]').trigger('click')
    await flushPromises()

    expect(document.querySelector('.p-drawer-content nav')).not.toBeNull()
    expect(document.querySelector('.p-drawer-content a[href="/teams/team-a/admin"]')).not.toBeNull()
  })

  it.each([
    { role: 'ADMIN', enabled: true, visible: true },
    { role: 'MEMBER', enabled: true, visible: true },
    { role: 'ADMIN', enabled: false, visible: false },
    { role: 'MEMBER', enabled: false, visible: false },
    { role: 'SUPPORTER', enabled: true, visible: false },
    // 戦役Z-A PR5: 旧応答 roleName=SYSTEM_ADMIN はメンバーでない人として扱う（出さず、モジュールも取らない）
    { role: 'SYSTEM_ADMIN', enabled: false, visible: false },
    { role: 'SYSTEM_ADMIN', enabled: true, visible: false },
  ])('回覧導線: $role、circular=$enabled の表示は $visible', async ({ role, enabled, visible }) => {
    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions')
      ? permissions(role)
      : { data: [{ moduleSlug: 'circular', isEnabled: enabled }] }))
    const wrapper = await mountSuspended(TeamSidebar, { props: { teamId: 'team-circular' } })
    await flushPromises()

    expect(wrapper.find('a[href="/teams/team-circular/circulation"]').exists()).toBe(visible)
    if (role === 'SYSTEM_ADMIN') expect(apiMock).not.toHaveBeenCalledWith('/api/v1/teams/team-circular/modules')
  })

  it('取得中は空白にせず読み込み状態を示す', async () => {
    apiMock.mockImplementation(() => new Promise(() => {}))
    const wrapper = await mountSidebar()

    expect(wrapper.find('[role="status"]').exists()).toBe(true)
    expect(wrapper.get('[role="status"]').attributes('aria-label')).toBe('Loading...')
    expect(wrapper.find('nav').exists()).toBe(false)
  })

  it('権限取得失敗は再試行可能なエラーとして表示し回復後にリンクを表示する', async () => {
    apiMock.mockImplementation((url: string) => url.endsWith('/me/permissions')
      ? Promise.reject(new Error('temporary failure'))
      : Promise.resolve({ data: [] }))
    const wrapper = await mountSidebar()
    await flushPromises()

    expect(wrapper.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(true)
    apiMock.mockImplementation((url: string) => Promise.resolve(
      url.endsWith('/me/permissions') ? permissions() : { data: [] },
    ))
    wrapper.findComponent({ name: 'DashboardErrorState' }).vm.$emit('retry')
    await flushPromises()
    expect(wrapper.find('a[href="/teams/team-a/admin"]').exists()).toBe(true)
  })

  it('権限取得失敗は保留中のモジュール取得を待たずにエラー表示する', async () => {
    apiMock.mockImplementation((url: string) => url.endsWith('/me/permissions')
      ? Promise.reject(new Error('permissions failed'))
      : new Promise(() => {}))
    const wrapper = await mountSidebar()
    await flushPromises()

    expect(wrapper.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(true)
    expect(wrapper.find('[role="status"]').exists()).toBe(false)
  })

  it('モジュール取得失敗もエラーとして表示し、再試行で権限とモジュールを両方取り直す', async () => {
    apiMock.mockImplementation((url: string) => url.endsWith('/me/permissions')
      ? Promise.resolve(permissions())
      : Promise.reject(new Error('modules unavailable')))
    const wrapper = await mountSidebar()
    await flushPromises()
    expect(wrapper.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(true)
    expect(wrapper.find('nav').exists()).toBe(false)

    apiMock.mockClear()
    apiMock.mockImplementation((url: string) => Promise.resolve(
      url.endsWith('/me/permissions') ? permissions() : { data: [] },
    ))
    wrapper.findComponent({ name: 'DashboardErrorState' }).vm.$emit('retry')
    await flushPromises()

    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-a/me/permissions')
    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-a/modules')
    expect(wrapper.find('a[href="/teams/team-a/admin"]').exists()).toBe(true)
  })

  it.each(['MEMBER', 'SUPPORTER', 'GUEST'])('%sにはADMIN専用リンクを表示しない', async role => {
    apiMock.mockImplementation((url: string) => Promise.resolve(
      url.endsWith('/me/permissions') ? permissions(role) : { data: [] },
    ))
    const wrapper = await mountSidebar()
    await flushPromises()

    expect(wrapper.find('a[href="/teams/team-a/admin"]').exists()).toBe(false)
    if (role === 'GUEST') expect(wrapper.find('nav').exists()).toBe(false)
    // SUPPORTER には安否確認の例外でメニューの枠を出すが、許可していない項目は 1 つも出さない（CMP-261226-0029）
    if (role === 'SUPPORTER') expect(wrapper.findAll('nav a')).toHaveLength(0)
  })

  it.each(['members', 'invites', 'permission-groups', 'modules'])('組織の%s項目は実際の子ルートへのリンクを描画する', async path => {
    const wrapper = await mountSuspended(OrganizationSidebar, { props: { orgId: 'org-a' } })
    await flushPromises()

    expect(wrapper.find(`a[href="/organizations/org-a/${path}"]`).exists()).toBe(true)
  })

  it.each([
    ['MEMBER', ['members']],
    // CMP-261211-1354: 権限グループは組織のタブと同じく DEPUTY_ADMIN にも出す（閲覧のみ）
    ['DEPUTY_ADMIN', ['members', 'invites', 'permission-groups']],
    ['ADMIN', ['members', 'invites', 'permission-groups', 'modules']],
  ] as const)('組織の子ルートリンクは%sの表示権限を維持する', async (role, expectedPaths) => {
    apiMock.mockImplementation((url: string) => Promise.resolve(
      url.endsWith('/me/permissions') ? permissions(role) : { data: [] },
    ))
    const wrapper = await mountSuspended(OrganizationSidebar, { props: { orgId: 'org-a' } })
    await flushPromises()

    for (const path of ['members', 'invites', 'permission-groups', 'modules']) {
      expect(wrapper.find(`a[href="/organizations/org-a/${path}"]`).exists()).toBe((expectedPaths as readonly string[]).includes(path))
    }
  })

  it('チーム切替後はモジュールを取り直し業者リンクも新しいチームへ向ける', async () => {
    // 業者マスタの scopeId は数値 ID（所属一覧から slug で解決する。slug を API へ流さない。CMP-260902-1016）。
    apiMock.mockImplementation((url: string) => {
      if (url === '/api/v1/me/teams') return Promise.resolve({ data: [{ id: 11, slug: 'team-a' }, { id: 12, slug: 'team-b' }] })
      return Promise.resolve(url.endsWith('/me/permissions')
        ? permissions()
        : { data: [{ moduleSlug: 'repair_longterm_plan', isEnabled: true }] })
    })
    // /admin/* 項目は current をサイドバーのスコープへ揃えてから出す（揃える書き込みはルートがそのスコープのときだけ。AC-7）。
    const wrapper = await mountSuspended(TeamSidebar, { ...scopeRouteMountOptions('team', 'team-a'), props: { teamId: 'team-a' } })
    await flushPromises()
    await wrapper.get('button:has(i.pi-building)').trigger('click')
    expect(wrapper.get('a[href="/admin/vendors?scope=teams&scopeId=11"]').isVisible()).toBe(true)

    await visitScopeRoute('team', 'team-b')
    await wrapper.setProps({ teamId: 'team-b' })
    await flushPromises()
    await wrapper.get('button:has(i.pi-building)').trigger('click')

    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-b/modules')
    expect(wrapper.get('a[href="/admin/vendors?scope=teams&scopeId=12"]').isVisible()).toBe(true)
    expect(wrapper.find('a[href="/admin/vendors?scope=teams&scopeId=11"]').exists()).toBe(false)
  })

  it('組織切替後はモジュールを取り直し業者リンクも新しい組織へ向ける', async () => {
    // 業者マスタの scopeId は数値 ID（所属一覧から slug で解決する。slug を API へ流さない。CMP-260902-1016）。
    apiMock.mockImplementation((url: string) => {
      if (url === '/api/v1/me/organizations') return Promise.resolve({ data: [{ id: 21, slug: 'org-a' }, { id: 22, slug: 'org-b' }] })
      return Promise.resolve(url.endsWith('/me/permissions')
        ? permissions()
        : { data: [{ moduleSlug: 'repair_longterm_plan', isEnabled: true }] })
    })
    const wrapper = await mountSuspended(OrganizationSidebar, { ...scopeRouteMountOptions('organization', 'org-a'), props: { orgId: 'org-a' } })
    await flushPromises()
    await wrapper.get('button:has(i.pi-building)').trigger('click')
    expect(wrapper.get('a[href="/admin/vendors?scope=organizations&scopeId=21"]').isVisible()).toBe(true)

    await visitScopeRoute('organization', 'org-b')
    await wrapper.setProps({ orgId: 'org-b' })
    await flushPromises()
    await wrapper.get('button:has(i.pi-building)').trigger('click')

    expect(apiMock).toHaveBeenCalledWith('/api/v1/organizations/org-b/modules')
    expect(wrapper.get('a[href="/admin/vendors?scope=organizations&scopeId=22"]').isVisible()).toBe(true)
    expect(wrapper.find('a[href="/admin/vendors?scope=organizations&scopeId=21"]').exists()).toBe(false)
  })
})

/** CMP-260909-0545: 実Sidebar・実権限composableを通し、API応答境界だけを差し替える。 */
describe('組織Sidebarのシフト予算入口', () => {
  const href = 'a[href="/admin/shift-budget/dashboard"]'
  const mounted: Array<{ unmount: () => void }> = []

  function budgetPermissions(roleName: string, granted: readonly string[] = ['BUDGET_VIEW']) {
    return { data: { roleName, permissions: [...granted] } }
  }

  function deferredPermissions() {
    let resolve!: (value: ReturnType<typeof budgetPermissions>) => void
    const promise = new Promise<ReturnType<typeof budgetPermissions>>(done => { resolve = done })
    return { promise, resolve }
  }

  async function mountBudgetSidebar(memberLensActive = false) {
    const wrapper = await mountSuspended(OrganizationSidebar, {
      props: { orgId: 'org-a', memberLensActive },
    })
    mounted.push(wrapper)
    await flushPromises()
    return wrapper
  }

  beforeEach(() => {
    localStorage.clear()
    clearNuxtState('scope-feature-display-policies')
    policyMock.mockReset().mockResolvedValue({ data: { features: [] } })
    apiMock.mockReset().mockImplementation((url: string) => Promise.resolve(
      url.endsWith('/me/permissions') ? budgetPermissions('ADMIN') : { data: [] },
    ))
    useFeatureFlagStore().flags = { FEATURE_SHIFT_ENABLED: true }
  })

  afterEach(() => {
    for (const wrapper of mounted.splice(0)) wrapper.unmount()
    useFeatureFlagStore().flags = {}
  })

  it.each(['ADMIN', 'DEPUTY_ADMIN', 'MEMBER'])('%sは通常表示で読取可能なシフト予算へ一意に到達できる', async role => {
    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions')
      ? budgetPermissions(role)
      : { data: [] }))
    const wrapper = await mountBudgetSidebar()

    // budgetモジュールは無効（一覧空）でも、既存読取APIにない追加制約を課さない。
    expect(wrapper.findAll(href)).toHaveLength(1)
    await wrapper.get('button:has(i.pi-database)').trigger('click')
    expect(wrapper.get(href).isVisible()).toBe(true)
    expect(apiMock.mock.calls.filter(([url]) => String(url).endsWith('/me/permissions'))).toHaveLength(1)
    expect(apiMock.mock.calls.filter(([url]) => String(url).endsWith('/modules'))).toHaveLength(1)
  })

  it.each([
    ['ADMIN', []],
    ['SYSTEM_ADMIN', []],
    ['DEPUTY_ADMIN', ['BUDGET_ADMIN']],
    ['MEMBER', ['BUDGET_ADMIN']],
  ] as const)('%sでもBUDGET_VIEWがなければ読取入口を出さない', async (role, granted) => {
    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions')
      ? budgetPermissions(role, granted) : { data: [] }))
    const wrapper = await mountBudgetSidebar()

    expect(wrapper.find(href).exists()).toBe(false)
  })

  it('権限取得が正常に未所属を返した場合は入口もナビも表示しない', async () => {
    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions')
      ? { data: { roleName: null, permissions: [] } } : { data: [] }))
    const wrapper = await mountBudgetSidebar()

    expect(wrapper.find(href).exists()).toBe(false)
    expect(wrapper.find('nav').exists()).toBe(false)
    expect(wrapper.find('[role="status"]').exists()).toBe(false)
    expect(wrapper.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(false)
  })

  it.each(['ADMIN', 'DEPUTY_ADMIN'])('%sもSHIFTフラグ未取得・OFFでは入口がなくONに追従する', async role => {
    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions')
      ? budgetPermissions(role) : { data: [] }))
    const flags = useFeatureFlagStore()
    flags.flags = {}
    const wrapper = await mountBudgetSidebar()
    expect(wrapper.find(href).exists()).toBe(false)

    flags.flags = { FEATURE_SHIFT_ENABLED: true }
    await flushPromises()
    expect(wrapper.findAll(href)).toHaveLength(1)

    flags.flags = { FEATURE_SHIFT_ENABLED: false }
    await flushPromises()
    expect(wrapper.find(href).exists()).toBe(false)
  })

  it.each(['ADMIN', 'DEPUTY_ADMIN'])('%sのメンバープレビューから管理画面へ抜けず通常表示に戻すと入口が復元する', async role => {
    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions')
      ? budgetPermissions(role) : { data: [] }))
    const wrapper = await mountBudgetSidebar(true)
    expect(wrapper.find(href).exists()).toBe(false)

    await wrapper.setProps({ memberLensActive: false })
    await flushPromises()
    expect(wrapper.findAll(href)).toHaveLength(1)

    await wrapper.setProps({ memberLensActive: true })
    await flushPromises()
    expect(wrapper.find(href).exists()).toBe(false)
  })

  it('権限取得中・取得失敗では入口を出さず正規の再試行で復元する', async () => {
    const pending = deferredPermissions()
    apiMock.mockImplementation((url: string) => url.endsWith('/me/permissions')
      ? pending.promise.then(() => { throw new Error('permissions unavailable') })
      : Promise.resolve({ data: [] }))
    const wrapper = await mountBudgetSidebar()
    expect(wrapper.find('[role="status"]').exists()).toBe(true)
    expect(wrapper.find(href).exists()).toBe(false)

    pending.resolve(budgetPermissions('ADMIN'))
    await flushPromises()
    expect(wrapper.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(true)
    expect(wrapper.find(href).exists()).toBe(false)

    apiMock.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions')
      ? budgetPermissions('ADMIN') : { data: [] }))
    wrapper.findComponent({ name: 'DashboardErrorState' }).vm.$emit('retry')
    await flushPromises()
    expect(wrapper.findAll(href)).toHaveLength(1)
  })

  it('組織Aの閲覧許可を組織Bへ持ち越さずBの読取結果で表示を決める', async () => {
    const pendingB = deferredPermissions()
    apiMock.mockImplementation((url: string) => {
      if (url === '/api/v1/organizations/org-b/me/permissions') return pendingB.promise
      return Promise.resolve(url.endsWith('/me/permissions') ? budgetPermissions('ADMIN') : { data: [] })
    })
    const wrapper = await mountBudgetSidebar()
    expect(wrapper.findAll(href)).toHaveLength(1)

    await wrapper.setProps({ orgId: 'org-b' })
    await flushPromises()
    expect(wrapper.find(href).exists()).toBe(false)
    expect(apiMock).toHaveBeenCalledWith('/api/v1/organizations/org-b/me/permissions')
    pendingB.resolve(budgetPermissions('MEMBER', []))
    await flushPromises()
    expect(wrapper.find(href).exists()).toBe(false)
  })

  it('組織Aの遅い拒否応答で読取可能な組織Bの入口を消さない', async () => {
    const pendingA = deferredPermissions()
    apiMock.mockImplementation((url: string) => {
      if (url === '/api/v1/organizations/org-a/me/permissions') return pendingA.promise
      return Promise.resolve(url.endsWith('/me/permissions') ? budgetPermissions('MEMBER') : { data: [] })
    })
    const wrapper = await mountBudgetSidebar()
    await wrapper.setProps({ orgId: 'org-b' })
    await flushPromises()
    expect(wrapper.findAll(href)).toHaveLength(1)

    pendingA.resolve(budgetPermissions('MEMBER', []))
    await flushPromises()
    expect(wrapper.findAll(href)).toHaveLength(1)
  })

  it('組織Aの遅い許可応答で権限のない組織Bへ入口を復活させない', async () => {
    const pendingA = deferredPermissions()
    apiMock.mockImplementation((url: string) => {
      if (url === '/api/v1/organizations/org-a/me/permissions') return pendingA.promise
      return Promise.resolve(url.endsWith('/me/permissions') ? budgetPermissions('MEMBER', []) : { data: [] })
    })
    const wrapper = await mountBudgetSidebar()
    await wrapper.setProps({ orgId: 'org-b' })
    await flushPromises()
    expect(wrapper.find(href).exists()).toBe(false)

    pendingA.resolve(budgetPermissions('ADMIN'))
    await flushPromises()
    expect(wrapper.find(href).exists()).toBe(false)
  })
})
