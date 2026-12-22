import { defineComponent, h, ref } from 'vue'
import type { Ref } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import type { OrgDetail } from '~/composables/useOrgDetail'

/**
 * CMP-261010-1127 AC-1127-27 / 殿の補正 中-2: 組織の fetchOrg は、チームの fetchTeam と同じ形で取り直しの結果を返す。
 *
 *   ok     … 応答を反映した
 *   denied … 403/404（詳細を閉じた）
 *   failed … その他の失敗（例外を投げない。呼び出し側が「表示の更新に失敗」を出して編集を止めるため）
 *   stale  … 後から発行した要求に追い越された（この応答は反映しない）
 *
 * 実物の useOrgDetail を通す（モックは API 境界の useApi とエラー通知だけ）。
 */

const handleApiErrorMock = vi.fn()
const apiMock = vi.fn()

vi.mock('~/composables/useErrorHandler', () => ({
  useErrorHandler: () => ({ handleApiError: handleApiErrorMock, getFieldErrors: () => ({}) }),
}))
vi.mock('~/composables/useNotification', () => ({
  useNotification: () => ({ success: vi.fn(), error: vi.fn() }),
}))
vi.mock('~/composables/useApi', () => ({ useApi: () => apiMock }))

const { useOrgDetail } = await import('~/composables/useOrgDetail')

function deferred<T = unknown>() {
  let resolve: (value: T) => void = () => {}
  let reject: (reason?: unknown) => void = () => {}
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

function httpError(status: number) {
  return Object.assign(new Error(`HTTP ${status}`), { statusCode: status, status, response: { status } })
}

function orgBody(slug: string, version: number): { data: OrgDetail } {
  return { data: { id: slug, numericId: 1, basicInfo: { name: slug }, metadata: { version } } as OrgDetail }
}

const pending: Array<{ url: string, d: ReturnType<typeof deferred<unknown>> }> = []

async function mountOrgDetail(initialSlug: string) {
  let handle: { slug: Ref<string>, detail: ReturnType<typeof useOrgDetail> } | null = null
  await mountSuspended(defineComponent({
    setup() {
      const slug = ref(initialSlug)
      handle = { slug, detail: useOrgDetail(slug) }
      return () => h('div')
    },
  }))
  if (!handle) throw new Error('harness not initialised')
  return handle as { slug: Ref<string>, detail: ReturnType<typeof useOrgDetail> }
}

describe('CMP-261010-1127 AC-1127-27: useOrgDetail.fetchOrg は取り直しの結果を返す', () => {
  beforeEach(() => {
    handleApiErrorMock.mockReset()
    apiMock.mockReset()
    pending.length = 0
    apiMock.mockImplementation((url: string) => {
      const d = deferred<unknown>()
      pending.push({ url, d })
      return d.promise
    })
  })

  it('成功は ok を返し、応答を反映する', async () => {
    const { detail } = await mountOrgDetail('org-a')
    const p = detail.fetchOrg()
    pending[0]!.d.resolve(orgBody('org-a', 3))
    await expect(p).resolves.toBe('ok')
    expect(detail.org.value?.metadata?.version).toBe(3)
  })

  it.each([403, 404])('%s は denied を返す', async (status) => {
    const { detail } = await mountOrgDetail('org-a')
    const p = detail.fetchOrg()
    pending[0]!.d.reject(httpError(status))
    await expect(p).resolves.toBe('denied')
  })

  it('その他の失敗は例外を投げずに failed を返す（今は戻り値が無く失敗を握りつぶしている）', async () => {
    const { detail } = await mountOrgDetail('org-a')
    const warm = detail.fetchOrg()
    pending[0]!.d.resolve(orgBody('org-a', 3))
    await warm
    const p = detail.fetchOrg()
    pending[1]!.d.reject(httpError(500))
    await expect(p).resolves.toBe('failed')
    expect(detail.org.value?.metadata?.version).toBe(3)
  })

  it('殿の補正 中-2: 再取得 A の後に後発 B を出し、A は stale・B は failed を返す（A の応答は反映しない）', async () => {
    const { detail } = await mountOrgDetail('org-a')
    const warm = detail.fetchOrg()
    pending[0]!.d.resolve(orgBody('org-a', 1))
    await warm

    const a = detail.fetchOrg()
    const b = detail.fetchOrg()
    pending[2]!.d.reject(httpError(503))
    await expect(b).resolves.toBe('failed')
    pending[1]!.d.resolve(orgBody('org-a', 9))
    await expect(a).resolves.toBe('stale')
    expect(detail.org.value?.metadata?.version).toBe(1)
  })

  it('別スコープへ切り替えた後に届いた応答は stale', async () => {
    const { slug, detail } = await mountOrgDetail('org-a')
    const a = detail.fetchOrg()
    slug.value = 'org-b'
    pending[0]!.d.resolve(orgBody('org-a', 2))
    await expect(a).resolves.toBe('stale')
  })
})
