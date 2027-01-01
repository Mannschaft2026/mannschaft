// @vitest-environment nuxt
// CMP-261202-1046: ブログ編集画面は、作者限定の取得ではなく編集用取得 API（書込の門）で記事を読む。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import BlogEditPage from '~/pages/blog/posts/[id]/edit.vue'

const POST_ID = 10
const external = vi.hoisted(() => ({ api: vi.fn(), error: vi.fn(), success: vi.fn(), info: vi.fn(), navigate: vi.fn() }))
mockNuxtImport('navigateTo', () => external.navigate)
mockNuxtImport('useApi', () => () => external.api)
const auth = vi.hoisted(() => ({ currentUser: { id: 100 } as { id: number } | null, isSystemAdmin: false }))
mockNuxtImport('useAuthStore', () => () => auth)
mockNuxtImport('useNotification', () => () => ({
  success: external.success, info: external.info, error: external.error, warn: vi.fn(),
}))

// route.params.id は mountSuspended の単体では入らない（既存の wiring spec と同様）ため、末尾で判定する
const isEditSource = (p: string) => /^\/api\/v1\/blog\/posts\/[^/]+\/edit-source$/.test(p)
const calls: { path: string, method: string, body?: Record<string, unknown> }[] = []
let serverVersion = 3
let postStatus = 'DRAFT'
let postAuthorId = 999
let postScope: { teamId: number | null, organizationId: number | null, teamSlug?: string | null, organizationSlug?: string | null } = { teamId: 5, organizationId: null }

const stubs = {
  PageLoading: true, MarkdownEditor: true, BlogMediaUploader: true, AnnouncementToggle: true, PublicVisibleToggle: { template: '<button data-testid="toggle" />' },
}
const wrappers: VueWrapper[] = []

beforeEach(() => {
  calls.length = 0
  serverVersion = 3
  postStatus = 'DRAFT'
  postAuthorId = 999
  postScope = { teamId: 5, organizationId: null }
  auth.currentUser = { id: 100 }
  external.navigate.mockReset()
  external.api.mockReset()
  external.api.mockImplementation(async (path: string, opts?: { method?: string, body?: Record<string, unknown> }) => {
    const method = opts?.method ?? 'GET'
    calls.push({ path, method, body: opts?.body })
    if (method === 'PUT') {
      if (opts?.body?.version !== serverVersion) throw Object.assign(new Error('HTTP 409'), { statusCode: 409 })
      serverVersion += 1
    }
    return {
      data: {
        id: POST_ID,
        content: { title: '他人の記事', body: '本文', slug: 's' },
        meta: { status: postStatus },
        scope: { ...postScope, authorId: postAuthorId },
        audit: { version: serverVersion },
      },
    }
  })
})
afterEach(async () => {
  vi.unstubAllGlobals()
  for (const w of wrappers.splice(0)) w.unmount()
  await flushPromises()
})

async function mountEdit() {
  const wrapper = await mountSuspended(BlogEditPage, { route: `/blog/posts/${POST_ID}/edit`, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

describe('ブログ編集画面の取得元（CMP-261202-1046）', () => {
  it('初回取得は編集用取得 API を使い、作者限定の /users/me/blog/posts/{id} を GET しない', async () => {
    await mountEdit()
    const gets = calls.filter(c => c.method === 'GET').map(c => c.path)
    expect(gets).toHaveLength(1)
    expect(isEditSource(gets[0]!)).toBe(true)
  })

  it('取得した version を保存へ送る（他人の記事でも楽観ロックが効く）', async () => {
    const wrapper = await mountEdit()
    await wrapper.find('div').trigger('keydown', { key: 's', ctrlKey: true })
    await flushPromises()
    expect(calls.find(c => c.method === 'PUT')?.body?.version).toBe(3)
  })

  it('「最新の内容を読み込み直す」も編集用取得 API を使う', async () => {
    const wrapper = await mountEdit()
    serverVersion = 9 // 他で更新済み → PUT は 409
    await wrapper.find('div').trigger('keydown', { key: 's', ctrlKey: true })
    await flushPromises()
    const reload = wrapper.find('[data-testid="blog-version-conflict"]').findAll('button').at(0)
    expect(reload).toBeTruthy()
    vi.stubGlobal('confirm', () => true)
    await reload!.trigger('click')
    await flushPromises()
    const gets = calls.filter(c => c.method === 'GET').map(c => c.path)
    expect(gets).toHaveLength(2)
    expect(gets.every(isEditSource)).toBe(true)
  })

  // CMP-261207-0832: 公開表示の切替は書込の門と同じ人（チーム・組織の記事はスコープ管理者、個人記事は作者本人）。
  // 編集画面は書込の門（edit-source）を通った人だけが開けるので、チーム・組織の記事を開けた人には切替を出す。
  // セルフレビューは個人記事の作者だけ（チーム・組織の記事は BE が 409 CMS_008）。
  describe('公開表示の切替・セルフレビュー（CMP-261207-0832）', () => {
    it('チーム記事を開いたスコープ管理者（作者でない）には、公開表示の切替を出す', async () => {
      const wrapper = await mountEdit()
      expect(wrapper.find('[data-testid="toggle"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="blog-public-visible-author-only"]').exists()).toBe(false)
    })

    it('組織記事を開いたスコープ管理者（作者でない）にも、公開表示の切替を出す', async () => {
      postScope = { teamId: null, organizationId: 7 }
      const wrapper = await mountEdit()
      expect(wrapper.find('[data-testid="toggle"]').exists()).toBe(true)
    })

    it('個人記事は作者本人にだけ切替を出し、それ以外には案内を出す', async () => {
      postScope = { teamId: null, organizationId: null }
      const asOther = await mountEdit()
      expect(asOther.find('[data-testid="toggle"]').exists()).toBe(false)
      expect(asOther.find('[data-testid="blog-public-visible-author-only"]').exists()).toBe(true)

      postAuthorId = 100
      const asAuthor = await mountEdit()
      expect(asAuthor.find('[data-testid="toggle"]').exists()).toBe(true)
      expect(asAuthor.find('[data-testid="blog-public-visible-author-only"]').exists()).toBe(false)
    })

    it('セルフレビュー欄は個人記事の作者本人にだけ出す', async () => {
      postStatus = 'PENDING_SELF_REVIEW'
      postScope = { teamId: null, organizationId: null }
      const asOther = await mountEdit()
      expect(asOther.find('[data-testid="blog-self-review"]').exists()).toBe(false)

      postAuthorId = 100
      const asAuthor = await mountEdit()
      expect(asAuthor.find('[data-testid="blog-self-review"]').exists()).toBe(true)
    })

    it('チーム記事のセルフレビュー欄は作者本人にも出さない（BE は 409 CMS_008）', async () => {
      postStatus = 'PENDING_SELF_REVIEW'
      postAuthorId = 100
      const wrapper = await mountEdit()
      expect(wrapper.find('[data-testid="blog-self-review"]').exists()).toBe(false)
    })
  })
})

// 公開と再公開のどちらも、取得したスラッグを実際の画面から遷移先へ渡す。
describe('公開後の遷移（CMP-261122-1431）', () => {
  it.each([
    ['公開', 'DRAFT', 'blog-publish-now-button', { teamId: 5, organizationId: null, teamSlug: 'team-name' }, '/teams/team-name/blog'],
    ['公開', 'DRAFT', 'blog-publish-now-button', { teamId: null, organizationId: 7, organizationSlug: 'org-name' }, '/organizations/org-name'],
    ['公開', 'DRAFT', 'blog-publish-now-button', { teamId: 5, organizationId: null, teamSlug: null }, '/dashboard'],
    ['再公開', 'UNPUBLISHED', 'blog-republish-button', { teamId: 5, organizationId: null, teamSlug: 'team-name' }, '/teams/team-name/blog'],
    ['再公開', 'UNPUBLISHED', 'blog-republish-button', { teamId: null, organizationId: 7, organizationSlug: 'org-name' }, '/organizations/org-name'],
    ['再公開', 'UNPUBLISHED', 'blog-republish-button', { teamId: null, organizationId: 7, organizationSlug: null }, '/dashboard'],
  ])('%s後にスコープに応じた URL へ遷移する: %o', async (_action, status, button, scope, expected) => {
    postStatus = status
    postScope = scope
    const wrapper = await mountEdit()
    await wrapper.get(`[data-testid="${button}"]`).trigger('click')
    await flushPromises()
    expect(calls.some(c => c.method === 'PUT')).toBe(true)
    expect(calls.some(c => c.method === 'PATCH')).toBe(true)
    expect(external.navigate).toHaveBeenCalledExactlyOnceWith(expected)
  })
})
