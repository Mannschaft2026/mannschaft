// @vitest-environment nuxt
// CMP-261206-2114: 編集画面のヘッダ右に「複製」を出し、確認 → POST /duplicate → 新しい下書きの編集画面へ移る。
// 状態による出し分けはしない（どの状態の記事でも出す）。失敗は i18n キーで通知する。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import BlogEditPage from '~/pages/blog/posts/[id]/edit.vue'

const POST_ID = 10
const NEW_ID = 77
const external = vi.hoisted(() => ({
  api: vi.fn(), error: vi.fn(), success: vi.fn(), info: vi.fn(), navigate: vi.fn(), confirm: vi.fn(),
}))
mockNuxtImport('useApi', () => () => external.api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
const auth = vi.hoisted(() => ({ currentUser: { id: 100 } as { id: number } | null, isSystemAdmin: false }))
mockNuxtImport('useAuthStore', () => () => auth)
mockNuxtImport('useRoute', () => () => ({ params: { id: String(POST_ID) }, query: {}, path: `/blog/posts/${POST_ID}/edit` }))
mockNuxtImport('useNotification', () => () => ({
  success: external.success, info: external.info, error: external.error, warn: vi.fn(),
}))
mockNuxtImport('navigateTo', () => external.navigate)
// 確認は PrimeVue の useConfirm（ネイティブ confirm() は規約で禁止）。external.confirm が真なら「複製」を押した扱いで accept を呼ぶ
// acceptTimes は承認ボタンの押下回数（ダブルクリックは 2。CMP-261208-1636）
const dialog = vi.hoisted(() => ({ acceptTimes: 1 }))
mockNuxtImport('useConfirm', () => () => ({
  require: (options: { message?: string, accept?: () => unknown }) => {
    if (!external.confirm(options.message)) return
    for (let i = 1; i < dialog.acceptTimes; i++) void options.accept?.()
    return options.accept?.()
  },
}))

let postStatus = 'DRAFT'
let duplicateFails = false
/** 複製 API が投げる失敗（既定は業務コードの無い通信断）。 */
let duplicateError: unknown = new TypeError('Failed to fetch')

const stubs = {
  PageLoading: true,
  MarkdownEditor: true,
  BlogMediaUploader: true,
  AnnouncementToggle: true,
  PublicVisibleToggle: true,
  Tag: { props: ['value'], template: '<span>{{ value }}</span>' },
}
const wrappers: VueWrapper[] = []

beforeEach(() => {
  dialog.acceptTimes = 1
  postStatus = 'DRAFT'
  duplicateFails = false
  duplicateError = new TypeError('Failed to fetch')
  external.api.mockReset()
  external.success.mockReset()
  external.error.mockReset()
  external.navigate.mockReset()
  external.confirm.mockReset()
  external.confirm.mockReturnValue(true)
  external.api.mockImplementation(async (path: string, opts?: { method?: string }) => {
    if (path.endsWith('/duplicate')) {
      if (duplicateFails) throw duplicateError
      return { data: { id: NEW_ID, content: { title: '記事（コピー）' }, meta: { status: 'DRAFT' } } }
    }
    void opts
    return {
      data: {
        id: POST_ID,
        content: { title: '記事', body: '本文', slug: 's' },
        meta: { status: postStatus },
        scope: { teamId: 5, organizationId: null, authorId: 100 },
        audit: { version: 1 },
      },
    }
  })
})
afterEach(async () => {
  for (const w of wrappers.splice(0)) w.unmount()
  await flushPromises()
})

async function mountEdit() {
  const wrapper = await mountSuspended(BlogEditPage, { route: `/blog/posts/${POST_ID}/edit`, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

function duplicateCalls() {
  return external.api.mock.calls.filter(([path]) => String(path).endsWith('/duplicate'))
}

describe('編集画面の「複製」（CMP-261206-2114）', () => {
  it.each(['DRAFT', 'PUBLISHED', 'UNPUBLISHED', 'PENDING_REVIEW', 'REJECTED', 'ARCHIVED'])(
    '状態 %s でも「複製」ボタンを出す（状態による出し分けはしない）', async (status) => {
      postStatus = status
      const wrapper = await mountEdit()
      const button = wrapper.find('[data-testid="blog-duplicate-button"]')
      expect(button.exists()).toBe(true)
      expect(button.text()).toContain('blog.duplicate.button')
    })

  it('押すと確認し、POST /duplicate のあと新しい下書きの編集画面へ移り、成功を通知する', async () => {
    const wrapper = await mountEdit()
    await wrapper.get('[data-testid="blog-duplicate-button"]').trigger('click')
    await flushPromises()

    expect(external.confirm).toHaveBeenCalledWith('blog.duplicate.confirm')
    expect(duplicateCalls()).toEqual([[`/api/v1/blog/posts/${POST_ID}/duplicate`, { method: 'POST' }]])
    expect(external.success).toHaveBeenCalledWith('blog.duplicate.success')
    expect(external.navigate).toHaveBeenCalledWith(`/blog/posts/${NEW_ID}/edit`)
  })

  it('確認の承認ボタンをダブルクリックしても（accept が 2 回呼ばれても）複製は 1 回だけ（CMP-261208-1636）', async () => {
    dialog.acceptTimes = 2
    const wrapper = await mountEdit()
    await wrapper.get('[data-testid="blog-duplicate-button"]').trigger('click')
    await flushPromises()

    expect(duplicateCalls()).toHaveLength(1)
    expect(external.navigate).toHaveBeenCalledTimes(1)
    expect(external.navigate).toHaveBeenCalledWith(`/blog/posts/${NEW_ID}/edit`)
  })

  it('確認で取り消すと API を呼ばず、遷移もしない', async () => {
    external.confirm.mockReturnValue(false)
    const wrapper = await mountEdit()
    await wrapper.get('[data-testid="blog-duplicate-button"]').trigger('click')
    await flushPromises()

    expect(duplicateCalls()).toHaveLength(0)
    expect(external.navigate).not.toHaveBeenCalled()
  })

  it('業務コードの無い失敗（通信断）は useErrorHandler 経由で複製失敗の i18n キーを通知し、遷移しない', async () => {
    duplicateFails = true
    const wrapper = await mountEdit()
    await wrapper.get('[data-testid="blog-duplicate-button"]').trigger('click')
    await flushPromises()

    expect(external.error).toHaveBeenCalledWith('dialog.error', 'blog.duplicate.failed')
    expect(external.success).not.toHaveBeenCalledWith('blog.duplicate.success')
    expect(external.navigate).not.toHaveBeenCalled()
  })

  it('業務コードのある失敗（403 COMMON_002・名義を引き継げない等）は BE の文言で通知し、遷移しない', async () => {
    duplicateFails = true
    duplicateError = Object.assign(new Error('Forbidden'), {
      statusCode: 403,
      data: { error: { code: 'COMMON_002', message: 'この操作を行う権限がありません' } },
    })
    const wrapper = await mountEdit()
    await wrapper.get('[data-testid="blog-duplicate-button"]').trigger('click')
    await flushPromises()

    expect(external.error).toHaveBeenCalledWith('dialog.error', 'この操作を行う権限がありません')
    expect(external.navigate).not.toHaveBeenCalled()
  })
})
