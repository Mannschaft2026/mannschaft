/**
 * 試練（CMP-260902-1016 管理者向け管理メニュー）AC-6: 管理メニュー（/{teams|organizations}/[slug]/admin/settings）への
 * 直打ちを admin-console ミドルウェアが遮断する。
 *
 * 既存の deny-toast-hard-load.spec.ts は useRoleAccess をモックした「拒否時のトースト」の検証のみ。
 * ここでは API 境界（useApi）だけをモックし、本物の useRoleAccess で「URL のスコープの権限で判定する」ことを確かめる。
 * 本試練の時点で既に緑になりうる（現挙動の保全）。管理メニュー格上げ後も崩さないための番人。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { RouteLocationNormalized } from 'vue-router'

const { apiMock, navigateMock } = vi.hoisted(() => ({ apiMock: vi.fn(), navigateMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))
mockNuxtImport('navigateTo', () => (...args: unknown[]) => navigateMock(...args))

const adminConsole = (await import('~/middleware/admin-console')).default

function route(path: string, slug: string): RouteLocationNormalized {
  return { path, fullPath: path, params: { slug } } as unknown as RouteLocationNormalized
}

let roleBySlug: Record<string, { roleName: string, scopeAdmin?: boolean } | number>

beforeEach(() => {
  navigateMock.mockReset()
  roleBySlug = {}
  apiMock.mockReset().mockImplementation((url: string) => {
    const m = url.match(/^\/api\/v1\/(?:teams|organizations)\/([^/]+)\/me\/permissions$/)
    if (!m) return Promise.resolve({ data: [] })
    const entry = roleBySlug[m[1]!]
    if (entry === undefined) return Promise.reject(Object.assign(new Error('forbidden'), { statusCode: 403 }))
    if (typeof entry === 'number') return Promise.reject(Object.assign(new Error('http'), { statusCode: entry }))
    return Promise.resolve({ data: { permissions: [], ...entry } })
  })
})

/** ミドルウェアを走らせ、「通した」か「遮断した（リダイレクト or エラー）」かを返す。 */
async function run(path: string, slug: string): Promise<'pass' | 'redirect' | 'error'> {
  try {
    await adminConsole(route(path, slug), route(path, slug))
  }
  catch {
    return 'error'
  }
  return navigateMock.mock.calls.length > 0 ? 'redirect' : 'pass'
}

describe('AC-6: admin-console ミドルウェアによる管理メニューの遮断', () => {
  it.each(['team', 'organization'] as const)('AC-6: %s の ADMIN は管理メニューへ入れる', async (scope) => {
    roleBySlug.sample = { roleName: 'ADMIN', scopeAdmin: true }
    const base = scope === 'team' ? '/teams' : '/organizations'
    expect(await run(`${base}/sample/admin/settings`, 'sample')).toBe('pass')
  })

  it.each(['MEMBER', 'SUPPORTER', 'GUEST'])('AC-6: チームの %s はスコープトップへ戻される', async (roleName) => {
    roleBySlug.sample = { roleName }
    expect(await run('/teams/sample/admin/settings', 'sample')).toBe('redirect')
    expect(navigateMock).toHaveBeenCalledWith('/teams/sample')
  })

  it('AC-6: 組織の MEMBER は組織トップへ戻される', async () => {
    roleBySlug.sample = { roleName: 'MEMBER' }
    expect(await run('/organizations/sample/admin/settings', 'sample')).toBe('redirect')
    expect(navigateMock).toHaveBeenCalledWith('/organizations/sample')
  })

  it('AC-6: 非所属（権限 API が 403）は管理メニューへ通さない', async () => {
    expect(await run('/teams/sample/admin/settings', 'sample')).not.toBe('pass')
  })

  it('AC-6: 他テナントの ADMIN（team-b の ADMIN が team-a を直打ち）は URL のスコープの権限で判定して通さない', async () => {
    roleBySlug['team-b'] = { roleName: 'ADMIN', scopeAdmin: true }
    roleBySlug['team-a'] = { roleName: 'MEMBER' }
    expect(await run('/teams/team-a/admin/settings', 'team-a')).toBe('redirect')
    expect(navigateMock).toHaveBeenCalledWith('/teams/team-a')
    const permissionCalls = apiMock.mock.calls.map(c => String(c[0])).filter(u => u.endsWith('/me/permissions'))
    expect(permissionCalls).toEqual(['/api/v1/teams/team-a/me/permissions'])
  })
})
