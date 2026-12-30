import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'

/**
 * CMP-261224-2207 AC-28/29: 公開のメンテナンス状態 API の呼び出し。
 * 取得は利用者の操作ではないので、429・5xx でもトーストを出さず、呼び出し元へ失敗を返す（呼び出し元が直前の状態を保つ）。
 */
const external = vi.hoisted(() => ({ fetch: vi.fn<typeof fetch>(), toastAdd: vi.fn(), navigate: vi.fn() }))
vi.mock('ofetch', async (importOriginal) => {
  const original = await importOriginal<typeof import('ofetch')>()
  return { ...original, ofetch: original.ofetch.create({}, { fetch: external.fetch }) }
})
mockNuxtImport('navigateTo', () => external.navigate)

const json = (data: unknown, status: number) =>
  new Response(JSON.stringify(data), { status, headers: { 'Content-Type': 'application/json' } })

beforeEach(() => {
  external.fetch.mockReset()
  external.toastAdd.mockReset()
  external.navigate.mockReset()
  const toast = useNuxtApp().$toast as { add: (opts: unknown) => void }
  vi.spyOn(toast, 'add').mockImplementation((opts) => external.toastAdd(opts))
})
afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

/** 実装が $fetch・ofetch・useApi のどれを使っても、同じ偽の通信先へ届くようにする。 */
async function fetchStatus() {
  const { ofetch } = await import('ofetch')
  vi.stubGlobal('$fetch', ofetch)
  const { useMaintenanceStatusApi } = await import('~/composables/useMaintenanceStatusApi')
  return useMaintenanceStatusApi().fetchStatus()
}

describe('公開のメンテナンス状態 API', () => {
  it('公開パスを GET し、応答の data をそのまま返す', async () => {
    external.fetch.mockResolvedValue(json({ data: { mode: 'READ_ONLY', upcoming: [] } }, 200))
    const res = await fetchStatus()
    expect(external.fetch).toHaveBeenCalledTimes(1)
    const [request, init] = external.fetch.mock.calls[0]!
    expect(String(request instanceof Request ? request.url : request)).toMatch(/\/api\/v1\/public\/maintenance-status$/)
    expect((init?.method ?? 'GET').toUpperCase()).toBe('GET')
    expect(res.data?.mode).toBe('READ_ONLY')
  })

  it.each([429, 500, 503])('%i ではトーストもログイン遷移もせず、失敗を返す', async (status) => {
    external.fetch.mockResolvedValue(json({ error: 'x' }, status))
    await expect(fetchStatus()).rejects.toThrow()
    // 5xx の集約トースト（500ms）を待つ
    await new Promise((r) => setTimeout(r, 700))
    expect(external.toastAdd).not.toHaveBeenCalled()
    expect(external.navigate).not.toHaveBeenCalled()
  })
})
