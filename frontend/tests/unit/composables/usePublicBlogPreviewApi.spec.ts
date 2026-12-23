// @vitest-environment nuxt
import { beforeEach, describe, expect, it, vi } from 'vitest'

/**
 * CMP-261124-0159 PR-Z: 下書きプレビューの取得は、所属チームが非公開（メンバー限定）なら正式メンバー以上でログインしている閲覧者だけが読める。
 * 認証は HttpOnly Cookie が担うため、API が FE と別オリジンの構成でも Cookie が付くよう credentials: 'include' で送る
 * （FE 規約「認証トークン管理ルール」の送信方法）。匿名でも同じ要求で、Authorization ヘッダは付けない。
 */
const calls = vi.hoisted(() => ({ ofetch: vi.fn() }))
vi.mock('ofetch', async (importOriginal) => {
  const original = await importOriginal<typeof import('ofetch')>()
  return { ...original, ofetch: calls.ofetch }
})
vi.mock('~/composables/useApiBaseUrl', () => ({ resolveApiBaseUrl: () => 'https://api.other-origin.invalid' }))

const { usePublicBlogPreviewApi } = await import('~/composables/usePublicBlogPreviewApi')

describe('usePublicBlogPreviewApi（CMP-261124-0159 PR-Z）', () => {
  beforeEach(() => {
    calls.ofetch.mockReset()
    calls.ofetch.mockResolvedValue({ data: { title: '下書き', body: '本文', expiresAt: '2026-12-17T00:00:00+09:00' } })
  })

  it('別オリジンの API へ認証 Cookie を送る（credentials: include）ので、非公開チームの正式メンバーも読める', async () => {
    const result = await usePublicBlogPreviewApi().getPreview('tok/en')
    expect(result.data.title).toBe('下書き')
    expect(calls.ofetch).toHaveBeenCalledTimes(1)
    const [path, options] = calls.ofetch.mock.calls[0]!
    expect(path).toBe('/api/v1/public/blog-posts/preview/tok%2Fen')
    expect(options).toMatchObject({ baseURL: 'https://api.other-origin.invalid', credentials: 'include' })
  })

  it('Authorization ヘッダは付けない（未ログインで開く画面に認証の副作用を持ち込まない。匿名のアクセスはそのまま）', async () => {
    await usePublicBlogPreviewApi().getPreview('token')
    const [, options] = calls.ofetch.mock.calls[0]!
    expect((options as { headers?: Record<string, string> }).headers?.Authorization).toBeUndefined()
  })
})
