/**
 * 試練 SG1（CMP-261217-2357 G2・AC-G1）: アルバム一覧の取得は BE の契約（`teamId` か `organizationId` のどちらか一方）で送る。
 * red の理由: いまの main は `?scope_type=&scope_id=` を URL に埋めて送り、BE が常に 400 を返す。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useGalleryApi } from '~/composables/useGalleryApi'

const { mockApi } = vi.hoisted(() => ({ mockApi: vi.fn() }))
mockNuxtImport('useApi', () => () => mockApi)

function lastCall() {
  const [url, opts] = mockApi.mock.calls.at(-1) as [string, { query?: Record<string, unknown> } | undefined]
  return { url, query: opts?.query ?? {} }
}

describe('useGalleryApi.getAlbums', () => {
  beforeEach(() => {
    mockApi.mockReset()
    mockApi.mockResolvedValue({ data: [], meta: { total: 0 } })
  })

  it('チームは teamId だけを送り、scope_type・scope_id・organizationId は送らない', async () => {
    await useGalleryApi().getAlbums('TEAM', 7)
    const { url, query } = lastCall()
    expect(url).toBe('/api/v1/gallery/albums')
    expect(query).toEqual({ teamId: 7 })
    expect(url).not.toContain('scope_')
  })

  it('組織は organizationId だけを送り、scope_type・scope_id・teamId は送らない', async () => {
    await useGalleryApi().getAlbums('ORGANIZATION', 9)
    const { url, query } = lastCall()
    expect(url).toBe('/api/v1/gallery/albums')
    expect(query).toEqual({ organizationId: 9 })
  })
})
