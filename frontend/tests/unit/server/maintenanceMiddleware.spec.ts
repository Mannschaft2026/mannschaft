// @vitest-environment node
import { IncomingMessage, ServerResponse } from 'node:http'
import { Socket } from 'node:net'
import { createEvent } from 'h3'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'

/**
 * CMP-261224-2207 第3陣: 停止中のページ要求の SSR。覆う画面は 503 で返し、ページがエラーになった場合の
 * `/__nuxt_error` の描画にも状態を渡す。
 */
const fetchStatus = vi.fn()
mockNuxtImport('useRuntimeConfig', () => () => ({ internalApiBase: 'http://synthetic.invalid', public: {} }))

beforeEach(() => {
  vi.resetModules()
  fetchStatus.mockReset()
  vi.useFakeTimers({ toFake: ['Date'] })
  vi.setSystemTime(new Date('2026-12-25T12:00:00Z'))
  vi.stubGlobal('$fetch', fetchStatus)
})
afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

async function request(url: string, status: object | null) {
  fetchStatus.mockResolvedValue({ data: status })
  const req = new IncomingMessage(new Socket())
  req.method = 'GET'
  req.url = url
  const event = createEvent(req, new ServerResponse(req))
  const { default: handler } = await import('../../../server/middleware/maintenance-status')
  await handler(event)
  return {
    context: event.context.maintenanceStatus,
    status: event.node.res.statusCode,
    retryAfter: event.node.res.getHeader('retry-after'),
    cacheControl: event.node.res.getHeader('cache-control'),
  }
}

const stopped = (endsAt?: string) => ({ mode: 'MAINTENANCE', endsAt, upcoming: [] })
const errorRender = (url: string) => `/__nuxt_error?url=${encodeURIComponent(url)}&statusCode=404`

describe('停止中のページ要求の応答', () => {
  it.each(['/', '/features/chat', errorRender('/features/chat')])('%s は状態を渡し 503・no-store で返す', async (url) => {
    const res = await request(url, stopped('2026-12-25T12:10:00Z'))
    expect(res).toEqual({ context: stopped('2026-12-25T12:10:00Z'), status: 503, retryAfter: 600, cacheControl: 'no-store' })
  })

  it.each([
    ['終了予定が無い', undefined, 60],
    ['過ぎている', '2026-12-25T11:00:00Z', 60],
    ['1時間より先', '2026-12-26T12:00:00Z', 3600],
  ])('Retry-After は%sとき %s → %s 秒', async (_label, endsAt, seconds) => {
    expect((await request('/', stopped(endsAt))).retryAfter).toBe(seconds)
  })

  it.each(['/login', '/admin/maintenance', errorRender('/admin/nothing')])('覆わない画面 %s は応答を変えない', async (url) => {
    const res = await request(url, stopped())
    expect(res.status).toBe(200)
    expect(res.cacheControl).toBeUndefined()
    expect(res.context).toEqual(stopped())
  })

  it.each(['NORMAL', 'READ_ONLY'])('%s は応答を変えない', async (mode) => {
    const res = await request(errorRender('/nothing'), { mode, upcoming: [] })
    expect(res.status).toBe(200)
    expect(res.retryAfter).toBeUndefined()
  })

  it('/__nuxt_error の url が解釈できない値でも落ちず、/ とみなす', async () => {
    expect((await request(errorRender(':x'), stopped())).status).toBe(503)
  })

  it('API の要求は何もしない', async () => {
    await request('/api/v1/things', stopped())
    expect(fetchStatus).not.toHaveBeenCalled()
  })
})
