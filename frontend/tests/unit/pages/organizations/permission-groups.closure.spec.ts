/** S11b（陣 A4-7 T8a。CMP-261217-2355）: 組織の権限グループ画面の表示版。 */
import { computed, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import OrgPermissionGroupsPage from '~/pages/organizations/[slug]/permission-groups.vue'
import { primeStubs } from '../../components/organization/member-teams/stubs'
import { createPermissionGroupServer } from '../../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), warn: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: boundary.warn, info: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-1' }, query: {}, path: '/organizations/org-1/permission-groups' }))
vi.mock('~/composables/useOrgShellContext', () => ({
  useOrgShellContext: () => ({
    isAdmin: computed(() => true),
    roleName: computed(() => 'ADMIN'),
    org: ref({ numericId: 11 }), canViewPermissionGroups: computed(() => true), adminLens: ref(true), canGrantAdminOnlyPermissions: computed(() => true),
  }),
}))

const stubs = { ...primeStubs, NuxtLink: true, LoadingBounce: true }

async function settle() {
  for (let i = 0; i < 6; i++) await flushPromises()
}

beforeEach(() => {
  server.reset()
  boundary.warn.mockReset()
  boundary.api.mockReset().mockImplementation((url: string, o) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
})

describe('組織の権限グループ画面の表示版（S11b）', () => {
  it('制限を表示し、更新は表示版を添え、409 なら取り直す', async () => {
    const w = await mountSuspended(OrgPermissionGroupsPage, { global: { stubs } })
    await settle()
    expect(w.find('[data-testid="group-restricted-1"]').exists()).toBe(true)
    await w.find('[data-testid="group-edit-3"]').trigger('click')
    await settle()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(server.writes[0]!.url).toBe('/api/v1/organizations/org-1/permission-groups/3')
    expect(server.writes[0]!.headers).toEqual({ 'X-Extended-Scope-View': 'CLOSED' })

    await w.find('[data-testid="group-edit-1"]').trigger('click')
    await settle()
    server.view = 'OPEN'
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await settle()
    expect(server.writes).toHaveLength(1)
    expect(boundary.warn).toHaveBeenCalledWith(expect.any(String))
    expect(w.find('[data-testid="group-restricted-1"]').exists()).toBe(false)
    expect(w.find('[data-testid="pf-extended-scope-restricted"]').exists()).toBe(false)
  })

  it('閉鎖中は、範囲外の権限をすべて新規に選べない', async () => {
    const w = await mountSuspended(OrgPermissionGroupsPage, { global: { stubs } })
    await settle()
    await w.find('[data-testid="permission-group-create"]').trigger('click')
    await settle()
    expect(w.find('[data-testid="pf-perm-2"]').exists()).toBe(true)
    for (const id of [5, 6, 7]) expect(w.find(`[data-testid="pf-perm-${id}"]`).exists()).toBe(false)
  })
})
