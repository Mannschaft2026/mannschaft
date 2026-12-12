// @vitest-environment nuxt
// CMP-261206-2114: ブログ記事の複製の画面入口（マイブログのカード・チーム/組織の一覧行）と、6 言語のキー揃い。
// 押したら確認 → POST /api/v1/blog/posts/{id}/duplicate → 201 で /blog/posts/{newId}/edit へ。
// 一覧では編集できる人（canEditPost）にだけ出す。状態による出し分けはしない。
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import BlogIndexPage from '~/pages/blog/index.vue'
import BlogPostList from '~/components/blog/BlogPostList.vue'

const NEW_ID = 501
const external = vi.hoisted(() => ({
  api: vi.fn(), success: vi.fn(), error: vi.fn(), handleError: vi.fn(), navigate: vi.fn(), confirm: vi.fn(),
}))
const auth = vi.hoisted(() => ({ currentUser: { id: 100 } as { id: number } | null, loadFromStorage: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => ({ success: external.success, error: external.error, info: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleError: external.handleError }))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: (v: string) => v }))
mockNuxtImport('useAuthStore', () => () => auth)
mockNuxtImport('navigateTo', () => external.navigate)
// 確認は PrimeVue の useConfirm（ネイティブ confirm() は規約で禁止）。external.confirm が真なら「複製」を押した扱いで accept を呼ぶ
mockNuxtImport('useConfirm', () => () => ({
  require: (options: { message?: string, accept?: () => unknown }) => {
    if (external.confirm(options.message)) return options.accept?.()
  },
}))

type Row = { id: number, status: string, authorId: number, teamId?: number | null, organizationId?: number | null, userId?: number | null }
let rows: Row[] = []
let duplicateFails = false
const duplicateError = new TypeError('Failed to fetch')

const stubs = {
  PageHeader: { template: '<div><slot name="actions" /></div>' },
  PageLoading: true,
  LoadingBounce: true,
  BlogCreateDialog: true,
  BlogGuideModal: true,
  DashboardEmptyState: true,
  NuxtLink: { props: ['to'], template: '<a><slot /></a>' },
  Button: {
    props: ['label', 'loading', 'disabled', 'icon', 'title', 'ariaLabel', 'severity', 'text'],
    emits: ['click'],
    template: '<button v-bind="$attrs" :title="title" :aria-label="ariaLabel" @click="$emit(\'click\', $event)">{{ label }}</button>',
  },
  Dialog: true,
  InputText: true,
}
const wrappers: VueWrapper[] = []

function toPost(r: Row) {
  return {
    id: r.id,
    content: { title: `記事${r.id}`, slug: `s-${r.id}`, body: '', excerpt: null, coverImageUrl: null },
    meta: { status: r.status, visibility: null, postType: 'BLOG', publicVisible: true },
    scope: { teamId: r.teamId ?? null, organizationId: r.organizationId ?? null, userId: r.userId ?? null, authorId: r.authorId, teamSlug: null, organizationSlug: null },
    tags: [],
  }
}

beforeEach(() => {
  rows = []
  duplicateFails = false
  auth.currentUser = { id: 100 }
  for (const m of [external.api, external.success, external.error, external.handleError, external.navigate, external.confirm]) m.mockReset()
  external.confirm.mockReturnValue(true)
  external.api.mockImplementation(async (path: string, opts?: { method?: string }) => {
    if (String(path).endsWith('/duplicate')) {
      if (duplicateFails) throw duplicateError
      return { data: { id: NEW_ID, meta: { status: 'DRAFT' } } }
    }
    if ((opts?.method ?? 'GET') === 'GET') {
      return { data: String(path).includes('/tags') ? [] : rows.map(toPost) }
    }
    return { data: {} }
  })
})
afterEach(async () => {
  for (const w of wrappers.splice(0)) w.unmount()
  await flushPromises()
})

function duplicateCalls() {
  return external.api.mock.calls.filter(([path]) => String(path).endsWith('/duplicate'))
}

async function mountIndex() {
  const wrapper = await mountSuspended(BlogIndexPage, { route: '/blog', global: { stubs: { ...stubs, BlogPostList: true } } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

async function mountList(props: Record<string, unknown>) {
  const wrapper = await mountSuspended(BlogPostList, { props, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

describe('マイブログのカードの「複製」（CMP-261206-2114）', () => {
  it.each(['DRAFT', 'PUBLISHED', 'UNPUBLISHED', 'ARCHIVED'])('状態 %s の自分の投稿にも pi-copy の複製を出す', async (status) => {
    rows = [{ id: 1, status, authorId: 100, userId: 100 }]
    const wrapper = await mountIndex()
    const button = wrapper.get('[data-testid="blog-my-post-duplicate-1"]')
    expect(button.attributes('title')).toBe('blog.duplicate.button')
  })

  it('押すと確認し、POST /duplicate のあと新しい下書きの編集画面へ移る', async () => {
    rows = [{ id: 1, status: 'PUBLISHED', authorId: 100, userId: 100 }]
    const wrapper = await mountIndex()
    await wrapper.get('[data-testid="blog-my-post-duplicate-1"]').trigger('click')
    await flushPromises()

    expect(external.confirm).toHaveBeenCalledWith('blog.duplicate.confirm')
    expect(duplicateCalls()).toEqual([['/api/v1/blog/posts/1/duplicate', { method: 'POST' }]])
    expect(external.success).toHaveBeenCalledWith('blog.duplicate.success')
    expect(external.navigate).toHaveBeenCalledWith(`/blog/posts/${NEW_ID}/edit`)
  })

  it('確認で取り消すと API を呼ばない', async () => {
    external.confirm.mockReturnValue(false)
    rows = [{ id: 1, status: 'DRAFT', authorId: 100, userId: 100 }]
    const wrapper = await mountIndex()
    await wrapper.get('[data-testid="blog-my-post-duplicate-1"]').trigger('click')
    await flushPromises()
    expect(duplicateCalls()).toHaveLength(0)
    expect(external.navigate).not.toHaveBeenCalled()
  })

  it('失敗したら useErrorHandler で通知し（既定の文言は複製失敗の i18n キー）、遷移しない', async () => {
    duplicateFails = true
    rows = [{ id: 1, status: 'DRAFT', authorId: 100, userId: 100 }]
    const wrapper = await mountIndex()
    await wrapper.get('[data-testid="blog-my-post-duplicate-1"]').trigger('click')
    await flushPromises()
    // 失敗は useErrorHandler に委ね、既定の文言に複製失敗の i18n キーを渡す
    expect(external.handleError).toHaveBeenCalledWith(duplicateError, undefined, 'blog.duplicate.failed')
    expect(external.success).not.toHaveBeenCalledWith('blog.duplicate.success')
    expect(external.navigate).not.toHaveBeenCalled()
  })
})

describe('チーム/組織の一覧行の「複製」（CMP-261206-2114）', () => {
  it('スコープ管理者（canManage）には複製を出す（状態を問わない）', async () => {
    rows = [
      { id: 11, status: 'DRAFT', authorId: 100, teamId: 42 },
      { id: 12, status: 'PUBLISHED', authorId: 100, teamId: 42 },
      { id: 13, status: 'UNPUBLISHED', authorId: 100, teamId: 42 },
    ]
    const wrapper = await mountList({ scopeType: 'TEAM', scopeId: 'team-slug', canCreate: true, canManage: true })
    for (const id of [11, 12, 13]) {
      expect(wrapper.find(`[data-testid="blog-post-duplicate-${id}"]`).exists()).toBe(true)
    }
  })

  it('作者本人でも一般メンバー（canManage が偽）には、チームの自分の記事の複製を出さない（BE は 403。CMP-261207-0832）', async () => {
    rows = [{ id: 14, status: 'DRAFT', authorId: 100, teamId: 42 }]
    const wrapper = await mountList({ scopeType: 'TEAM', scopeId: 'team-slug', canCreate: true, canManage: false })
    expect(wrapper.find('[data-testid="blog-post-duplicate-14"]').exists()).toBe(false)
  })

  it('編集権の無い人（一般メンバー）には他人の記事の複製を出さない', async () => {
    rows = [{ id: 21, status: 'PUBLISHED', authorId: 999, teamId: 42 }]
    const wrapper = await mountList({ scopeType: 'TEAM', scopeId: 'team-slug', canCreate: true, canManage: false })
    expect(wrapper.find('[data-testid="blog-post-duplicate-21"]').exists()).toBe(false)
  })

  it('チームの管理者（canManage）には、チームの他人の記事にも複製を出す', async () => {
    rows = [{ id: 22, status: 'DRAFT', authorId: 999, teamId: 42 }]
    const wrapper = await mountList({ scopeType: 'TEAM', scopeId: 'team-slug', canCreate: true, canManage: true })
    expect(wrapper.find('[data-testid="blog-post-duplicate-22"]').exists()).toBe(true)
  })

  it('組織の管理者でも、配下チームの記事（canEditPost が偽）には複製を出さない', async () => {
    rows = [
      { id: 31, status: 'DRAFT', authorId: 999, teamId: 42, organizationId: 7 },
      { id: 32, status: 'DRAFT', authorId: 999, organizationId: 7 },
    ]
    const wrapper = await mountList({ scopeType: 'ORGANIZATION', scopeId: 'org-slug', canCreate: true, canManage: true })
    expect(wrapper.find('[data-testid="blog-post-duplicate-31"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="blog-post-duplicate-32"]').exists()).toBe(true)
  })

  it('押すと確認し、POST /duplicate のあと新しい下書きの編集画面へ移る', async () => {
    rows = [{ id: 22, status: 'PUBLISHED', authorId: 999, teamId: 42 }]
    const wrapper = await mountList({ scopeType: 'TEAM', scopeId: 'team-slug', canCreate: true, canManage: true })
    await wrapper.get('[data-testid="blog-post-duplicate-22"]').trigger('click')
    await flushPromises()

    expect(external.confirm).toHaveBeenCalledWith('blog.duplicate.confirm')
    expect(duplicateCalls()).toEqual([['/api/v1/blog/posts/22/duplicate', { method: 'POST' }]])
    expect(external.success).toHaveBeenCalledWith('blog.duplicate.success')
    expect(external.navigate).toHaveBeenCalledWith(`/blog/posts/${NEW_ID}/edit`)
  })

  it('失敗したら useErrorHandler で通知し（既定の文言は複製失敗の i18n キー）、遷移しない', async () => {
    duplicateFails = true
    rows = [{ id: 11, status: 'DRAFT', authorId: 100, teamId: 42 }]
    const wrapper = await mountList({ scopeType: 'TEAM', scopeId: 'team-slug', canCreate: true, canManage: true })
    await wrapper.get('[data-testid="blog-post-duplicate-11"]').trigger('click')
    await flushPromises()
    // 失敗は useErrorHandler に委ね、既定の文言に複製失敗の i18n キーを渡す
    expect(external.handleError).toHaveBeenCalledWith(duplicateError, undefined, 'blog.duplicate.failed')
    expect(external.success).not.toHaveBeenCalledWith('blog.duplicate.success')
    expect(external.navigate).not.toHaveBeenCalled()
  })
})

describe('blog.duplicate の 6 言語のキー揃い（CMP-261206-2114）', () => {
  const LOCALES = ['ja', 'en', 'de', 'es', 'ko', 'zh'] as const
  const KEYS = ['button', 'confirm', 'success', 'failed'] as const
  const KANA = /[ぁ-ゖァ-ヶ]/

  function duplicateMessages(locale: string): Record<string, unknown> {
    const file = resolve(process.cwd(), `app/locales/${locale}/common.json`)
    const json = JSON.parse(readFileSync(file, 'utf8')) as { blog?: { duplicate?: Record<string, unknown> } }
    return json.blog?.duplicate ?? {}
  }

  it.each(LOCALES)('%s に button/confirm/success/failed が空でない文字列で揃う', (locale) => {
    const messages = duplicateMessages(locale)
    expect(Object.keys(messages).sort()).toEqual([...KEYS].sort())
    for (const key of KEYS) {
      expect(typeof messages[key]).toBe('string')
      expect(String(messages[key]).trim()).not.toBe('')
    }
  })

  it.each(LOCALES.filter(l => l !== 'ja'))('%s の訳に日本語（仮名）が残らない', (locale) => {
    for (const value of Object.values(duplicateMessages(locale))) {
      expect(String(value)).not.toMatch(KANA)
    }
  })
})
