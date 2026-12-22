import { describe, it, expect, beforeEach, vi } from 'vitest'
import { reactive, nextTick } from 'vue'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import PublicPostCommentSection from '~/components/public/PublicPostCommentSection.vue'

/**
 * CMP-261218-1621 PR1 試練（AC-12 コメント分）: 公開コメントセクションの認証状態変化。
 *
 * `mine` はサーバが「その時の閲覧者」で計算した値なので、ログアウト・別ユーザーへの切替のあとに
 * 古い一覧（mine:true）を表示し続けてはならない。認証状態が変わったら一覧を取り直す。
 *
 *   PCS-001: ログイン中に mine:true のコメントは削除ボタンが出る（前提）
 *   PCS-002: ログアウトすると一覧を取り直し、取り直しが終わる前も後も古い mine:true の削除ボタンを出さない
 *   PCS-003: 別ユーザーへ切り替えると一覧を取り直し、古い mine:true の削除ボタンを出さない
 */

const { auth, mockFetchPostComments, mockDeleteComment } = vi.hoisted(() => ({
  auth: {
    state: null as null | {
      currentUser: { id: number; systemRole?: string } | null
      isAuthenticated: boolean
      loadFromStorage: () => void
      logout: () => void
    },
  },
  mockFetchPostComments: vi.fn(),
  mockDeleteComment: vi.fn(),
}))

// Nuxt アプリ初期化（auth.client プラグイン）は beforeEach より前に走るため、未設定の間は未ログインの形を返す
const initialAuth = {
  user: null,
  currentUser: null,
  isAuthenticated: false,
  loadFromStorage: () => {},
  logout: () => {},
}
vi.mock('~/stores/useAuthStore', () => ({
  useAuthStore: () => auth.state ?? initialAuth,
}))

mockNuxtImport('useI18n', () => () => ({
  t: (key: string) => key,
}))
mockNuxtImport('usePublicApi', () => () => ({
  fetchPostComments: mockFetchPostComments,
  deleteComment: mockDeleteComment,
}))

function page(items: unknown[]) {
  return { content: items, totalPages: 1, totalElements: items.length, number: 0, size: 20 }
}

function comment(mine: boolean) {
  return {
    commentId: 'c-1',
    authorDisplayName: '投稿者',
    content: '本文',
    createdAt: '2026-12-18T10:00:00Z',
    mine,
  }
}

async function flush() {
  await new Promise((r) => setTimeout(r, 0))
  await nextTick()
  await new Promise((r) => setTimeout(r, 0))
  await nextTick()
}

async function mountSection() {
  const wrapper = await mountSuspended(PublicPostCommentSection, {
    props: { postId: 10 },
    global: { stubs: { PublicPostCommentForm: true } },
  })
  await flush()
  return wrapper
}

beforeEach(() => {
  mockFetchPostComments.mockReset()
  mockDeleteComment.mockReset()
  auth.state = reactive({
    currentUser: { id: 101 },
    isAuthenticated: true,
    loadFromStorage: vi.fn(),
    logout: vi.fn(),
  })
})

describe('PublicPostCommentSection.vue（認証状態の変化で mine を取り直す）', () => {
  it('PCS-001: ログイン中に mine:true のコメントは削除ボタンが出る（前提）', async () => {
    mockFetchPostComments.mockResolvedValue(page([comment(true)]))
    const wrapper = await mountSection()
    expect(wrapper.find('[data-testid="comment-delete"]').exists()).toBe(true)
  })

  it('PCS-002: ログアウトで一覧を取り直し、古い mine:true の削除ボタンを出さない', async () => {
    mockFetchPostComments.mockResolvedValueOnce(page([comment(true)]))
    const wrapper = await mountSection()
    expect(wrapper.find('[data-testid="comment-delete"]').exists()).toBe(true)
    const callsBefore = mockFetchPostComments.mock.calls.length

    // 取り直しの応答を保留させ、応答待ちの間も古い mine:true を出さないことを見る
    let resolveRefetch: (value: unknown) => void = () => {}
    mockFetchPostComments.mockImplementationOnce(
      () => new Promise((resolve) => { resolveRefetch = resolve }),
    )
    auth.state!.currentUser = null
    auth.state!.isAuthenticated = false
    await flush()

    expect(mockFetchPostComments.mock.calls.length).toBeGreaterThan(callsBefore)
    expect(wrapper.find('[data-testid="comment-delete"]').exists()).toBe(false)

    resolveRefetch(page([comment(false)]))
    await flush()
    expect(wrapper.find('[data-testid="comment-delete"]').exists()).toBe(false)
  })

  it('PCS-003: 別ユーザーへの切替で一覧を取り直し、古い mine:true の削除ボタンを出さない', async () => {
    mockFetchPostComments.mockResolvedValueOnce(page([comment(true)]))
    const wrapper = await mountSection()
    expect(wrapper.find('[data-testid="comment-delete"]').exists()).toBe(true)
    const callsBefore = mockFetchPostComments.mock.calls.length

    let resolveRefetch: (value: unknown) => void = () => {}
    mockFetchPostComments.mockImplementationOnce(
      () => new Promise((resolve) => { resolveRefetch = resolve }),
    )
    auth.state!.currentUser = { id: 202 }
    await flush()

    expect(mockFetchPostComments.mock.calls.length).toBeGreaterThan(callsBefore)
    expect(wrapper.find('[data-testid="comment-delete"]').exists()).toBe(false)

    resolveRefetch(page([comment(false)]))
    await flush()
    expect(wrapper.find('[data-testid="comment-delete"]').exists()).toBe(false)
  })
})
