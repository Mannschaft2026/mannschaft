/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 送り直すと重複ができる書き込み（作成・複製）の結果が分からないときは、拒否の確定と
 * 同じ文言・同じ再送導線にしない。再送は利用者が明示的に選んだときだけ。
 */
import { computed, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamPermissionGroupsPage from '~/pages/teams/[slug]/permission-groups.vue'
import OrgPermissionGroupsPage from '~/pages/organizations/[slug]/permission-groups.vue'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'
import { primeStubs } from '../components/organization/member-teams/stubs'
import type { FakeRequest } from '../helpers/extendedScopeApi'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn(), error: vi.fn(), warn: vi.fn(), success: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: boundary.success, error: boundary.error, warn: boundary.warn, info: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-1' }, query: {}, path: '/teams/team-1/permission-groups' }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
mockNuxtImport('useMyAffiliationLookup', () => () => ({ findMyAffiliation: async () => ({ slug: 'team-a', role: 'ADMIN' }) }))
vi.mock('~/composables/useTeamShellContext', () => ({
  useTeamShellContext: () => ({
    canViewPermissionGroups: computed(() => true),
    canManagePermissionGroups: computed(() => true),
    canGrantAdminOnlyPermissions: computed(() => true),
    displayName: computed(() => 'チームA'),
    team: computed(() => ({ numericId: 77 })),
  }),
}))
vi.mock('~/composables/useOrgShellContext', () => ({
  useOrgShellContext: () => ({
    isAdmin: computed(() => true),
    roleName: computed(() => 'ADMIN'),
    canViewPermissionGroups: computed(() => true),
    adminLens: computed(() => true),
    canGrantAdminOnlyPermissions: computed(() => true),
    org: computed(() => ({ numericId: 88 })),
  }),
}))
vi.mock('~/composables/useAdminScopeGuard', async (importOriginal) => {
  const actual = await importOriginal<typeof import('~/composables/useAdminScopeGuard')>()
  return { ...actual, useAdminScopeGuard: () => ({ ready: ref(true) }) }
})

const stubs = { ...primeStubs, NuxtLink: true, PageHeader: true }
async function settle() {
  for (let i = 0; i < 8; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
const i18n = (key: string, params: Record<string, unknown> = {}) => useNuxtApp().$i18n.t(`teamAffiliations.${key}`, params)

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  resetViewWriteLocks()
  boundary.api.mockReset().mockImplementation((url: string, o?: FakeRequest) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  boundary.error.mockReset()
  boundary.warn.mockReset()
  useFeatureFlagStore().closureState = 'unknown'
  useScopeStore().setTeamScope(7, 'チームA')
  useScopeNotFound().clear()
  vi.stubGlobal('confirm', vi.fn(() => false))
})

const PAGES = [['チーム', TeamPermissionGroupsPage], ['組織', OrgPermissionGroupsPage], ['管理', AdminPermissionGroupsPage]] as const
/** [名前, 失敗の仕込み, サーバーに反映されたか] */
const UNKNOWN = [
  ['反映後の 500', () => { server.applyThenFail = 500 }, true],
  ['反映後の通信断', () => { server.applyThenFail = 0 }, true],
  ['反映前の 503', () => { server.rejectOnce = [503, 'COMMON_999'] }, false],
] as const

const posts = () => boundary.api.mock.calls.filter(call => (call[1] as FakeRequest | undefined)?.method === 'POST').length

async function mountPage(page: (typeof PAGES)[number][1]) {
  const w = await mountSuspended(page, { global: { stubs } })
  await settle()
  return w
}
type Page = Awaited<ReturnType<typeof mountPage>>
const find = (w: Page, id: string) => w.find(`[data-testid="${id}"]`)
const submit = (w: Page) => w.find('[data-testid="pf-submit"], [data-testid="admin-pg-submit"]')
const disabled = (w: Page) => (submit(w).element as HTMLButtonElement).disabled
async function fillCreate(w: Page) {
  ;(w.vm as unknown as { openCreate: () => void }).openCreate()
  await settle()
  await w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').setValue('新しいグループ')
  await w.find('[data-testid="pf-perm-2"]').setValue(true)
  await settle()
}
async function save(w: Page) {
  await submit(w).trigger('click')
  await settle()
}

describe.each(PAGES)('%sの画面: 作成の結果が分からない', (_, page) => {
  it.each(UNKNOWN)('%s: 分からないと伝え、選ぶまで送り直さない', async (_, arrange, applied) => {
    const w = await mountPage(page)
    await fillCreate(w)
    arrange()
    await save(w)
    expect(posts()).toBe(1)
    expect(find(w, 'pf-result-unknown').text()).toContain(i18n('unknown_outcome.create'))
    expect(find(w, 'pf-error').exists()).toBe(false)
    expect(find(w, 'pg-content-4').exists()).toBe(applied)
    expect(disabled(w)).toBe(true)
    await save(w)
    await w.find('form').trigger('submit')
    await settle()
    expect(posts()).toBe(1)

    await find(w, 'pf-resend-allow').trigger('click')
    await settle()
    expect(disabled(w)).toBe(false)
    await save(w)
    expect(posts()).toBe(2)
  })

  it('閉じて開き直しても、選ぶまで送らない', async () => {
    const w = await mountPage(page)
    await fillCreate(w)
    server.applyThenFail = 500
    await save(w)
    await w.find('[data-testid="pf-cancel"], [data-testid="admin-pg-cancel"]').trigger('click')
    await settle()
    await fillCreate(w)
    expect(find(w, 'pf-result-unknown').exists()).toBe(true)
    expect(find(w, 'pg-content-4').exists()).toBe(true)
    expect(disabled(w)).toBe(true)
  })

  it('確定した拒否は、今までどおり送り直せる', async () => {
    const w = await mountPage(page)
    await fillCreate(w)
    server.rejectOnce = [400, 'COMMON_001']
    await save(w)
    expect(find(w, 'pf-error').exists()).toBe(true)
    expect(find(w, 'pf-result-unknown').exists()).toBe(false)
    expect(disabled(w)).toBe(false)
  })
})

describe('管理画面の複製の結果が分からない', () => {
  async function duplicate(w: Page) {
    await find(w, 'permission-group-duplicate-3').trigger('click')
    await settle()
  }

  it.each(UNKNOWN)('%s: 分からないと伝え、確認してからだけ送り直す', async (_, arrange) => {
    const w = await mountPage(AdminPermissionGroupsPage)
    arrange()
    await duplicate(w)
    expect(posts()).toBe(1)
    expect(boundary.error.mock.calls.flat()).toContain(i18n('unknown_outcome.duplicate'))
    expect(boundary.error.mock.calls.flat()).not.toContain(useNuxtApp().$i18n.t('adminConsole.permissionGroups.duplicateError'))

    await duplicate(w)
    expect(vi.mocked(confirm)).toHaveBeenCalledWith(i18n('unknown_outcome.duplicate_confirm', { name: '予定' }))
    expect(posts()).toBe(1)

    vi.mocked(confirm).mockReturnValue(true)
    await duplicate(w)
    expect(posts()).toBe(2)
  })

  it('確定した拒否は、確認なしで送り直せる', async () => {
    const w = await mountPage(AdminPermissionGroupsPage)
    server.rejectOnce = [400, 'COMMON_001']
    await duplicate(w)
    await duplicate(w)
    expect(vi.mocked(confirm)).not.toHaveBeenCalled()
    expect(posts()).toBe(2)
  })
})
