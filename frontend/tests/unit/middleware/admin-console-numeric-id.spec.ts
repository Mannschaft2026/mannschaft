// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { RouteLocationNormalized } from 'vue-router'
import adminConsoleMiddleware from '~/middleware/admin-console'

/**
 * CMP-260902-1016: 数値 ID の URL（/teams/1/admin/settings）を slug 版へ寄せる。
 * me/permissions は slug 専用（数値 ID だと 404 → 503 になっていた）ため、権限判定の前に所属一覧で slug を解決する。
 *
 *   AC-NUM-1 所属する数値 ID → slug 版の同じ path へ replace リダイレクト（path 後半・query・hash を保持）。権限 API は呼ばない
 *   AC-NUM-2 所属外の数値 ID → 権限なしと同じ扱い（トースト＋スコープトップ）。権限 API は呼ばない
 *   AC-NUM-3 所属一覧の取得失敗 → 503
 *   AC-NUM-4 slug 経路は従来どおり（所属一覧を引かない）
 */

const mocks = vi.hoisted(() => ({
  navigateTo: vi.fn((to: unknown) => ({ redirectedTo: to })),
  toastAdd: vi.fn(),
  loadPermissions: vi.fn(async () => ({ ok: true }) as { ok: true } | { ok: false, error: unknown }),
  ensureLoaded: vi.fn(async () => ({ ok: true }) as { ok: true } | { ok: false, error: unknown }),
  scopeSlug: null as string | null,
  isAdminOrDeputy: true,
}))

mockNuxtImport('navigateTo', () => mocks.navigateTo)
mockNuxtImport('useNuxtApp', () => () => ({
  $i18n: { t: (key: string) => key },
  $toast: { add: mocks.toastAdd },
}))
mockNuxtImport('useRoleAccess', () => () => ({
  loadPermissions: mocks.loadPermissions,
  isAdminOrDeputy: ref(mocks.isAdminOrDeputy),
}))
mockNuxtImport('useMyScopeNumericId', () => () => ({
  ensureLoaded: mocks.ensureLoaded,
  scopeSlug: ref(mocks.scopeSlug),
}))

function route(path: string, slug: string, query: Record<string, string> = {}, hash = ''): RouteLocationNormalized {
  return { path, fullPath: path, params: { slug }, query, hash } as unknown as RouteLocationNormalized
}

async function run(to: RouteLocationNormalized) {
  return await adminConsoleMiddleware(to, route('/dashboard', ''))
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.scopeSlug = null
  mocks.isAdminOrDeputy = true
  mocks.ensureLoaded.mockResolvedValue({ ok: true })
  mocks.loadPermissions.mockResolvedValue({ ok: true })
})

describe('admin-console: 数値 ID の URL を slug 版へ寄せる', () => {
  it('AC-NUM-1: 所属する数値 ID は slug 版へ replace リダイレクト（path 後半・query・hash 保持）', async () => {
    mocks.scopeSlug = 'my-team'
    await run(route('/teams/1/admin/settings', '1', { tab: 'a' }, '#x'))
    expect(mocks.navigateTo).toHaveBeenCalledWith(
      { path: '/teams/my-team/admin/settings', query: { tab: 'a' }, hash: '#x' },
      { replace: true },
    )
    expect(mocks.loadPermissions).not.toHaveBeenCalled()
  })

  it('AC-NUM-1: 組織も同様', async () => {
    mocks.scopeSlug = 'my-org'
    await run(route('/organizations/1/admin/settings', '1'))
    expect(mocks.navigateTo).toHaveBeenCalledWith(
      { path: '/organizations/my-org/admin/settings', query: {}, hash: '' },
      { replace: true },
    )
  })

  it('AC-NUM-2: 所属外の数値 ID は権限なしと同じ扱い（権限 API を呼ばない）', async () => {
    mocks.scopeSlug = null
    await run(route('/teams/999/admin/settings', '999'))
    expect(mocks.loadPermissions).not.toHaveBeenCalled()
    expect(mocks.toastAdd).toHaveBeenCalledTimes(1)
    expect(mocks.navigateTo).toHaveBeenCalledWith('/teams/999')
  })

  it('AC-NUM-3: 所属一覧の取得失敗は 503', async () => {
    mocks.ensureLoaded.mockResolvedValue({ ok: false, error: new Error('boom') })
    await expect(run(route('/teams/1/admin/settings', '1'))).rejects.toMatchObject({ statusCode: 503 })
    expect(mocks.navigateTo).not.toHaveBeenCalled()
    expect(mocks.loadPermissions).not.toHaveBeenCalled()
  })

  it('AC-NUM-4: slug 経路は所属一覧を引かず従来どおり通す', async () => {
    await expect(run(route('/teams/my-team/admin/settings', 'my-team'))).resolves.toBeUndefined()
    expect(mocks.ensureLoaded).not.toHaveBeenCalled()
    expect(mocks.loadPermissions).toHaveBeenCalledTimes(1)
  })
})
