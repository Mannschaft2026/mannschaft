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
  startHooks: [] as Array<() => void>,
  scopeSlug: null as string | null,
  isAdminOrDeputy: true,
}))

mockNuxtImport('navigateTo', () => mocks.navigateTo)
mockNuxtImport('useNuxtApp', () => () => ({
  $i18n: { t: (key: string) => key },
  $toast: { add: mocks.toastAdd },
  hook: (name: string, cb: () => void) => { if (name === 'page:loading:start') mocks.startHooks.push(cb) },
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

/** 後発の遷移が始まったこと（page:loading:start）を通知する。 */
function startAnotherNavigation() {
  for (const cb of mocks.startHooks) cb()
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.startHooks.length = 0
  mocks.scopeSlug = null
  mocks.isAdminOrDeputy = true
  mocks.ensureLoaded.mockResolvedValue({ ok: true })
  mocks.loadPermissions.mockResolvedValue({ ok: true })
})

describe('admin-console: 数値 ID の URL を slug 版へ寄せる', () => {
  it('AC-NUM-1: 所属する数値 ID は slug 版へリダイレクト（path 後半・query・hash 保持。replace/push は元の遷移を引き継ぐ）', async () => {
    mocks.scopeSlug = 'my-team'
    await run(route('/teams/1/admin/settings', '1', { tab: 'a' }, '#x'))
    expect(mocks.navigateTo).toHaveBeenCalledWith(
      { path: '/teams/my-team/admin/settings', query: { tab: 'a' }, hash: '#x' },
    )
    expect(mocks.loadPermissions).not.toHaveBeenCalled()
  })

  it('AC-NUM-1b: リダイレクトは replace を指定しない（SPA の push で直前の履歴を上書きしない）', async () => {
    mocks.scopeSlug = 'my-team'
    await run(route('/teams/1/admin/settings', '1'))
    expect(mocks.navigateTo.mock.calls[0]).toHaveLength(1)
  })

  it('AC-NUM-1: 組織も同様', async () => {
    mocks.scopeSlug = 'my-org'
    await run(route('/organizations/1/admin/settings', '1'))
    expect(mocks.navigateTo).toHaveBeenCalledWith(
      { path: '/organizations/my-org/admin/settings', query: {}, hash: '' },
    )
  })

  it('AC-NUM-2: 所属外の数値 ID は権限なしと同じ扱い（権限 API を呼ばない）', async () => {
    mocks.scopeSlug = null
    await run(route('/teams/999/admin/settings', '999'))
    expect(mocks.loadPermissions).not.toHaveBeenCalled()
    expect(mocks.toastAdd).not.toHaveBeenCalled()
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

  it('遷移競合: 所属一覧の取得中に別の遷移が始まったら、古い応答でリダイレクトしない', async () => {
    mocks.scopeSlug = 'my-team'
    mocks.ensureLoaded.mockImplementation(async () => {
      startAnotherNavigation()
      return { ok: true }
    })
    await expect(run(route('/teams/1/admin/settings', '1'))).resolves.toBeUndefined()
    expect(mocks.navigateTo).not.toHaveBeenCalled()
    expect(mocks.toastAdd).not.toHaveBeenCalled()
  })

  it('遷移競合: 所属外の判定でも、古い応答で拒否トースト・誘導を出さない', async () => {
    mocks.scopeSlug = null
    mocks.ensureLoaded.mockImplementation(async () => {
      startAnotherNavigation()
      return { ok: true }
    })
    await expect(run(route('/teams/999/admin/settings', '999'))).resolves.toBeUndefined()
    expect(mocks.navigateTo).not.toHaveBeenCalled()
    expect(mocks.toastAdd).not.toHaveBeenCalled()
  })

  it('遷移競合: 取得失敗でも、古い応答なら 503 を投げない', async () => {
    mocks.ensureLoaded.mockImplementation(async () => {
      startAnotherNavigation()
      return { ok: false, error: new Error('boom') }
    })
    await expect(run(route('/teams/1/admin/settings', '1'))).resolves.toBeUndefined()
  })

  it('遷移競合: slug 経路の権限取得中に別の遷移が始まったら、拒否トースト・503 を出さない', async () => {
    mocks.isAdminOrDeputy = false
    mocks.loadPermissions.mockImplementation(async () => {
      startAnotherNavigation()
      return { ok: true }
    })
    await expect(run(route('/teams/my-team/admin/settings', 'my-team'))).resolves.toBeUndefined()
    expect(mocks.navigateTo).not.toHaveBeenCalled()
    expect(mocks.toastAdd).not.toHaveBeenCalled()
  })

  it('エンコード混用: /teams/%31/... は識別子セグメントだけを置換し、別 URL を作らない', async () => {
    mocks.scopeSlug = 'my-team'
    await run(route('/teams/%31/admin/settings', '1', { tab: 'a' }, '#x'))
    expect(mocks.navigateTo).toHaveBeenCalledWith(
      { path: '/teams/my-team/admin/settings', query: { tab: 'a' }, hash: '#x' },
    )
  })

  it('エンコード混用: 後半にエンコード済み文字があっても保持する', async () => {
    mocks.scopeSlug = 'my-team'
    await run(route('/teams/1/admin/a%20b', '1'))
    expect(mocks.navigateTo).toHaveBeenCalledWith(
      { path: '/teams/my-team/admin/a%20b', query: {}, hash: '' },
    )
  })
})
