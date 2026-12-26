import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { RouteLocationNormalized } from 'vue-router'
import guard from '~/middleware/confirmable-notification-guard'
import { useScopeNotFound } from '~/composables/useScopeNotFound'

/**
 * CMP-261124-0159 PR-F2d: 確認通知設定のルートガードの拒否は、
 * トースト・リダイレクト・全画面エラーではなく setRouteDenied で親シェルへ伝え、共通の「見つかりません」にする。
 *   CNG-1 権限情報が 403/404 → ルートを拒否（全画面エラーにしない）
 *   CNG-2 資格なし → トースト・リダイレクトせず拒否
 *   CNG-3 資格あり → 通過し、以前の拒否を解除
 *   CNG-4 取得失敗（5xx・通信断）→ 503 fatal（拒否にしない）
 *
 * CMP-261020-1531 PR-A2（AC-1531-05）: 資格は /me/permissions の canManageConfirmable（BE の判定値）をそのまま使う。
 * useRoleAccess を独自の式でモックせず、API 境界（useApi）だけをモックして API の値がガードまで伝わることを検証する。
 * 新 BE では委任なしの DEPUTY_ADMIN が通り、SEND_NOTIFICATION 付きの MEMBER は拒否される。値の無い旧 BE だけ代用の式
 * （ADMIN、または SEND_NOTIFICATION を持つ DEPUTY_ADMIN）で判定する。middleware はレンズの状態を受け取らない（資格だけで判定）。
 */
const navigate = vi.fn()
mockNuxtImport('navigateTo', () => (...args: unknown[]) => navigate(...args))

const { apiMock } = vi.hoisted(() => ({ apiMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))

type PermissionResponse = Record<string, unknown>
let response: PermissionResponse | Error

const path = '/teams/secret/settings/confirmable-notifications'
function route(): RouteLocationNormalized {
  return { path, fullPath: path, hash: '', params: { slug: 'secret' }, query: {}, name: undefined, matched: [], meta: {}, redirectedFrom: undefined }
}

let toastAdd: ReturnType<typeof vi.fn>
beforeEach(() => {
  navigate.mockReset()
  response = { roleName: null, permissions: [] }
  apiMock.mockReset().mockImplementation((url: string) => {
    if (!url.endsWith('/me/permissions')) return Promise.resolve({ data: [] })
    return response instanceof Error ? Promise.reject(response) : Promise.resolve({ data: response })
  })
  useScopeNotFound().setRouteDenied(path, false)
  const nuxtApp = useNuxtApp()
  toastAdd = vi.fn()
  if (nuxtApp.$toast) (nuxtApp.$toast as { add: unknown }).add = toastAdd
  else nuxtApp.provide('toast', { add: toastAdd })
})

function httpError(status: number) {
  return Object.assign(new Error(`HTTP ${status}`), { statusCode: status, response: { status } })
}

describe('confirmable-notification-guard: 拒否は ScopeNotFound に寄せる', () => {
  it.each([
    ['CNG-1 403', httpError(403)],
    ['CNG-1 404', httpError(404)],
  ])('%s: 全画面エラーを出さずルートを拒否する', async (_l, error) => {
    response = error
    await expect(guard(route(), route())).resolves.toBeUndefined()
    expect(useScopeNotFound().isRouteDenied(path)).toBe(true)
    expect(navigate).not.toHaveBeenCalled()
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it.each([
    { label: '旧 BE の非所属（roleName=null）', perm: { roleName: null, permissions: [] } },
    { label: '旧 BE の MEMBER', perm: { roleName: 'MEMBER', permissions: [] } },
    { label: '旧 BE の委任なしの DEPUTY_ADMIN（既知の制約）', perm: { roleName: 'DEPUTY_ADMIN', permissions: [] } },
    { label: '旧 BE の SEND_NOTIFICATION 付き MEMBER（BE の送信は 403）', perm: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'] } },
    { label: '新 BE の SEND_NOTIFICATION 付き MEMBER（canManageConfirmable=false）', perm: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false } },
    { label: '新 BE の非所属（canManageConfirmable=false）', perm: { roleName: null, permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false } },
    { label: '新 BE の明示 false の DEPUTY_ADMIN（permissions に SEND_NOTIFICATION があっても代用しない）', perm: { roleName: 'DEPUTY_ADMIN', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: false } },
  ])('CNG-2 / AC-1531-05: $label はトースト・リダイレクトせず拒否する', async ({ perm }) => {
    response = perm
    await guard(route(), route())
    expect(useScopeNotFound().isRouteDenied(path)).toBe(true)
    expect(navigate).not.toHaveBeenCalled()
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it.each([
    { label: '旧 BE の ADMIN', perm: { roleName: 'ADMIN', permissions: [] } },
    { label: '旧 BE の SEND_NOTIFICATION を持つ DEPUTY_ADMIN', perm: { roleName: 'DEPUTY_ADMIN', permissions: ['SEND_NOTIFICATION'] } },
    { label: '新 BE の ADMIN（canManageConfirmable=true）', perm: { roleName: 'ADMIN', permissions: [], scopeAdmin: true, scopeAdminOrDeputy: true, canManageConfirmable: true } },
    { label: '新 BE の委任なしの DEPUTY_ADMIN（V216 の既定付与で canManageConfirmable=true）', perm: { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true } },
  ])('CNG-3 / AC-1531-05: $label は通過し、以前の拒否を解除する', async ({ perm }) => {
    useScopeNotFound().setRouteDenied(path, true)
    response = perm
    await guard(route(), route())
    expect(useScopeNotFound().isRouteDenied(path)).toBe(false)
  })

  it.each([
    ['500', httpError(500)],
    ['通信断', new Error('fetch failed')],
  ])('CNG-4 %s: 503 fatal で伝える（拒否にしない）', async (_l, error) => {
    response = error
    await expect(guard(route(), route())).rejects.toMatchObject({ statusCode: 503, fatal: true })
    expect(useScopeNotFound().isRouteDenied(path)).toBe(false)
  })

  it('AC-1531-17: ガード 1 回あたり /me/permissions は 1 回だけ（判定値は同じ応答に載る）', async () => {
    response = { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true }
    await guard(route(), route())
    expect(apiMock.mock.calls.map(c => String(c[0]))).toEqual(['/api/v1/teams/secret/me/permissions'])
  })
})
