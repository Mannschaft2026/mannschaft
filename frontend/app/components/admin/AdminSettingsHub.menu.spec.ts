/**
 * 試練（CMP-260902-1016 管理者向け管理メニュー）: 設定ハブを「管理メニュー」へ格上げする受け入れテスト。
 *
 * モックは API 境界（useApi）だけ。useRoleAccess・useRouteAvailability・可視判定・共通定義・ストアは本物を通す。
 *
 * ## 実装側が満たすべきこと（このテストが正本）
 * - AdminSettingsHub.vue（props は従来どおり `{ scopeType, slug }`）が
 *   getScopeAdminMenuItems（composables/useScopeAdminMenuItems.ts）で項目を得て、
 *   isSidebarItemVisible（composables/useSidebarItemVisibility.ts。運営の素通し入力は持たない）で絞り、
 *   AdminMenuCardGroups.vue（data-admin-menu-group / data-admin-menu-item / data-testid="admin-menu-empty"）で描画する。
 *   既存5項目（settings/*）の可視規則は現ハブのまま（shift は DEPUTY_ADMIN にも出す、todo は副管理者に閲覧のみ注記 等）。
 * - 数値スコープ ID は所属一覧（GET /api/v1/me/teams・/api/v1/me/organizations。useTeamStore / useOrganizationStore）
 *   から slug で解決する（正の安全整数のみ）。解決できたら useScopeStore の現在スコープをハブのスコープへ揃え、
 *   それから /admin/* 項目を出す（/admin/* 画面は useScopeStore().current を読むため）。
 *   未解決・解決失敗の間は /admin/* 項目を出さない（settings/* は slug で動くので出す）。
 * - モジュール有効状態は GET /api/v1/{teams|organizations}/{slug}/modules を 1 回だけ取得する。
 *   取得失敗は再試行可能なエラー（DashboardErrorState: data-testid="load-error-state"）を出し、
 *   moduleSlug 付き項目は出さず、moduleSlug 無しの項目は出し続ける。再試行で回復する。
 * - スコープ管理者でない利用者（SYSTEM_ADMIN 単独を含む）ではモジュール・所属一覧を取得しない。
 * - スコープ切替後に旧スコープの応答（権限・モジュール）が遅れて届いても破棄する。
 */
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { scopeRouteMountOptions, scopeRoutePath as scopePath, signInForScopeRoute, warmUpScopeRoute } from '../../../tests/unit/helpers/scopeRoute'

const { apiMock } = vi.hoisted(() => ({ apiMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))

const AdminSettingsHub = (await import('./AdminSettingsHub.vue')).default
const { useFeatureFlagStore } = await import('~/stores/featureFlags')
const { useScopeStore } = await import('~/stores/useScopeStore')
const { useTeamStore } = await import('~/stores/useTeamStore')
const { useOrganizationStore } = await import('~/stores/useOrganizationStore')

type Scope = 'team' | 'organization'
interface PermissionResponse { roleName: string, permissions?: string[], scopeAdmin?: boolean, scopeAdminOrDeputy?: boolean }

const ALL_MODULES = ['bulletin', 'payment', 'repair_longterm_plan']
const ADMIN_PAGE_KEYS = ['line-settings', 'sns-settings', 'schedule-settings', 'bulletin-categories', 'receipts', 'receipt-settings', 'member-permissions', 'vendors']

let permissionBySlug: Record<string, PermissionResponse | Error | Promise<PermissionResponse>>
let modulesBySlug: Record<string, string[] | Error | Promise<string[]>>
let myScopes: { id: number, slug: string }[] | Error
let probe: 'forbidden' | 'ok'

function respond<T>(value: T | Error | Promise<T>): Promise<T> {
  if (value instanceof Error) return Promise.reject(value)
  return Promise.resolve(value)
}

function installApi() {
  apiMock.mockImplementation((url: string) => {
    const perm = url.match(/^\/api\/v1\/(?:teams|organizations)\/([^/]+)\/me\/permissions$/)
    if (perm) return respond(permissionBySlug[perm[1]!] ?? new Error('no permission fixture')).then(data => ({ data: { permissions: [], ...data } }))
    const mod = url.match(/^\/api\/v1\/(teams|organizations)\/([^/]+)\/modules$/)
    if (mod) {
      return respond(modulesBySlug[mod[2]!] ?? []).then((slugs) => {
        const data = slugs.map(moduleSlug => ({ moduleSlug, isEnabled: true }))
        return { data }
      })
    }
    if (url === '/api/v1/me/teams' || url === '/api/v1/me/organizations') {
      if (myScopes instanceof Error) return Promise.reject(myScopes)
      return Promise.resolve({ data: myScopes.map(s => ({ ...s, name: s.slug, nickname1: null, iconUrl: null, role: 'ADMIN', template: 'x', orgType: 'x', memberCount: 1 })) })
    }
    if (url.includes('/admin-action-required')) {
      return probe === 'ok' ? Promise.resolve({ data: {} }) : Promise.reject(Object.assign(new Error('forbidden'), { statusCode: 403 }))
    }
    return Promise.resolve({ data: [] })
  })
}

async function mountHub(scopeType: Scope = 'team', slug = 'sample') {
  const wrapper = await mountSuspended(AdminSettingsHub, { ...scopeRouteMountOptions(scopeType, slug), props: { scopeType, slug } })
  await flushPromises()
  await flushPromises()
  return wrapper
}

function itemKeys(wrapper: Awaited<ReturnType<typeof mountHub>>): string[] {
  return wrapper.findAll('a[data-admin-menu-item]').map(a => a.attributes('data-admin-menu-item')!).sort()
}

function href(wrapper: Awaited<ReturnType<typeof mountHub>>, key: string): string | undefined {
  const a = wrapper.find(`a[data-admin-menu-item="${key}"]`)
  return a.exists() ? a.attributes('href') : undefined
}

function calls(pattern: RegExp): string[] {
  return apiMock.mock.calls.map(c => String(c[0])).filter(url => pattern.test(url))
}

// 初回のルート遷移はページ部品の読み込みで時間を食う（mountSuspended の既知の罠）。既存作法に倣いウォームアップする。
beforeAll(warmUpScopeRoute, 30000)

beforeEach(() => {
  localStorage.clear()
  apiMock.mockReset()
  permissionBySlug = { sample: { roleName: 'ADMIN', scopeAdmin: true } }
  modulesBySlug = { sample: ALL_MODULES }
  myScopes = [{ id: 42, slug: 'sample' }, { id: 43, slug: 'other' }]
  probe = 'forbidden'
  installApi()
  const flags = useFeatureFlagStore()
  flags.closureState = 'open'
  flags.flags = { FEATURE_SHIFT_ENABLED: true }
  flags.publicLoaded = true
  useTeamStore().$reset()
  useOrganizationStore().$reset()
  // ハブは /{teams|organizations}/{slug}/** のログイン必須画面にだけ置かれる。ログイン済みでハブのスコープのルートに載せる。
  signInForScopeRoute()
  // 直前に別団体（id=99）を見ていた状態から入る
  useScopeStore().setTeamScope(99, 'previous')
})

describe('AC-1: ADMIN には /admin/* 設定8種がグループ別カードで出る', () => {
  it('AC-1: チーム ADMIN は既存4項目＋8種を、グループ区画の中に正しいリンクで見る（vendors は数値 scopeId）', async () => {
    const wrapper = await mountHub('team')
    expect(itemKeys(wrapper)).toEqual([
      'bulletin-categories', 'faq-settings', 'line-settings', 'member-permissions', 'public-settings',
      'receipt-settings', 'receipts', 'schedule-settings', 'shift', 'sns-settings', 'todo-status-labels', 'vendors',
    ])
    expect(href(wrapper, 'line-settings')).toBe('/admin/line-settings?scope=teams&scopeId=42')
    expect(href(wrapper, 'member-permissions')).toBe('/admin/member-permissions?scope=teams&scopeId=42')
    expect(href(wrapper, 'vendors')).toBe('/admin/vendors?scope=teams&scopeId=42')
    expect(href(wrapper, 'faq-settings')).toBe('/teams/sample/settings/faq-settings')
    expect(wrapper.find('[data-admin-menu-group="money"] a[data-admin-menu-item="receipts"]').exists()).toBe(true)
    expect(wrapper.find('[data-admin-menu-group="members"] a[data-admin-menu-item="member-permissions"]').exists()).toBe(true)
    expect(wrapper.find('[data-admin-menu-group="facility"] a[data-admin-menu-item="vendors"]').exists()).toBe(true)
    expect(wrapper.find('[data-admin-menu-group="communication"] a[data-admin-menu-item="line-settings"]').exists()).toBe(true)
  })

  it('AC-1: 組織 ADMIN も既存4項目（通知クレジットを含む）＋8種を見る（vendors は組織の数値 scopeId）', async () => {
    myScopes = [{ id: 7, slug: 'sample' }]
    const wrapper = await mountHub('organization')
    expect(itemKeys(wrapper)).toEqual([
      'bulletin-categories', 'faq-settings', 'line-settings', 'member-permissions', 'notification-credits', 'public-settings',
      'receipt-settings', 'receipts', 'schedule-settings', 'sns-settings', 'todo-status-labels', 'vendors',
    ])
    expect(href(wrapper, 'vendors')).toBe('/admin/vendors?scope=organizations&scopeId=7')
    expect(href(wrapper, 'notification-credits')).toBe('/organizations/sample/settings/notification-credits')
  })
})

describe('AC-3: 既存5項目の導線・権限を維持する', () => {
  it('AC-3: シフト設定は MANAGE_SHIFTS 無しの DEPUTY_ADMIN にも出す（サイドバーとの差は現ハブ挙動の維持）。FAQ は出さず、TODO は閲覧のみ注記', async () => {
    permissionBySlug.sample = { roleName: 'DEPUTY_ADMIN', scopeAdmin: false }
    const wrapper = await mountHub('team')
    expect(href(wrapper, 'shift')).toBe('/teams/sample/settings/shift')
    expect(href(wrapper, 'faq-settings')).toBeUndefined()
    expect(href(wrapper, 'todo-status-labels')).toBe('/teams/sample/settings/todo-status-labels')
    expect(wrapper.text()).toContain(useNuxtApp().$i18n.t('adminConsole.settingsHub.readOnly'))
  })

  it('AC-3: 組織 DEPUTY_ADMIN には ADMIN 限定の FAQ・通知クレジット・TODO を出さず、公開設定は出す', async () => {
    myScopes = [{ id: 7, slug: 'sample' }]
    permissionBySlug.sample = { roleName: 'DEPUTY_ADMIN', scopeAdmin: false }
    const wrapper = await mountHub('organization')
    const keys = itemKeys(wrapper)
    expect(keys).toContain('public-settings')
    for (const key of ['faq-settings', 'notification-credits', 'todo-status-labels']) expect(keys).not.toContain(key)
  })

  it('AC-3: シフト機能 OFF ならシフト設定を出さない（既存の isRouteAvailable 判定を通す）', async () => {
    useFeatureFlagStore().flags = { FEATURE_SHIFT_ENABLED: false }
    const wrapper = await mountHub('team')
    expect(href(wrapper, 'shift')).toBeUndefined()
    expect(href(wrapper, 'public-settings')).toBe('/teams/sample/settings/public-settings')
  })
})

describe('AC-4: SYSTEM_ADMIN 単独には項目を出さない', () => {
  it.each(['team', 'organization'] as const)('AC-4: %s で所属ロールの無い SYSTEM_ADMIN には項目を1つも出さず、モジュール・所属一覧も取得しない', async (scope) => {
    permissionBySlug.sample = { roleName: 'SYSTEM_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: false }
    const wrapper = await mountHub(scope)
    expect(wrapper.findAll('a[data-admin-menu-item]')).toHaveLength(0)
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
    expect(calls(/\/modules$/)).toEqual([])
    expect(calls(/^\/api\/v1\/me\/(teams|organizations)$/)).toEqual([])
  })

  it('AC-4: scopeAdmin を返さない旧 BE でも SYSTEM_ADMIN を ADMIN 扱いしない', async () => {
    permissionBySlug.sample = { roleName: 'SYSTEM_ADMIN' }
    const wrapper = await mountHub('team')
    expect(wrapper.findAll('a[data-admin-menu-item]')).toHaveLength(0)
  })

  // CMP-261020-1531 PR-A1（§6）: 旧テスト「SYSTEM_ADMIN がスコープ ADMIN を兼任していれば全項目」を削除し置き換える。
  // 兼任は発生しない前提（03 §3.6、2026-12-16 の裁可）で、表示判定は roleName の許可リスト（MEMBER・DEPUTY_ADMIN・ADMIN）で落とす。
  it.each(['team', 'organization'] as const)('CMP-261020-1531 AC-01: %s で roleName=SYSTEM_ADMIN は scopeAdmin=true でも管理メニュー項目が 0 件', async (scope) => {
    myScopes = [{ id: 42, slug: 'sample' }]
    permissionBySlug.sample = { roleName: 'SYSTEM_ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true }
    const wrapper = await mountHub(scope)
    expect(wrapper.findAll('a[data-admin-menu-item]')).toHaveLength(0)
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
  })
})

describe('AC-5: DEPUTY_ADMIN には ADMIN 限定を出さない', () => {
  it.each(['team', 'organization'] as const)('AC-5: %s の DEPUTY_ADMIN（委譲なし）は member-permissions・receipts を見ず、他の DEPUTY 項目は見る', async (scope) => {
    myScopes = [{ id: 42, slug: 'sample' }]
    permissionBySlug.sample = { roleName: 'DEPUTY_ADMIN', scopeAdmin: false }
    const wrapper = await mountHub(scope)
    const keys = itemKeys(wrapper)
    expect(keys).not.toContain('member-permissions')
    expect(keys).not.toContain('receipts')
    // CMP-261020-1531 AC-04: 掲示板カテゴリは ADMIN と MANAGE_CONTENT を委任された DEPUTY_ADMIN だけ（委任なしの D には出さない）
    expect(keys).not.toContain('bulletin-categories')
    expect(keys).toEqual(expect.arrayContaining(['line-settings', 'sns-settings', 'schedule-settings', 'receipt-settings', 'vendors']))
  })

  it.each(['team', 'organization'] as const)('CMP-261020-1531 AC-04: %s で MANAGE_CONTENT を委任された DEPUTY_ADMIN には掲示板カテゴリを出す（member-permissions・receipts は出さない）', async (scope) => {
    myScopes = [{ id: 42, slug: 'sample' }]
    permissionBySlug.sample = { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: ['MANAGE_CONTENT'] }
    const wrapper = await mountHub(scope)
    const keys = itemKeys(wrapper)
    expect(keys).toContain('bulletin-categories')
    expect(keys).not.toContain('member-permissions')
    expect(keys).not.toContain('receipts')
  })

  it('AC-5: RECEIPT_MANAGE を委譲された DEPUTY_ADMIN には receipts を出す（member-permissions は出さない）', async () => {
    permissionBySlug.sample = { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: ['RECEIPT_MANAGE'] }
    const wrapper = await mountHub('team')
    expect(href(wrapper, 'receipts')).toBe('/admin/receipts?scope=teams&scopeId=42')
    expect(href(wrapper, 'member-permissions')).toBeUndefined()
  })
})

describe('AC-6: ハブ単体でも非管理者には項目を描画しない', () => {
  it.each([
    { label: 'MEMBER', perm: { roleName: 'MEMBER' } },
    { label: 'RECEIPT_MANAGE 付き MEMBER', perm: { roleName: 'MEMBER', permissions: ['RECEIPT_MANAGE'] } },
    { label: 'GUEST', perm: { roleName: 'GUEST' } },
    { label: '他テナントの ADMIN（このスコープでは SUPPORTER）', perm: { roleName: 'SUPPORTER' } },
  ])('AC-6: $label には管理メニュー項目を1つも出さず、/admin/* リンクも出さない', async ({ perm }) => {
    permissionBySlug.sample = { scopeAdmin: false, ...perm }
    permissionBySlug.mine = { roleName: 'ADMIN', scopeAdmin: true }
    const wrapper = await mountHub('team')
    expect(wrapper.findAll('a[data-admin-menu-item]')).toHaveLength(0)
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
    // ハブのスコープ（URL の slug）で権限を引く。他スコープの ADMIN 権限を流用しない
    expect(calls(/\/me\/permissions$/)).toEqual(['/api/v1/teams/sample/me/permissions'])
  })
})

describe('AC-7: 遷移先がハブのスコープで動く', () => {
  it('AC-7: 解決した数値 ID で現在スコープを揃えてから /admin/* を出す（直前の別団体 id=99 のまま遷移させない）', async () => {
    const wrapper = await mountHub('team')
    expect(href(wrapper, 'member-permissions')).toBe('/admin/member-permissions?scope=teams&scopeId=42')
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '42' })
  })

  it('AC-7: 組織でも現在スコープを組織の数値 ID に揃える', async () => {
    myScopes = [{ id: 7, slug: 'sample' }]
    const wrapper = await mountHub('organization')
    expect(href(wrapper, 'line-settings')).toBe('/admin/line-settings?scope=organizations&scopeId=7')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '7' })
  })

  it('AC-7: 所属一覧に slug が無い（数値 ID 未確定・別テナント）なら /admin/* を出さず、現在スコープも書き換えない', async () => {
    myScopes = [{ id: 99, slug: 'previous' }]
    const wrapper = await mountHub('team')
    for (const key of ADMIN_PAGE_KEYS) expect(href(wrapper, key)).toBeUndefined()
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
    expect(href(wrapper, 'public-settings')).toBe('/teams/sample/settings/public-settings')
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '99' })
  })

  it('AC-7: 所属一覧の取得に失敗したら /admin/* を出さず、slug を scopeId に流す API も呼ばない', async () => {
    myScopes = new Error('offline')
    const wrapper = await mountHub('team')
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
    expect(href(wrapper, 'public-settings')).toBe('/teams/sample/settings/public-settings')
    expect(calls(/scopeId=sample|scope_id=sample|\/vendors|\/receipts|member-permissions/)).toEqual([])
  })

  it('AC-7: 数値でない id（壊れた所属一覧）は数値 ID として採用しない', async () => {
    myScopes = [{ id: Number.NaN, slug: 'sample' }]
    const wrapper = await mountHub('team')
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
    expect(href(wrapper, 'vendors')).toBeUndefined()
    expect(href(wrapper, 'public-settings')).toBe('/teams/sample/settings/public-settings')
  })
})

describe('AC-7: 遅延応答・所属再取得でも current とハブのスコープを食い違わせない（Codex 検分指摘）', () => {
  it('AC-7 Codex指摘1（破棄済みハブの遅延応答）: 団体Aのハブでモジュール取得中に団体Bの画面へ移って破棄されたら、遅れて届いたAの応答で current と localStorage をAへ戻さない', async () => {
    let releaseOld!: (slugs: string[]) => void
    modulesBySlug.sample = new Promise<string[]>((resolve) => { releaseOld = resolve })
    const wrapper = await mountHub('team', 'sample')
    // 団体B（other, id=43）の別画面へ遷移し、ルート同期で current が B になった状態
    await useRouter().push(scopePath('team', 'other'))
    wrapper.unmount()
    useScopeStore().setTeamScope(43, 'other')
    releaseOld(ALL_MODULES)
    await flushPromises()
    await flushPromises()
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '43' })
    expect(JSON.parse(localStorage.getItem('currentScope') ?? 'null')).toMatchObject({ type: 'team', id: '43' })
  })

  it('AC-7 Codex指摘1（ルート照合）: ハブが残っていても現在のルートが別団体へ移っていれば、遅れて届いた応答で current を書き換えない', async () => {
    let releaseOld!: (slugs: string[]) => void
    modulesBySlug.sample = new Promise<string[]>((resolve) => { releaseOld = resolve })
    const wrapper = await mountHub('team', 'sample')
    await useRouter().push(scopePath('team', 'other'))
    useScopeStore().setTeamScope(43, 'other')
    releaseOld(ALL_MODULES)
    await flushPromises()
    await flushPromises()
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '43' })
    // current がハブのスコープ（sample=42）と一致しないので /admin/* は出さない
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
  })

  it('AC-7 Codex指摘2（所属一覧の再取得）: 所属一覧の取得に失敗した後、別経路の再取得で数値 ID が確定したら current をハブのスコープへ揃えてから /admin/* を出す', async () => {
    myScopes = new Error('offline')
    const wrapper = await mountHub('team', 'sample')
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '99' })
    // ScopeNavDropdown.onPopoverShow 等、ハブ以外の経路で所属一覧が取り直されて成功する
    myScopes = [{ id: 42, slug: 'sample' }, { id: 43, slug: 'other' }]
    await useTeamStore().fetchMyTeamsShared()
    await flushPromises()
    await flushPromises()
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '42' })
    expect(href(wrapper, 'member-permissions')).toBe('/admin/member-permissions?scope=teams&scopeId=42')
  })

  it('AC-7 Codex指摘2（一致の確認）: current がハブのスコープ（種別＋数値 ID）と一致しない間は /admin/* を出さない', async () => {
    const wrapper = await mountHub('team', 'sample')
    expect(href(wrapper, 'member-permissions')).toBe('/admin/member-permissions?scope=teams&scopeId=42')
    // 別の経路で current が別団体へ書き換わった
    useScopeStore().setTeamScope(99, 'previous')
    await flushPromises()
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
    expect(href(wrapper, 'public-settings')).toBe('/teams/sample/settings/public-settings')
  })
})

describe('AC-8: モジュール無効・閉鎖中の項目は出ない', () => {
  it('AC-8: bulletin・payment が無効なら掲示板カテゴリ・領収書・発行者設定を出さず、他は出す', async () => {
    modulesBySlug.sample = ['repair_longterm_plan']
    const wrapper = await mountHub('team')
    const keys = itemKeys(wrapper)
    for (const key of ['bulletin-categories', 'receipts', 'receipt-settings']) expect(keys).not.toContain(key)
    expect(keys).toEqual(expect.arrayContaining(['line-settings', 'member-permissions', 'vendors']))
  })

  it('AC-8: 閉鎖状態が closed なら閉鎖先（line/sns/領収書/業者/FAQ/シフト）を出さず、範囲内の設定は出す', async () => {
    useFeatureFlagStore().closureState = 'closed'
    const wrapper = await mountHub('team')
    const keys = itemKeys(wrapper)
    for (const key of ['line-settings', 'sns-settings', 'receipts', 'receipt-settings', 'vendors', 'faq-settings', 'shift']) {
      expect(keys).not.toContain(key)
    }
    expect(keys).toEqual(expect.arrayContaining(['public-settings', 'schedule-settings', 'member-permissions', 'bulletin-categories']))
  })
})

describe('AC-10: 取得失敗・スコープ切替', () => {
  it('AC-10: 権限取得失敗は権限なし扱いにせず再試行可能エラーを出し、再試行で項目が出る', async () => {
    permissionBySlug.sample = new Error('offline')
    const wrapper = await mountHub('team')
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(wrapper.findAll('a[data-admin-menu-item]')).toHaveLength(0)
    expect(wrapper.text()).not.toContain(useNuxtApp().$i18n.t('adminConsole.middleware.accessDeniedBody'))
    permissionBySlug.sample = { roleName: 'ADMIN', scopeAdmin: true }
    await wrapper.get('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(href(wrapper, 'member-permissions')).toBe('/admin/member-permissions?scope=teams&scopeId=42')
  })

  it('AC-10: モジュール取得失敗は再試行可能エラーを出し、モジュール依存項目は出さずモジュール非依存項目は出す。再試行で回復する', async () => {
    modulesBySlug.sample = new Error('offline')
    const wrapper = await mountHub('team')
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(true)
    const keys = itemKeys(wrapper)
    for (const key of ['bulletin-categories', 'receipts', 'receipt-settings', 'vendors']) expect(keys).not.toContain(key)
    expect(keys).toEqual(expect.arrayContaining(['public-settings', 'line-settings', 'member-permissions']))
    modulesBySlug.sample = ALL_MODULES
    await wrapper.get('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(href(wrapper, 'bulletin-categories')).toBe('/admin/bulletin-categories?scope=teams&scopeId=42')
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(false)
  })

  it('AC-10: スコープ切替後に旧スコープのモジュール応答が遅れて届いても破棄する', async () => {
    let releaseOld!: (slugs: string[]) => void
    modulesBySlug.sample = new Promise<string[]>((resolve) => { releaseOld = resolve })
    permissionBySlug.other = { roleName: 'ADMIN', scopeAdmin: true }
    modulesBySlug.other = []
    const wrapper = await mountHub('team', 'sample')
    await useRouter().push(scopePath('team', 'other'))
    await wrapper.setProps({ slug: 'other' })
    await flushPromises()
    await flushPromises()
    expect(href(wrapper, 'bulletin-categories')).toBeUndefined()
    releaseOld(ALL_MODULES)
    await flushPromises()
    await flushPromises()
    expect(href(wrapper, 'bulletin-categories')).toBeUndefined()
    expect(href(wrapper, 'receipts')).toBeUndefined()
    expect(href(wrapper, 'public-settings')).toBe('/teams/other/settings/public-settings')
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '43' })
  })

  it('AC-10: スコープ切替後に旧スコープの権限応答（ADMIN）が遅れて届いても、新スコープの MEMBER を上書きしない', async () => {
    let releaseOld!: (p: PermissionResponse) => void
    permissionBySlug.sample = new Promise<PermissionResponse>((resolve) => { releaseOld = resolve })
    permissionBySlug.other = { roleName: 'MEMBER', scopeAdmin: false }
    const wrapper = await mountHub('team', 'sample')
    await wrapper.setProps({ slug: 'other' })
    await flushPromises()
    releaseOld({ roleName: 'ADMIN', scopeAdmin: true })
    await flushPromises()
    await flushPromises()
    expect(wrapper.findAll('a[data-admin-menu-item]')).toHaveLength(0)
  })
})

describe('AC-10 Codex再検分P2: 所属一覧に slug はあるが数値 ID が不正', () => {
  const meTeamsCalls = () => calls(/^\/api\/v1\/me\/teams$/)

  it.each([0, -1, Number.NaN, 1.5])(
    'AC-10 Codex再検分P2: 取得した所属一覧の id が %s なら /admin/* を黙って消さず、理由付きの再試行可能エラーを出す',
    async (badId) => {
      myScopes = [{ id: badId, slug: 'sample' }]
      const wrapper = await mountHub('team')
      expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
      const error = wrapper.find('[data-testid="load-error-state"]')
      expect(error.exists()).toBe(true)
      expect(error.text()).toContain(useNuxtApp().$i18n.t('adminConsole.settingsHub.scopeIdUnresolved.message'))
      expect(wrapper.find('[data-testid="load-error-state-retry"]').exists()).toBe(true)
      // settings/* は slug で動くので出し続ける
      expect(href(wrapper, 'public-settings')).toBe('/teams/sample/settings/public-settings')
    },
  )

  it('AC-10 Codex再検分P2: 一覧が既に読み込み済みでも id が不正なら取得済みとみなさず取り直し、直れば /admin/* を出す', async () => {
    // 別経路（サイドバー等）で壊れた一覧が先に入っていた
    useTeamStore().myTeams = [{ id: 0, slug: 'sample', name: 'sample', nickname1: null, iconUrl: null, role: 'ADMIN', template: 'x', memberCount: 1 }]
    myScopes = [{ id: 0, slug: 'sample' }]
    const wrapper = await mountHub('team')
    expect(meTeamsCalls().length).toBeGreaterThanOrEqual(1)
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(true)
    const before = meTeamsCalls().length
    // 再試行で取り直す（再試行しても再取得しない不具合の是正）
    myScopes = [{ id: 42, slug: 'sample' }]
    await wrapper.get('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(meTeamsCalls().length).toBeGreaterThan(before)
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(false)
    expect(href(wrapper, 'member-permissions')).toBe('/admin/member-permissions?scope=teams&scopeId=42')
  })
})

describe('AC-11: 項目数に比例する API 呼び出しが無い', () => {
  it.each(['team', 'organization'] as const)('AC-11: %s ADMIN の表示で権限・モジュール・所属一覧は各1回だけで、項目ごとの API を呼ばない', async (scope) => {
    await mountHub(scope)
    expect(calls(/\/me\/permissions$/)).toHaveLength(1)
    expect(calls(/\/modules$/)).toHaveLength(1)
    expect(calls(/^\/api\/v1\/me\/(teams|organizations)$/).length).toBeLessThanOrEqual(1)
    const unexpected = apiMock.mock.calls.map(c => String(c[0])).filter(url =>
      !/\/me\/permissions$|\/modules$|^\/api\/v1\/me\/(teams|organizations)$|feature-(flags|display)|\/public\/|closure/.test(url),
    )
    expect(unexpected).toEqual([])
  })
})

describe('AC-10 Codex7 P2-a: 設定ハブは所属一覧の最新の取得成否に同期する', () => {
  const LIST_ERROR = '[data-testid="admin-settings-hub-scope-list-error"]'

  it('AC-10 Codex7 P2-a: 表示成功後に別経路（ScopeNavDropdown）の再取得が失敗したら、再試行可能なエラーを出し、再試行で /admin/* を戻す', async () => {
    const wrapper = await mountHub('team')
    expect(href(wrapper, 'member-permissions')).toBe('/admin/member-permissions?scope=teams&scopeId=42')
    expect(wrapper.find(LIST_ERROR).exists()).toBe(false)

    myScopes = new Error('offline')
    await useTeamStore().fetchMyTeams()
    await flushPromises()
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
    expect(wrapper.find(LIST_ERROR).exists()).toBe(true)
    expect(wrapper.find(`${LIST_ERROR} [data-testid="load-error-state-retry"]`).exists()).toBe(true)
    // settings/* は slug で動くので出し続ける
    expect(href(wrapper, 'public-settings')).toBe('/teams/sample/settings/public-settings')

    myScopes = [{ id: 42, slug: 'sample' }]
    await wrapper.get(`${LIST_ERROR} [data-testid="load-error-state-retry"]`).trigger('click')
    await flushPromises()
    await flushPromises()
    expect(wrapper.find(LIST_ERROR).exists()).toBe(false)
    expect(href(wrapper, 'member-permissions')).toBe('/admin/member-permissions?scope=teams&scopeId=42')
  })

  it('AC-10 Codex7 P2-a: 自身の取得が失敗した後、別経路の再取得で復旧したら以前のエラーを残さない', async () => {
    myScopes = new Error('offline')
    const wrapper = await mountHub('organization')
    expect(wrapper.find(LIST_ERROR).exists()).toBe(true)
    myScopes = [{ id: 7, slug: 'sample' }]
    await useOrganizationStore().fetchMyOrganizations()
    await flushPromises()
    await flushPromises()
    expect(wrapper.find(LIST_ERROR).exists()).toBe(false)
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(false)
    expect(href(wrapper, 'member-permissions')).toBe('/admin/member-permissions?scope=organizations&scopeId=7')
  })
})

describe('AC-10 Codex7 P2-b: モジュールと所属一覧の取得失敗を個別に扱い、どちらも再試行できる', () => {
  const MODULES_ERROR = '[data-testid="admin-settings-hub-modules-error"]'
  const LIST_ERROR = '[data-testid="admin-settings-hub-scope-list-error"]'
  const RETRY = '[data-testid="load-error-state-retry"]'
  const httpError = (statusCode: number) => Object.assign(new Error(`HTTP ${statusCode}`), { statusCode })

  it.each([403, 404])('AC-10 Codex7 P2-b: モジュール取得が %s でも再試行ボタンを出し、再試行で回復する', async (status) => {
    modulesBySlug.sample = httpError(status)
    const wrapper = await mountHub('team')
    expect(wrapper.find(MODULES_ERROR).exists()).toBe(true)
    expect(wrapper.find(`${MODULES_ERROR} ${RETRY}`).exists()).toBe(true)
    modulesBySlug.sample = ALL_MODULES
    await wrapper.get(`${MODULES_ERROR} ${RETRY}`).trigger('click')
    await flushPromises()
    await flushPromises()
    expect(wrapper.find(MODULES_ERROR).exists()).toBe(false)
    expect(href(wrapper, 'bulletin-categories')).toBe('/admin/bulletin-categories?scope=teams&scopeId=42')
  })

  it.each([403, 404])('AC-10 Codex7 P2-b: 所属一覧の取得が %s でも再試行ボタンを出し、再試行で回復する', async (status) => {
    myScopes = httpError(status)
    const wrapper = await mountHub('team')
    expect(wrapper.find(LIST_ERROR).exists()).toBe(true)
    expect(wrapper.find(`${LIST_ERROR} ${RETRY}`).exists()).toBe(true)
    myScopes = [{ id: 42, slug: 'sample' }]
    await wrapper.get(`${LIST_ERROR} ${RETRY}`).trigger('click')
    await flushPromises()
    await flushPromises()
    expect(wrapper.find(LIST_ERROR).exists()).toBe(false)
    expect(href(wrapper, 'member-permissions')).toBe('/admin/member-permissions?scope=teams&scopeId=42')
  })

  it('AC-10 Codex7 P2-b: モジュール（403）と所属一覧（通信失敗）が両方失敗したら両方のエラーを出し、所属一覧だけを再取得できる', async () => {
    modulesBySlug.sample = httpError(403)
    myScopes = new Error('offline')
    const wrapper = await mountHub('team')
    expect(wrapper.find(MODULES_ERROR).exists()).toBe(true)
    expect(wrapper.find(LIST_ERROR).exists()).toBe(true)
    expect(wrapper.find(`${LIST_ERROR} ${RETRY}`).exists()).toBe(true)
    const modulesBefore = calls(/\/modules$/).length
    const listBefore = calls(/^\/api\/v1\/me\/teams$/).length
    myScopes = [{ id: 42, slug: 'sample' }]
    await wrapper.get(`${LIST_ERROR} ${RETRY}`).trigger('click')
    await flushPromises()
    await flushPromises()
    expect(calls(/^\/api\/v1\/me\/teams$/).length).toBeGreaterThan(listBefore)
    expect(calls(/\/modules$/)).toHaveLength(modulesBefore)
    expect(wrapper.find(LIST_ERROR).exists()).toBe(false)
    // モジュール側の失敗は残す（直っていない失敗を隠さない）
    expect(wrapper.find(MODULES_ERROR).exists()).toBe(true)
    expect(href(wrapper, 'member-permissions')).toBe('/admin/member-permissions?scope=teams&scopeId=42')
  })
})
