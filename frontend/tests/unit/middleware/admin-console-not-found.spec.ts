// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { RouteLocationNormalized } from 'vue-router'
import adminConsoleMiddleware from '~/middleware/admin-console'

/**
 * CMP-261124-0159 PR-E2EFIX: 不在 slug の管理コンソールを、実在する非公開チームの拒否と同じ見え方にする（存在オラクルを作らない）。
 *
 *   AC-404 権限情報（me/permissions）が 404（不在 slug）→ エラー画面（503）にせず、権限なしと同じくスコープトップへ戻す
 *   AC-403 権限情報が 403 → 同じ（404 と 403 で見え方が同じ）
 *   AC-EQ  404・403・「実在するが権限なし」の 3 つで、遷移先とトーストが完全に同じ
 *   AC-5XX 取得失敗（5xx・通信断）は従来どおり 503 のフルページエラー（権限なしに倒さない）
 *   AC-OK  ADMIN / DEPUTY_ADMIN は通す
 */

const mocks = vi.hoisted(() => ({
  navigateTo: vi.fn((to: string) => ({ redirectedTo: to })),
  toastAdd: vi.fn(),
  loadResult: { ok: true } as { ok: true } | { ok: false; error: unknown },
  isAdminOrDeputy: false,
}))

mockNuxtImport('navigateTo', () => mocks.navigateTo)
mockNuxtImport('useNuxtApp', () => () => ({
  $i18n: { t: (key: string) => key },
  $toast: { add: mocks.toastAdd },
  hook: () => {},
}))
mockNuxtImport('useRoleAccess', () => () => ({
  loadPermissions: async () => mocks.loadResult,
  isAdminOrDeputy: ref(mocks.isAdminOrDeputy),
}))

function route(path: string, slug: string): RouteLocationNormalized {
  return { path, fullPath: path, params: { slug } } as unknown as RouteLocationNormalized
}

async function run(path = '/teams/ghost/admin', slug = 'ghost') {
  return await adminConsoleMiddleware(route(path, slug), route('/dashboard', ''))
}

/** 拒否の見え方（遷移先・トーストの重要度と文言キー）を比較できる形にする。 */
function outcome() {
  return {
    navigate: mocks.navigateTo.mock.calls.map(c => c[0]),
    toasts: mocks.toastAdd.mock.calls.map(c => {
      const opts = c[0] as { severity?: string; summary?: string; detail?: string }
      return [opts.severity, opts.summary, opts.detail]
    }),
  }
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.loadResult = { ok: true }
  mocks.isAdminOrDeputy = false
})

describe('admin-console: 権限情報の 403/404 は権限なしと同じ見え方（CMP-261124-0159 PR-E2EFIX）', () => {
  for (const status of [404, 403] as const) {
    it(`AC-${status}: 権限情報が ${status} でもエラー画面にせず、スコープトップへ戻す`, async () => {
      mocks.loadResult = { ok: false, error: { statusCode: status, response: { status } } }

      await expect(run()).resolves.not.toThrow()
      expect(mocks.navigateTo).toHaveBeenCalledWith('/teams/ghost')
    })
  }

  it('AC-EQ: 404・403・実在するが権限なし の 3 つで遷移先とトーストが同じ（存在オラクルを作らない）', async () => {
    mocks.loadResult = { ok: false, error: { statusCode: 404, response: { status: 404 } } }
    await run()
    const notFound = outcome()

    vi.clearAllMocks()
    mocks.loadResult = { ok: false, error: { statusCode: 403, response: { status: 403 } } }
    await run()
    const forbidden = outcome()

    vi.clearAllMocks()
    mocks.loadResult = { ok: true }
    await run()
    const noRole = outcome()

    expect(notFound).toEqual(noRole)
    expect(forbidden).toEqual(noRole)
  })

  it('AC-NOTOAST（ALIC-10）: 拒否の理由を示すトーストは、404・403・権限なしのどれでも出さない', async () => {
    for (const result of [
      { ok: false, error: { statusCode: 404, response: { status: 404 } } },
      { ok: false, error: { statusCode: 403, response: { status: 403 } } },
      { ok: true },
    ] as const) {
      vi.clearAllMocks()
      mocks.loadResult = result
      await run()
      expect(mocks.navigateTo).toHaveBeenCalledWith('/teams/ghost')
      expect(mocks.toastAdd).not.toHaveBeenCalled()
    }
  })

  it('AC-404（組織）: 組織の管理コンソールでも同じく組織トップへ戻す', async () => {
    mocks.loadResult = { ok: false, error: { statusCode: 404, response: { status: 404 } } }
    await run('/organizations/ghost/admin', 'ghost')
    expect(mocks.navigateTo).toHaveBeenCalledWith('/organizations/ghost')
  })

  it('AC-5XX: 取得失敗（500）は従来どおり 503 のフルページエラー', async () => {
    mocks.loadResult = { ok: false, error: { statusCode: 500, response: { status: 500 } } }
    await expect(run()).rejects.toMatchObject({ statusCode: 503 })
    expect(mocks.navigateTo).not.toHaveBeenCalled()
  })

  it('AC-5XX: 閉鎖（403 FEATURE_GATE_001）は権限なしに倒さない（従来どおり 503）', async () => {
    mocks.loadResult = {
      ok: false,
      error: { statusCode: 403, response: { status: 403 }, data: { error: { code: 'FEATURE_GATE_001' } } },
    }
    await expect(run()).rejects.toMatchObject({ statusCode: 503 })
  })

  it('AC-OK: ADMIN / DEPUTY_ADMIN は通す', async () => {
    mocks.isAdminOrDeputy = true
    await expect(run()).resolves.toBeUndefined()
    expect(mocks.navigateTo).not.toHaveBeenCalled()
  })
})
