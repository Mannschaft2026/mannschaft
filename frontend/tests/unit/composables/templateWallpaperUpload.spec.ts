import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useTemplateWallpaperApi } from '~/composables/useTemplateWallpaperApi'

const { api } = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => api)

const file = () => new File(['abc'], 'a.png', { type: 'image/png' })

describe('テンプレート壁紙の API', () => {
  beforeEach(() => {
    api.mockReset().mockResolvedValue({
      data: { r2Key: 'template-wallpapers/k.png', uploadUrl: 'https://r2.test/put', expiresIn: 600 },
    })
  })
  afterEach(() => vi.unstubAllGlobals())

  it('署名付き URL を発行して直接 PUT し、キーを返す', async () => {
    const fetchMock = vi.fn().mockResolvedValue({ ok: true })
    vi.stubGlobal('fetch', fetchMock)
    const target = file()
    await expect(useTemplateWallpaperApi().uploadTemplateWallpaperImage(target)).resolves.toBe('template-wallpapers/k.png')
    expect(api).toHaveBeenCalledWith('/api/v1/system-admin/template-wallpapers/upload-url', {
      method: 'POST', body: { contentType: 'image/png', fileSize: 3 },
    })
    expect(fetchMock).toHaveBeenCalledWith('https://r2.test/put', {
      method: 'PUT', body: target, headers: { 'Content-Type': 'image/png' },
    })
  })

  it('PUT の失敗は例外にする', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 403, statusText: 'Forbidden' }))
    await expect(useTemplateWallpaperApi().uploadTemplateWallpaperImage(file())).rejects.toThrow('403')
  })

  it('公開の切替は PATCH で isActive を送る', async () => {
    await useTemplateWallpaperApi().updateTemplateWallpaperStatus(3, false)
    expect(api).toHaveBeenCalledWith('/api/v1/system-admin/template-wallpapers/3', {
      method: 'PATCH', body: { isActive: false },
    })
  })
})
