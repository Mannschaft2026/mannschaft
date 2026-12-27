import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import EditPage from '~/pages/blog/posts/[id]/edit.vue'
import SettingsPage from '~/pages/me/blog/settings.vue'
import BlogCreateDialog from '~/components/blog/BlogCreateDialog.vue'
import BlogPostDetail from '~/components/blog/BlogPostDetail.vue'
import BlogRelatedPosts from '~/components/blog/BlogRelatedPosts.vue'
import BlogSeriesNav from '~/components/blog/BlogSeriesNav.vue'

/**
 * ブログの編集・詳細・設定の文言（CMP-260905-2214）。
 * 実機では作れない状態（却下・セルフレビュー待ち）、シリーズ・関連記事の表示、失敗の通知を、API をモックして確かめる。
 * 6言語の表示は実機 spec（cmp-260905-2214-blog-i18n.real.spec.ts）で確かめる。
 */
const { api, notice, createAnnouncement } = vi.hoisted(() => ({
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  createAnnouncement: vi.fn(),
  api: {
    getEditablePost: vi.fn(), getMyPostIdentity: vi.fn(), updateMyPost: vi.fn(), publishMyPost: vi.fn(),
    selfReviewPost: vi.fn(), autoSave: vi.fn(), patchPublicVisible: vi.fn(), getPosts: vi.fn(),
    getMyBlogSettings: vi.fn(), createMyPost: vi.fn(), updateMyBlogSettings: vi.fn(),
  },
}))
mockNuxtImport('useBlogApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useAnnouncementFeed', () => () => ({ createAnnouncement }))
mockNuxtImport('useRoute', () => () => ({ params: { id: '7' }, query: {} }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 1 } }))
mockNuxtImport('useBlogDuplicate', () => () => ({ duplicate: vi.fn(), duplicatingId: ref(null) }))
mockNuxtImport('navigateTo', () => vi.fn())
// 起動プラグイン（extended-scope-closure）が実 API を呼ばないようにする
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: () => Promise.resolve([]), getAnonymousFlags: () => Promise.resolve([]),
}))

const post = (status: string, scope: Record<string, unknown> = { authorId: 1, userId: 1 }) => ({
  data: {
    id: 7, content: { title: 'T', body: 'B', excerpt: null, coverImageUrl: null, slug: 's' },
    meta: { status, visibility: 'PUBLIC', publicVisible: true }, scope, audit: { version: 1 }, tags: [],
  },
})
const listed = (id: number, title: string) => ({ id, content: { title, slug: `s${id}` }, scope: { userId: 1 }, tags: [] })

let wrapper: VueWrapper | undefined
async function mount(component: Parameters<typeof mountSuspended>[0], props: Record<string, unknown> = {}) {
  wrapper = await mountSuspended(component, {
    props,
    global: {
      stubs: {
        MarkdownEditor: true, BlogMediaUploader: true, BlogPreviewLinkPanel: true, PublicVisibleToggle: true, AnnouncementToggle: true,
      },
    },
  })
  await flushPromises()
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
async function press(label: string) {
  const target = wrapper!.findAll('button').find((b) => b.text() === label)
  expect(target, label).toBeDefined()
  await target!.trigger('click')
  await flushPromises()
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  api.getMyPostIdentity.mockResolvedValue({ data: { id: 7, identity: 'REAL_NAME' } })
  for (const f of [api.updateMyPost, api.publishMyPost, api.selfReviewPost]) f.mockResolvedValue({ data: { audit: { version: 2 } } })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  vi.unstubAllGlobals()
})

describe('記事の編集', () => {
  // 表示言語の切替は毎回、その言語のファイル一式の読み込みを伴う。混んだ環境では既定の5秒を超えるため、上限を延ばす
  it('却下された記事の文言を日本語で出し、表示言語の切替に追従する', async () => {
    api.getEditablePost.mockResolvedValue({ data: { ...post('REJECTED').data, rejectionReason: 'NG' } })
    await mount(EditPage)
    for (const label of ['ブログ編集', 'Ctrl+S で保存', '保存', '今すぐ公開', '■ 却下理由']) expect(text()).toContain(label)
    const { $i18n } = useNuxtApp()
    try {
      await $i18n.setLocale('en')
      await flushPromises()
      for (const label of ['Edit blog post', 'Ctrl+S to save', 'Save', 'Publish now', '■ Reason for rejection']) expect(text()).toContain(label)
      expect(wrapper!.find('input[placeholder="Enter a title"]').exists()).toBe(true)
      expect(text()).not.toMatch(/[぀-ヺー-ヿ一-鿿]/)
    } finally {
      await $i18n.setLocale('ja')
    }
  }, 60_000)

  it('セルフレビューの公開申請・差し戻し・削除の成功と失敗を知らせる', async () => {
    const confirm = vi.fn(() => true)
    vi.stubGlobal('confirm', confirm)
    api.getEditablePost.mockResolvedValue(post('PENDING_SELF_REVIEW'))
    for (const [label, done, failed] of [
      ['公開申請する', '公開申請しました', '公開申請に失敗しました'],
      ['下書きに戻す', '下書きに戻しました', '操作に失敗しました'],
      ['削除する', '投稿を削除しました', '削除に失敗しました'],
    ] as const) {
      await mount(EditPage)
      expect(text()).toContain('■ セルフレビュー')
      expect(text()).toContain('投稿者本人による最終確認が必要です。')
      api.selfReviewPost.mockRejectedValueOnce(new Error('500'))
      await press(label)
      expect(notice.error).toHaveBeenLastCalledWith(failed)
      await press(label)
      expect(notice.success).toHaveBeenLastCalledWith(done)
      wrapper!.unmount()
    }
    expect(confirm).toHaveBeenLastCalledWith('この投稿を削除してよろしいですか？この操作は取り消せません。')
  })

  it('保存・公開の成功と失敗を知らせる', async () => {
    api.getEditablePost.mockResolvedValue(post('DRAFT'))
    await mount(EditPage)
    await press('保存')
    expect(notice.success).toHaveBeenLastCalledWith('保存しました')
    api.publishMyPost.mockRejectedValueOnce(new Error('500'))
    await press('今すぐ公開')
    expect(notice.error).toHaveBeenLastCalledWith('公開に失敗しました')
    await press('今すぐ公開')
    expect(notice.success).toHaveBeenLastCalledWith('記事を公開しました')
  })
})

it('お知らせへの登録の失敗を知らせる', async () => {
  api.getEditablePost.mockResolvedValue(post('DRAFT', { authorId: 1, teamId: 5, teamSlug: 't' }))
  createAnnouncement.mockRejectedValue(new Error('500'))
  await mount(EditPage)
  expect(text()).toContain('※「公開する」ボタン押下時に登録されます')
  wrapper!.findComponent({ name: 'AnnouncementToggle' }).vm.$emit('update:modelValue', true)
  await press('今すぐ公開')
  expect(createAnnouncement).toHaveBeenCalledWith({ sourceType: 'BLOG_POST', sourceId: 7 })
  expect(notice.error).toHaveBeenLastCalledWith('お知らせへの登録に失敗しました。後から手動で登録してください。')
})

it('記事の作成の失敗を知らせる', async () => {
  api.createMyPost.mockRejectedValue(new Error('500'))
  wrapper = await mountSuspended(BlogCreateDialog, {
    props: { visible: true },
    global: { stubs: { Dialog: { template: '<div><slot /><slot name="footer" /></div>' } } },
  })
  await flushPromises()
  await wrapper.find('input[placeholder="記事のタイトル"]').setValue('T')
  await press('作成して編集へ')
  expect(notice.error).toHaveBeenLastCalledWith('記事の作成に失敗しました', '時間をおいて再試行してください')
})

describe('記事の詳細', () => {
  it('シリーズの話数と前後の記事を日本語で出す', async () => {
    await mount(BlogPostDetail, { post: { ...post('PUBLISHED').data, seriesId: 3, seriesName: '連載', seriesOrder: 2 } })
    expect(text()).toContain('(2話目)')
    wrapper!.unmount()
    api.getPosts.mockResolvedValue({ data: [listed(6, '前'), listed(7, '今'), listed(8, '次')] })
    await mount(BlogSeriesNav, { series: { id: 3, title: '連載' }, currentPostId: 7 })
    expect(text()).toContain('前の記事')
    expect(text()).toContain('次の記事')
  })

  it('シリーズと関連記事の取得の失敗を知らせる', async () => {
    api.getPosts.mockRejectedValue(new Error('500'))
    await mount(BlogSeriesNav, { series: { id: 3, title: '連載' }, currentPostId: 7 })
    expect(notice.error).toHaveBeenLastCalledWith('シリーズ記事の取得に失敗しました')
    wrapper!.unmount()
    await mount(BlogRelatedPosts, { tags: [{ id: 1, name: 't' }], currentPostId: 7 })
    expect(notice.error).toHaveBeenLastCalledWith('関連記事の取得に失敗しました')
  })
})

it('ブログ設定の文言と、保存の通知を日本語で出す', async () => {
  api.getMyBlogSettings.mockResolvedValue({ data: { displayName: null, bio: null, avatarUrl: 'https://example.com/a.png', theme: null } })
  api.updateMyBlogSettings.mockResolvedValue({ data: {} })
  await mount(SettingsPage)
  for (const label of ['表示名', '自己紹介', 'アバターURL', 'セルフレビューを有効にする']) expect(text()).toContain(label)
  expect(wrapper!.find('img[alt="アバタープレビュー"]').exists()).toBe(true)
  await wrapper!.find('input[type="checkbox"]').setValue(true)
  await flushPromises()
  expect(text()).toContain('見直し時間（時間）')
  expect(wrapper!.findAll('input').map((i) => (i.element as HTMLInputElement).value)).toContain('24 時間')
  await press('設定を保存')
  expect(notice.success).toHaveBeenLastCalledWith('ブログ設定を保存しました')
})
