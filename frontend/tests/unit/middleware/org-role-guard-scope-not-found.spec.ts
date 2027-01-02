import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { RouteLocationNormalized } from 'vue-router'
import orgRoleGuard from '~/middleware/org-role-guard'
import { useScopeNotFound } from '~/composables/useScopeNotFound'

/**
 * CMP-261125-1108 実機 NG（AC-4 / AC-5）: 組織の管理者専用ページ（analytics 等。budget は閲覧権限を別途判定）の直リンク防御。
 *
 *   ORG-G1 権限情報が 404（不存在 slug）→ 全画面の汎用エラー（503 fatal）にせず、ルートを拒否して
 *          シェル内の ScopeNotFound に任せる（チーム側の不存在 slug と同じ見え方）
 *   ORG-G2 権限情報が 403 → 同上
 *   ORG-G3 正常応答で未所属（roleName=null。SYSTEM_ADMIN 単独もここに入る）・MEMBER・DEPUTY_ADMIN → トースト・リダイレクトせず、ルートを拒否する
 *          （方針「非所属・権限なし→見つかりません」。トーストが所属・権限の有無を示唆しないように）
 *   ORG-G4 ADMIN → 通過し、同じパスの以前の拒否を解除する
 *   ORG-G5 取得失敗（5xx・通信断）→ 従来どおり 503 fatal（権限なしに誤倒ししない）
 */
const navigate = vi.fn()
mockNuxtImport('navigateTo', () => (...args: unknown[]) => navigate(...args))

/** `/me/permissions` の応答（または失敗）。useRoleAccess は本物を通し、API の呼び出しだけを差し替える。 */
type Permissions = { roleName: string | null, permissions: string[], scopeAdmin: boolean, scopeAdminOrDeputy: boolean }
let response: Permissions
let failure: unknown
const api = vi.fn()
mockNuxtImport('useApi', () => () => api)

/** 実 BE（GET /organizations/{slug}/me/permissions）が主体ごとに返す形。SYSTEM_ADMIN 単独は所属が無いので roleName=null。 */
const responses = {
  XA: { roleName: 'ADMIN', permissions: [], scopeAdmin: true, scopeAdminOrDeputy: true },
  'XD-': { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true },
  XM: { roleName: 'MEMBER', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false },
  SA: { roleName: null, permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false },
  SUPPORTER: { roleName: 'SUPPORTER', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false },
} satisfies Record<string, Permissions>

const path = '/organizations/no-such-org-xyz/analytics'
const notificationCreditsPath = '/organizations/no-such-org-xyz/settings/notification-credits'
const permissionGroupsPath = '/organizations/no-such-org-xyz/permission-groups'
function route(routePath = path, meta: RouteLocationNormalized['meta'] = {}): RouteLocationNormalized {
  return {
    path: routePath,
    fullPath: routePath,
    hash: '',
    params: { slug: 'no-such-org-xyz' },
    query: {},
    name: undefined,
    matched: [],
    meta,
    redirectedFrom: undefined,
  }
}

let toastAdd: ReturnType<typeof vi.fn>
beforeEach(() => {
  navigate.mockReset()
  response = responses.SA
  failure = undefined
  api.mockReset()
  api.mockImplementation(async () => {
    if (failure !== undefined) throw failure
    return { data: response }
  })
  useAuthStore().user = { id: 1 } as NonNullable<ReturnType<typeof useAuthStore>['user']>
  useScopeNotFound().setRouteDenied(path, false)
  useScopeNotFound().setRouteDenied(notificationCreditsPath, false)
  useScopeNotFound().setRouteDenied(permissionGroupsPath, false)
  const nuxtApp = useNuxtApp()
  toastAdd = vi.fn()
  if (nuxtApp.$toast) (nuxtApp.$toast as { add: unknown }).add = toastAdd
  else nuxtApp.provide('toast', { add: toastAdd })
})

describe('org-role-guard: 非所属・権限なし・不存在は ScopeNotFound に寄せる（CMP-261125-1108）', () => {
  it.each([
    ['ORG-G1 404', { statusCode: 404, response: { status: 404 } }],
    ['ORG-G2 403', { statusCode: 403, response: { status: 403 } }],
  ])('%s: 全画面エラー・トースト・リダイレクトを出さずルートを拒否する', async (_label, error) => {
    failure = error
    await expect(orgRoleGuard(route(), route())).resolves.toBeUndefined()
    expect(useScopeNotFound().isRouteDenied(path)).toBe(true)
    expect(navigate).not.toHaveBeenCalled()
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it.each(['SA', 'XD-', 'XM', 'SUPPORTER'] as const)('ORG-G3 %s: トースト・リダイレクトせずルートを拒否する', async (actor) => {
    response = responses[actor]
    await orgRoleGuard(route(), route())
    expect(api).toHaveBeenCalledWith('/api/v1/organizations/no-such-org-xyz/me/permissions')
    expect(useScopeNotFound().isRouteDenied(path)).toBe(true)
    expect(navigate).not.toHaveBeenCalled()
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it('ORG-G4 XA（ADMIN）: 通過し、以前の拒否を解除する', async () => {
    useScopeNotFound().setRouteDenied(path, true)
    response = responses.XA
    await orgRoleGuard(route(), route())
    expect(useScopeNotFound().isRouteDenied(path)).toBe(false)
    expect(navigate).not.toHaveBeenCalled()
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it.each([
    ['XA', false],
    ['SA', true],
    ['XD-', true],
  ] as const)('通知クレジットの直URL（対象組織の ADMIN 割当を要求）: %s の拒否=%s', async (actor, denied) => {
    response = responses[actor]
    useScopeNotFound().setRouteDenied(notificationCreditsPath, !denied)
    await orgRoleGuard(route(notificationCreditsPath, { requiresOrgScopeAdmin: true }), route())
    expect(useScopeNotFound().isRouteDenied(notificationCreditsPath)).toBe(denied)
    expect(navigate).not.toHaveBeenCalled()
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it.each([
    ['XA', false],
    ['XD-', false],
    ['XM', true],
    ['SA', true],
  ] as const)('権限グループ一覧の直URL（副管理者も閲覧）: %s の拒否=%s', async (actor, denied) => {
    response = responses[actor]
    useScopeNotFound().setRouteDenied(permissionGroupsPath, !denied)
    await orgRoleGuard(route(permissionGroupsPath, { orgRoleGuardAllowsScopeDeputy: true }), route())
    expect(useScopeNotFound().isRouteDenied(permissionGroupsPath)).toBe(denied)
    expect(navigate).not.toHaveBeenCalled()
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it.each([
    ['500', { statusCode: 500, response: { status: 500 } }],
    ['通信断', new Error('fetch failed')],
  ])('ORG-G5 %s: 従来どおり 503 fatal で伝える（拒否にしない）', async (_label, error) => {
    failure = error
    await expect(orgRoleGuard(route(), route())).rejects.toMatchObject({ statusCode: 503, fatal: true })
    expect(useScopeNotFound().isRouteDenied(path)).toBe(false)
  })
})

describe('組織予算の閲覧権限', () => {
  const budgetPath = '/organizations/no-such-org-xyz/budget'
  const source = readFileSync(resolve(__dirname, '../../../app/pages/organizations/[slug]/budget.vue'), 'utf-8')
  const metaBlock = source.match(/definePageMeta\(\{([\s\S]*?)\}\)/)?.[1] ?? ''
  const meta = /orgBudgetView:\s*true/.test(metaBlock) ? { orgBudgetView: true } : {}
  it('画面がガード・閲覧条件・組織ごとのkeyを宣言する', () => {
    expect(metaBlock).toContain("'org-role-guard'")
    expect(meta).toEqual({ orgBudgetView: true })
    expect(metaBlock).toMatch(/key:\s*route\s*=>\s*route\.path/)
  })
  it('宣言のない他画面は権限付き副管理者も拒否する', async () => {
    response = { ...responses['XD-'], permissions: ['BUDGET_VIEW'] }
    await orgRoleGuard(route(path), route())
    expect(useScopeNotFound().isRouteDenied(path)).toBe(true)
  })
  it('組織を切替えた際は各組織の権限で判定する', async () => {
    const first = { ...route('/organizations/alpha/budget', meta), params: { slug: 'alpha' } }
    const second = { ...route('/organizations/beta/budget', meta), params: { slug: 'beta' } }
    response = { ...responses['XD-'], permissions: ['BUDGET_VIEW'] }
    await orgRoleGuard(first, route())
    expect(useScopeNotFound().isRouteDenied(first.path)).toBe(false)
    response = responses['XD-']
    await orgRoleGuard(second, first)
    expect(useScopeNotFound().isRouteDenied(second.path)).toBe(true)
    expect(api).toHaveBeenCalledWith('/api/v1/organizations/alpha/me/permissions')
    expect(api).toHaveBeenCalledWith('/api/v1/organizations/beta/me/permissions')
  })
  it('権限取得が失敗すると閲覧を許可しない', async () => {
    failure = { statusCode: 403, response: { status: 403 } }
    await orgRoleGuard(route(budgetPath, meta), route())
    expect(useScopeNotFound().isRouteDenied(budgetPath)).toBe(true)
  })
  it('ADMIN限定指定と同時なら副管理者を拒否する', async () => {
    response = { ...responses['XD-'], permissions: ['BUDGET_VIEW'] }
    await orgRoleGuard(route(budgetPath, { orgBudgetView: true, requiresOrgScopeAdmin: true }), route())
    expect(useScopeNotFound().isRouteDenied(budgetPath)).toBe(true)
  })
  it.each([
    ['ADMIN', responses.XA, false],
    ['副管理者 VIEW', { ...responses['XD-'], permissions: ['BUDGET_VIEW'] }, false],
    ['副管理者 権限なし', responses['XD-'], true],
    ['副管理者 MANAGEのみ', { ...responses['XD-'], permissions: ['BUDGET_MANAGE'] }, true],
    ['MEMBER VIEW', { ...responses.XM, permissions: ['BUDGET_VIEW'] }, true],
  ])('%s', async (_name, perms, denied) => {
    response = perms
    await orgRoleGuard(route(budgetPath, meta), route())
    expect(useScopeNotFound().isRouteDenied(budgetPath)).toBe(denied)
  })
})
