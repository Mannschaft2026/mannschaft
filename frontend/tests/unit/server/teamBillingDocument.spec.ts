// @vitest-environment node
import { loadNuxtConfig } from '@nuxt/kit'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createApp, defineEventHandler, toWebHandler } from 'h3'

const fetchApi = vi.fn()

mockNuxtImport('useRuntimeConfig', () => () => ({
  internalApiBase: 'http://backend.internal',
  public: { apiBase: '' },
}))

beforeEach(() => {
  vi.resetModules()
  fetchApi.mockReset()
  vi.stubGlobal('$fetch', fetchApi)
})

afterEach(() => vi.unstubAllGlobals())

async function requestDocument(path: string, options?: RequestInit) {
  const { default: middleware } = await import('../../../server/middleware/extended-scope-closure')
  const app = createApp()
  app.use(defineEventHandler((event) => {
    event.context.nuxt = { prerenderRoutes: ['/kept'] }
  }))
  app.use(middleware)
  app.use(defineEventHandler((event) => ({ nuxt: event.context.nuxt })))
  return toWebHandler(app)(new Request(`http://frontend.local${path}`, options))
}

function featureFlag(enabled: boolean) {
  return { data: [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled }] }
}

describe('チーム請求設定を URL から直接表示する', () => {
  it('初回の請求画面表示で再最適化が起きないよう Stripe JS を事前最適化する', async () => {
    const config = await loadNuxtConfig({
      cwd: process.cwd(), envName: 'development', dotenv: false, rcFile: false, globalRc: false,
    })

    expect(config.vite?.optimizeDeps?.include).toContain('@stripe/stripe-js')
  })

  it('公開フラグ確認と現行 slug 解決後にクライアント描画を選ぶ', async () => {
    fetchApi.mockResolvedValueOnce(featureFlag(true)).mockResolvedValueOnce({ status: 'CURRENT' })

    const response = await requestDocument('/TEAMS/Current-Team/Settings/Billing/')

    expect(response.status).toBe(200)
    expect(await response.json()).toEqual({ nuxt: { prerenderRoutes: ['/kept'], noSSR: true } })
    expect(fetchApi).toHaveBeenNthCalledWith(1, '/api/v1/public/feature-flags', expect.anything())
    expect(fetchApi).toHaveBeenNthCalledWith(2, '/api/v1/public/teams/slug-resolve', {
      baseURL: 'http://backend.internal', query: { slug: 'Current-Team' }, timeout: 5_000, retry: 0,
    })
  })

  it('旧 slug はサブパスとクエリを維持して HTTP 301 を返す', async () => {
    fetchApi.mockResolvedValueOnce(featureFlag(true))
      .mockResolvedValueOnce({ status: 'MOVED', canonicalSlug: 'current-team' })

    const response = await requestDocument('/teams/old-team/settings/billing/?tab=plan&v=1&v=%2F')

    expect(response.status).toBe(301)
    expect(response.headers.get('location')).toBe('/teams/current-team/settings/billing/?tab=plan&v=1&v=%2F')
  })

  it('閉鎖中は旧 slug 解決より先に HTTP 404 を返す', async () => {
    fetchApi.mockResolvedValueOnce(featureFlag(false))

    const response = await requestDocument('/teams/old-team/settings/billing')

    expect(response.status).toBe(404)
    expect(await response.json()).toMatchObject({ data: { reason: 'FEATURE_DISABLED' } })
    expect(fetchApi).toHaveBeenCalledTimes(1)
  })

  it('不正なエンコードの slug は検索せずクライアント描画に進む', async () => {
    fetchApi.mockResolvedValueOnce(featureFlag(true))

    const response = await requestDocument('/teams/%FF/settings/billing')

    expect(response.status).toBe(200)
    expect(await response.json()).toEqual({ nuxt: { prerenderRoutes: ['/kept'], noSSR: true } })
    expect(fetchApi).toHaveBeenCalledTimes(1)
  })

  it('旧 slug 解決の通信障害時もクライアントの認証と権限判定に進む', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    fetchApi.mockResolvedValueOnce(featureFlag(true)).mockRejectedValueOnce(new Error('timeout'))

    try {
      const response = await requestDocument('/teams/current-team/settings/billing')

      expect(response.status).toBe(200)
      expect(await response.json()).toEqual({ nuxt: { prerenderRoutes: ['/kept'], noSSR: true } })
      expect(warn).toHaveBeenCalledWith('[slugRedirect] slug 解決に失敗しました', {
        path: '/teams/current-team/settings/billing',
      })
    } finally {
      warn.mockRestore()
    }
  })

  it.each(['/teams/old-team', '/teams/old-team/settings', '/organizations/old-org/settings/billing'])(
    '対象外の %s は既存の SSR に進む', async (path) => {
      fetchApi.mockResolvedValueOnce(featureFlag(true))

      const response = await requestDocument(path)

      expect(response.status).toBe(200)
      expect(await response.json()).toEqual({ nuxt: { prerenderRoutes: ['/kept'] } })
      expect(fetchApi).toHaveBeenCalledTimes(1)
    },
  )

  it('POST は請求 URL と一致しても文書の描画設定を変更しない', async () => {
    const response = await requestDocument('/teams/old-team/settings/billing', { method: 'POST' })

    expect(response.status).toBe(200)
    expect(await response.json()).toEqual({ nuxt: { prerenderRoutes: ['/kept'] } })
    expect(fetchApi).not.toHaveBeenCalled()
  })
})
