/**
 * 試練（CMP-260902-1016 管理者向け管理メニュー）AC-2: 管理メニュー（設定ハブ）とサイドバーの項目集合が一致する。
 *
 * 項目定義（composables/useScopeAdminMenuItems.ts）と可視判定（composables/useSidebarItemVisibility.ts）を
 * 両者が共有していることを、(1) 同一ユーザー・同一スコープでの描画結果の一致、(2) ソース上の参照で確かめる。
 * 比較対象は /admin/* の8種（settings/* 側はハブ固有の既存規則があるため対象外。差は定義側のコメントで明文化）。
 * 件数の下限ではなく、ロールごとの期待リンク集合で固定する（CMP-261020-1531 PR-A1 §6。掲示板カテゴリが委任なしの D から外れる）。
 *
 * サイドバー側の前提: TeamSidebar / OrganizationSidebar も /admin/* 項目を共通定義から組み立てる。
 * vendors の scopeId は数値（所属一覧 /api/v1/me/{teams|organizations} から slug で解決）。slug は流さない
 * （FRONTEND_CODING_CONVENTION.md の「API へスコープ ID を slug で送らない」。現行は scopeId=<slug> の不具合）。
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { scopeRouteMountOptions, warmUpScopeRoute } from '../../../tests/unit/helpers/scopeRoute'

const { apiMock } = vi.hoisted(() => ({ apiMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))

const AdminSettingsHub = (await import('./AdminSettingsHub.vue')).default
const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default
const OrganizationSidebar = (await import('~/components/OrganizationSidebar.vue')).default
const { useFeatureFlagStore } = await import('~/stores/featureFlags')
const { useTeamStore } = await import('~/stores/useTeamStore')
const { useOrganizationStore } = await import('~/stores/useOrganizationStore')

interface PermissionResponse { roleName: string, permissions?: string[], scopeAdmin?: boolean }
let permission: PermissionResponse
let modules: string[]

beforeEach(() => {
  localStorage.clear()
  clearNuxtState('scope-feature-display-policies')
  permission = { roleName: 'ADMIN', scopeAdmin: true }
  modules = ['bulletin', 'payment', 'repair_longterm_plan']
  apiMock.mockReset().mockImplementation((url: string) => {
    if (url.endsWith('/me/permissions')) return Promise.resolve({ data: { permissions: [], ...permission } })
    if (url.endsWith('/modules')) return Promise.resolve({ data: modules.map(moduleSlug => ({ moduleSlug, isEnabled: true })) })
    if (url === '/api/v1/me/teams') return Promise.resolve({ data: [{ id: 42, slug: 'sample', name: 'S', nickname1: null, iconUrl: null, role: 'ADMIN', template: 'x', memberCount: 1 }] })
    if (url === '/api/v1/me/organizations') return Promise.resolve({ data: [{ id: 7, slug: 'sample', name: 'S', nickname1: null, iconUrl: null, role: 'ADMIN', orgType: 'x', memberCount: 1 }] })
    if (url.endsWith('/feature-display-policies')) return Promise.resolve({ data: { features: [] } })
    return Promise.resolve({ data: [] })
  })
  const flags = useFeatureFlagStore()
  flags.closureState = 'open'
  flags.flags = { FEATURE_SHIFT_ENABLED: true }
  flags.publicLoaded = true
  useTeamStore().$reset()
  useOrganizationStore().$reset()
})

async function settle() {
  for (let i = 0; i < 4; i++) await flushPromises()
}

beforeAll(warmUpScopeRoute, 30000)

async function adminHrefs(scope: 'team' | 'organization'): Promise<{ hub: string[], sidebar: string[] }> {
  // 両者とも /admin/* は current を自スコープへ揃えてから出す。実運用どおりログイン済みでスコープのページに載せる（AC-7）。
  const routeOptions = scopeRouteMountOptions(scope, 'sample')
  const hub = await mountSuspended(AdminSettingsHub, { ...routeOptions, props: { scopeType: scope, slug: 'sample' } })
  await settle()
  const sidebar = scope === 'team'
    ? await mountSuspended(TeamSidebar, { ...routeOptions, props: { teamId: 'sample' } })
    : await mountSuspended(OrganizationSidebar, { ...routeOptions, props: { orgId: 'sample' } })
  await settle()
  type Found = { findAll: (selector: string) => { attributes: (name: string) => string | undefined }[] }
  const pick = (w: Found) => w.findAll('a[href^="/admin/"]').map(a => a.attributes('href')!).sort()
  return { hub: pick(hub), sidebar: pick(sidebar) }
}

const teamLinks = (...keys: string[]) => keys.map(key => `/admin/${key}?scope=teams&scopeId=42`).sort()
const orgLinks = (...keys: string[]) => keys.map(key => `/admin/${key}?scope=organizations&scopeId=7`).sort()
const ALL_ADMIN_PAGES = ['line-settings', 'sns-settings', 'schedule-settings', 'bulletin-categories', 'receipts', 'receipt-settings', 'member-permissions', 'vendors']
const DEPUTY_PAGES = ['line-settings', 'sns-settings', 'schedule-settings', 'receipt-settings', 'vendors']

describe('AC-2: 管理メニューとサイドバーの /admin/* 項目集合が一致する', () => {
  it.each([
    { label: 'ADMIN・全モジュール有効', perm: { roleName: 'ADMIN', scopeAdmin: true }, mods: ['bulletin', 'payment', 'repair_longterm_plan'], expected: teamLinks(...ALL_ADMIN_PAGES) },
    // CMP-261020-1531 AC-04: 委任なしの DEPUTY_ADMIN に掲示板カテゴリを出さない（8 → 5）
    { label: 'DEPUTY_ADMIN（委譲なし）', perm: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false }, mods: ['bulletin', 'payment', 'repair_longterm_plan'], expected: teamLinks(...DEPUTY_PAGES) },
    { label: 'RECEIPT_MANAGE 委譲 DEPUTY_ADMIN', perm: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: ['RECEIPT_MANAGE'] }, mods: ['bulletin', 'payment', 'repair_longterm_plan'], expected: teamLinks(...DEPUTY_PAGES, 'receipts') },
    { label: 'MANAGE_CONTENT 委譲 DEPUTY_ADMIN', perm: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: ['MANAGE_CONTENT'] }, mods: ['bulletin', 'payment', 'repair_longterm_plan'], expected: teamLinks(...DEPUTY_PAGES, 'bulletin-categories') },
    { label: 'ADMIN・モジュール全無効', perm: { roleName: 'ADMIN', scopeAdmin: true }, mods: [], expected: teamLinks('line-settings', 'sns-settings', 'schedule-settings', 'member-permissions') },
  ])('AC-2: $label で、チームのハブとサイドバーの /admin/* リンク集合が期待集合と一致する', async ({ perm, mods, expected }) => {
    permission = perm
    modules = mods
    const { hub, sidebar } = await adminHrefs('team')
    expect(hub).toEqual(expected)
    expect(sidebar).toEqual(expected)
  })

  it.each([
    { label: 'ADMIN', perm: { roleName: 'ADMIN', scopeAdmin: true }, expected: orgLinks(...ALL_ADMIN_PAGES) },
    { label: 'DEPUTY_ADMIN', perm: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false }, expected: orgLinks(...DEPUTY_PAGES) },
    { label: 'MANAGE_CONTENT 委譲 DEPUTY_ADMIN', perm: { roleName: 'DEPUTY_ADMIN', scopeAdmin: false, permissions: ['MANAGE_CONTENT'] }, expected: orgLinks(...DEPUTY_PAGES, 'bulletin-categories') },
  ])('AC-2: $label で、組織のハブとサイドバーの /admin/* リンク集合が期待集合と一致する', async ({ perm, expected }) => {
    permission = perm
    const { hub, sidebar } = await adminHrefs('organization')
    expect(hub).toEqual(expected)
    expect(sidebar).toEqual(expected)
  })

  it.each([
    { scope: 'team' as const, expected: '/admin/vendors?scope=teams&scopeId=42' },
    { scope: 'organization' as const, expected: '/admin/vendors?scope=organizations&scopeId=7' },
  ])('AC-7: サイドバー（$scope）の業者マスタも数値 scopeId で、slug を流さない', async ({ scope, expected }) => {
    const { sidebar } = await adminHrefs(scope)
    expect(sidebar).toContain(expected)
    expect(sidebar.some(href => href.includes('scopeId=sample'))).toBe(false)
  })
})

describe('AC-2: ハブとサイドバーが同じ定義・同じ判定を使っている（ソース上の参照）', () => {
  const read = (p: string) => readFileSync(resolve(__dirname, '..', '..', p), 'utf-8')

  it('AC-2: TeamSidebar / OrganizationSidebar は /admin/* の絶対パスを自前で書かず、共通定義を参照する', () => {
    for (const file of ['components/TeamSidebar.vue', 'components/OrganizationSidebar.vue']) {
      const src = read(file)
      expect(src, file).toMatch(/getScopeAdminMenuItems|useScopeAdminMenuItems/)
      expect(src, file).not.toMatch(/['"`]\/admin\/(line-settings|sns-settings|schedule-settings|bulletin-categories|receipts|receipt-settings|member-permissions|vendors)/)
    }
  })

  it('AC-2: AdminSettingsHub は共通定義と共通可視判定を使い、BaseSidebar も同じ可視判定を使う', () => {
    const hub = read('components/admin/AdminSettingsHub.vue')
    expect(hub).toMatch(/getScopeAdminMenuItems|useScopeAdminMenuItems/)
    expect(hub).toMatch(/isSidebarItemVisible/)
    expect(read('components/BaseSidebar.vue')).toMatch(/isSidebarItemVisible/)
  })
})
