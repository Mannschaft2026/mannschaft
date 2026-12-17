// @vitest-environment nuxt
// CMP-261204-1335: ブログ編集画面は取得した要約・カバー画像を保持し、保存・自動保存で送る（未編集でも落とさない）。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import BlogEditPage from '~/pages/blog/posts/[id]/edit.vue'

const external = vi.hoisted(() => ({ api: vi.fn(), error: vi.fn(), success: vi.fn(), info: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)
const auth = vi.hoisted(() => ({ currentUser: { id: 100 } as { id: number } | null, isSystemAdmin: false }))
mockNuxtImport('useAuthStore', () => () => auth)
mockNuxtImport('useNotification', () => () => ({
  success: external.success, info: external.info, error: external.error, warn: vi.fn(),
}))

// 自動保存は postId が数値のときだけ動くため、route.params.id を与える（単体 mount では入らない）
mockNuxtImport('useRoute', () => () => ({ params: { id: '10' }, query: {}, path: '/blog/posts/10/edit' }))

const calls: { path: string, method: string, body?: Record<string, unknown> }[] = []
let serverVersion = 3

const stubs = {
  PageLoading: true, MarkdownEditor: true, BlogMediaUploader: true, AnnouncementToggle: true, PublicVisibleToggle: true,
}
const wrappers: VueWrapper[] = []

beforeEach(() => {
  calls.length = 0
  serverVersion = 3
  external.api.mockReset()
  external.api.mockImplementation(async (path: string, opts?: { method?: string, body?: Record<string, unknown> }) => {
    const method = opts?.method ?? 'GET'
    calls.push({ path, method, body: opts?.body })
    if (method === 'PUT' || method === 'PATCH') serverVersion += 1
    return {
      data: {
        id: 10,
        content: { title: '記事', body: '本文', slug: 's', excerpt: '元の要約', coverImageUrl: 'blog/cover/original.png' },
        meta: { status: 'DRAFT' },
        scope: { teamId: 5, organizationId: null, authorId: 999 },
        audit: { version: serverVersion },
      },
    }
  })
})
afterEach(async () => {
  vi.useRealTimers()
  vi.restoreAllMocks()
  for (const w of wrappers.splice(0)) w.unmount()
  await flushPromises()
})

async function mountEdit() {
  const wrapper = await mountSuspended(BlogEditPage, { route: '/blog/posts/10/edit', global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

describe('ブログ編集画面: 要約・カバー画像の保持（CMP-261204-1335）', () => {
  it('保存（Ctrl+S）の PUT に、取得した excerpt / coverImageUrl が含まれる', async () => {
    const wrapper = await mountEdit()
    await wrapper.find('div').trigger('keydown', { key: 's', ctrlKey: true })
    await flushPromises()
    const put = calls.find(c => c.method === 'PUT')
    expect(put?.body?.excerpt).toBe('元の要約')
    expect(put?.body?.coverImageUrl).toBe('blog/cover/original.png')
  })

  it('自動保存の PATCH に、取得した excerpt が含まれる（null で上書きしない）', async () => {
    // テスト環境では visibilityState が hidden のことがあり、その間は自動保存が見送られる
    vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    await mountEdit()
    await vi.advanceTimersByTimeAsync(60_000)
    await flushPromises()
    const patch = calls.find(c => c.method === 'PATCH' && c.path.endsWith('/auto-save'))
    expect(patch).toBeTruthy()
    expect(patch?.body?.excerpt).toBe('元の要約')
  })
})
