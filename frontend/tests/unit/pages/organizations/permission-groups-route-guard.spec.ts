import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { computed, ref } from 'vue'
import type { RouteLocationNormalized } from 'vue-router'
import orgRoleGuard from '~/middleware/org-role-guard'
import { useScopeNotFound } from '~/composables/useScopeNotFound'
import OrgPermissionGroupsPage from '~/pages/organizations/[slug]/permission-groups.vue'

/**
 * CMP-261211-1354 実機E2E 不合格の根治 — 組織の権限グループ画面は「ミドルウェア（org-role-guard）→ ページ本体」の
 * 両方を通って初めて表示される。前回はページ本体とシェルだけを canViewPermissionGroups に広げ、ミドルウェアが
 * DEPUTY_ADMIN を拒否したまま（タブは出るが「見つかりません」）だった。
 *
 *   OPG-R1 ページの definePageMeta は org-role-guard を通し、閲覧基準として「スコープ ADMIN・DEPUTY_ADMIN」を宣言する
 *   OPG-R2 DEPUTY_ADMIN: ミドルウェアを通過し（URL 直打ちを含む）、ページは一覧を出して作成ボタンを出さない
 *   OPG-R3 ADMIN: ミドルウェアを通過し、ページは作成ボタンを出す
 *   OPG-R4 MEMBER・SYSTEM_ADMIN 単独（組織の ADMIN 割当なし）・部外者（未所属・403）: ミドルウェアがルートを拒否する
 *   OPG-R5 ミドルウェア本体の既定は緩めない: 宣言の無い管理者ページ（analytics 等）は DEPUTY_ADMIN を従来どおり拒否する
 */

const pagePath = '/organizations/org-1/permission-groups'
const analyticsPath = '/organizations/org-1/analytics'

const pageSource = readFileSync(resolve(__dirname, '../../../../app/pages/organizations/[slug]/permission-groups.vue'), 'utf-8')
const pageMetaBlock = pageSource.match(/definePageMeta\(\{([\s\S]*?)\}\)/)?.[1] ?? ''
/** ページが宣言した meta のうち、ミドルウェアが読む閲覧基準（ソースから取り出し、ミドルウェアへそのまま渡す）。 */
const declaredMeta: RouteLocationNormalized['meta'] = /orgRoleGuardAllowsScopeDeputy:\s*true/.test(pageMetaBlock)
  ? { orgRoleGuardAllowsScopeDeputy: true }
  : {}

type LoadResult = { ok: true } | { ok: false, error: unknown }
const access = vi.hoisted(() => ({
  role: null as string | null,
  scopeAdmin: false,
  scopeAdminOrDeputy: false,
  loadResult: { ok: true } as { ok: true } | { ok: false, error: unknown },
}))
mockNuxtImport('useRoleAccess', () => () => ({
  loadPermissions: async (): Promise<LoadResult> => access.loadResult,
  roleName: computed(() => access.role),
  isAdmin: computed(() => access.role === 'ADMIN' || access.role === 'SYSTEM_ADMIN'),
  isScopeAdmin: computed(() => access.scopeAdmin),
  canManageScope: computed(() => access.scopeAdminOrDeputy),
  isAdminOrDeputy: computed(() => ['ADMIN', 'DEPUTY_ADMIN', 'SYSTEM_ADMIN'].includes(access.role ?? '')),
}))

const shell = vi.hoisted(() => ({ canGrant: false, roleName: 'DEPUTY_ADMIN', canView: true }))
// 一覧と一緒に確かめる操作可否（/me/permissions）。外枠の値と同じものを返す。
mockNuxtImport('useApi', () => () => async () => ({ data: { canGrantAdminOnlyPermissions: shell.canGrant } }))
vi.mock('~/composables/useOrgShellContext', () => ({
  useOrgShellContext: () => ({
    isAdmin: computed(() => shell.roleName === 'ADMIN'),
    roleName: computed(() => shell.roleName),
    roleResolved: ref(true),
    canViewPermissionGroups: computed(() => shell.canView),
    org: ref({ numericId: 11 }), adminLens: ref(true), canGrantAdminOnlyPermissions: computed(() => shell.canGrant),
  }),
}))
const navigateToMock = vi.hoisted(() => vi.fn())
const getPermissionGroupsMock = vi.hoisted(() => vi.fn())
mockNuxtImport('navigateTo', () => navigateToMock)
mockNuxtImport('useOrganizationApi', () => () => ({ getPermissionGroupsWithView: getPermissionGroupsMock }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-1' }, query: {}, path: pagePath }))

function route(path: string, meta: RouteLocationNormalized['meta']): RouteLocationNormalized {
  return { path, fullPath: path, hash: '', params: { slug: 'org-1' }, query: {}, name: undefined, matched: [], meta, redirectedFrom: undefined }
}

/** URL 直打ち（遷移元なし）を含め、ミドルウェアを通したあとの拒否状態を返す。 */
async function enterByUrl(path: string, meta: RouteLocationNormalized['meta']): Promise<boolean> {
  useScopeNotFound().setRouteDenied(path, false)
  await orgRoleGuard(route(path, meta), route('/', {}))
  return useScopeNotFound().isRouteDenied(path)
}

beforeEach(() => {
  Object.assign(access, { role: null, scopeAdmin: false, scopeAdminOrDeputy: false, loadResult: { ok: true } })
  Object.assign(shell, { canGrant: false, roleName: 'DEPUTY_ADMIN', canView: true })
  navigateToMock.mockReset()
  getPermissionGroupsMock.mockReset()
  getPermissionGroupsMock.mockResolvedValue({ view: null, data: { data: [{ id: 11, name: '会計の係', description: '', permissions: ['BUDGET_VIEW'], createdAt: '2026-01-01T00:00:00Z' }] } })
})

describe('組織の権限グループ画面: ミドルウェア → ページの通し（CMP-261211-1354 実機E2E 不合格の根治）', () => {
  it('OPG-R1: ページは org-role-guard を通し、閲覧基準「スコープ ADMIN・DEPUTY_ADMIN」を meta で宣言する', () => {
    expect(pageMetaBlock).toContain('\'org-role-guard\'')
    expect(declaredMeta).toEqual({ orgRoleGuardAllowsScopeDeputy: true })
  })

  it('OPG-R2: DEPUTY_ADMIN は URL 直打ちでも拒否されず、一覧が出て作成ボタンは出ない', async () => {
    Object.assign(access, { role: 'DEPUTY_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: true })
    expect(await enterByUrl(pagePath, declaredMeta)).toBe(false)

    const w = await mountSuspended(OrgPermissionGroupsPage)
    await flushPromises()
    expect(getPermissionGroupsMock).toHaveBeenCalledWith('org-1')
    expect(w.text()).toContain('会計の係')
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
    expect(w.find('[data-testid="permission-groups-admin-only-notice"]').exists()).toBe(true)
    expect(navigateToMock).not.toHaveBeenCalled()
  })

  it('OPG-R3: ADMIN は通過し、作成ボタンが出る', async () => {
    Object.assign(access, { role: 'ADMIN', scopeAdmin: true, scopeAdminOrDeputy: true })
    expect(await enterByUrl(pagePath, declaredMeta)).toBe(false)
    Object.assign(shell, { canGrant: true, roleName: 'ADMIN', canView: true })
    const w = await mountSuspended(OrgPermissionGroupsPage)
    await flushPromises()
    expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(true)
  })

  it.each([
    ['MEMBER', { role: 'MEMBER', scopeAdmin: false, scopeAdminOrDeputy: false }],
    ['SYSTEM_ADMIN 単独', { role: 'SYSTEM_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: false }],
    ['部外者（未所属）', { role: null, scopeAdmin: false, scopeAdminOrDeputy: false }],
  ])('OPG-R4 %s: URL 直打ちでミドルウェアがルートを拒否する', async (_label, state) => {
    Object.assign(access, state)
    expect(await enterByUrl(pagePath, declaredMeta)).toBe(true)
  })

  it('OPG-R4 部外者（権限情報が 403）: ルートを拒否する', async () => {
    access.loadResult = { ok: false, error: { statusCode: 403, response: { status: 403 } } }
    expect(await enterByUrl(pagePath, declaredMeta)).toBe(true)
  })

  it('OPG-R5: 宣言の無い管理者ページは DEPUTY_ADMIN を従来どおり拒否し、SYSTEM_ADMIN は従来どおり通す', async () => {
    Object.assign(access, { role: 'DEPUTY_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: true })
    expect(await enterByUrl(analyticsPath, {})).toBe(true)
    Object.assign(access, { role: 'SYSTEM_ADMIN', scopeAdmin: false, scopeAdminOrDeputy: false })
    expect(await enterByUrl(analyticsPath, {})).toBe(false)
  })
})
