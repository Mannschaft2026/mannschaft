// CMP-261226-1955: 共有設定の保存に付けた時間の上限が、実際の useApi の認証更新・再送を壊さないこと。
// 本物の useApi と ofetch を通し、外への通信だけを偽物にする。
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useAuthStore } from '~/stores/useAuthStore'
import { useServiceRecordApi } from '~/composables/useServiceRecordApi'
import { disarmProactiveRefresh } from '~/composables/useApi'

const external = vi.hoisted(() => ({ fetch: vi.fn<typeof fetch>() }))
vi.mock('ofetch', async (importOriginal) => {
  const original = await importOriginal<typeof import('ofetch')>()
  return { ...original, ofetch: original.ofetch.create({}, { fetch: external.fetch }) }
})
vi.mock('~/composables/useApiBaseUrl', () => ({ resolveApiBaseUrl: () => 'http://synthetic.invalid' }))
mockNuxtImport('navigateTo', () => vi.fn())

const json = (data: unknown, status = 200) =>
  new Response(JSON.stringify(data), { status, headers: { 'Content-Type': 'application/json' } })

describe('共有設定の保存', () => {
  beforeEach(() => external.fetch.mockReset())

  it('401 なら認証を更新し、同じ本文を新しい資格で 1 回だけ送り直して成功する', async () => {
    const auth = useAuthStore()
    vi.spyOn(auth, 'clearUserCaches').mockResolvedValue()
    await auth.setUser({ id: 1, email: 'synthetic@example.invalid', fullName: 'Synthetic', profileImageUrl: null })
    auth.setTokens('old', 'old-refresh')
    // 失効時刻が無いと、先回りの認証更新が待たずに繰り返される
    localStorage.setItem('tokenExpiresAt', String(Date.now() + 15 * 60_000))
    const saved = { data: { teamId: 42, isDashboardEnabled: true, isReactionEnabled: false } }
    const sent: [string, unknown][] = []
    external.fetch.mockImplementation(async (request, options) => {
      if (String(request).endsWith('/api/v1/auth/refresh')) {
        return json({ data: { accessToken: 'new', refreshToken: 'new-refresh' } })
      }
      // アプリの起動時に走る別の通信は数えない
      if (!String(request).endsWith('/service-records/settings')) return json({ data: {} })
      const authorization = new Headers(options?.headers).get('Authorization') ?? ''
      sent.push([authorization, options?.body])
      return authorization === 'Bearer new' ? json(saved) : json({ error: { code: 'AUTH_007' } }, 401)
    })
    const { updateSettings, isUpdatingSettings } = useServiceRecordApi()
    try {
      const write = updateSettings('s', { isDashboardEnabled: true })
      expect(isUpdatingSettings('s')).toBe(true)
      expect(await write).toEqual(saved)
      const body = JSON.stringify({ isDashboardEnabled: true })
      expect(sent).toEqual([['Bearer old', body], ['Bearer new', body]])
      await vi.waitFor(() => expect(isUpdatingSettings('s')).toBe(false))
    } finally {
      disarmProactiveRefresh(auth)
      localStorage.removeItem('tokenExpiresAt')
    }
  })
})
