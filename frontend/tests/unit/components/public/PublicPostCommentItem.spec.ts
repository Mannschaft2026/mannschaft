import { describe, it, expect, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import PublicPostCommentItem from '~/components/public/PublicPostCommentItem.vue'
import type { PublicPostComment } from '~/types/public'

/**
 * CMP-261218-1621 PR1 試練（AC-12 コメント分）: 公開コメント 1 件の削除ボタン。
 *
 * 公開コメント API は作者の生 ID（authorId）を返さず、サーバが計算した `mine`（有効な投稿者本人なら true）を返す。
 * 削除ボタンは `mine || isAdmin` で出す（ログイン ID と authorId の突き合わせをしない）。
 *
 *   PCI-001: mine=true（非 ADMIN）→ 削除ボタンあり
 *   PCI-002: mine=false・isAdmin=true → 削除ボタンあり
 *   PCI-003: mine=false・isAdmin=false → 削除ボタンなし（ログイン中でも）
 *   PCI-004: 旧形の authorId がログイン ID と一致しても、mine=false なら削除ボタンなし
 */

mockNuxtImport('useI18n', () => () => ({
  t: (key: string) => key,
}))

vi.mock('~/stores/useAuthStore', () => ({
  useAuthStore: () => ({
    currentUser: null,
    isAuthenticated: false,
    loadFromStorage: vi.fn(),
    logout: vi.fn(),
  }),
}))

function comment(mine: boolean, extra: Record<string, unknown> = {}) {
  return {
    commentId: 'c-1',
    authorDisplayName: '投稿者',
    content: '本文',
    createdAt: '2026-12-18T10:00:00Z',
    mine,
    ...extra,
  }
}

async function mountItem(props: Record<string, unknown>) {
  // PCI-004 は旧形の authorId・currentUserId を意図的に混ぜて渡すため、コンポーネントの props 型へ寄せて渡す
  return mountSuspended(PublicPostCommentItem, {
    props: props as { comment: PublicPostComment; isAdmin?: boolean },
  })
}

describe('PublicPostCommentItem.vue（mine による削除ボタン）', () => {
  it('PCI-001: mine=true なら ADMIN でなくても削除ボタンを出す', async () => {
    const wrapper = await mountItem({ comment: comment(true), currentUserId: 101, isAdmin: false })
    expect(wrapper.find('[data-testid="comment-delete"]').exists()).toBe(true)
  })

  it('PCI-002: mine=false でも isAdmin=true なら削除ボタンを出す', async () => {
    const wrapper = await mountItem({ comment: comment(false), currentUserId: 1, isAdmin: true })
    expect(wrapper.find('[data-testid="comment-delete"]').exists()).toBe(true)
  })

  it('PCI-003: mine=false・isAdmin=false なら削除ボタンを出さない（ログイン中でも）', async () => {
    const wrapper = await mountItem({ comment: comment(false), currentUserId: 101, isAdmin: false })
    expect(wrapper.find('[data-testid="comment-delete"]').exists()).toBe(false)
  })

  it('PCI-004: authorId がログイン ID と一致しても mine=false なら削除ボタンを出さない（ID 突き合わせをしない）', async () => {
    const wrapper = await mountItem({
      comment: comment(false, { authorId: 101 }),
      currentUserId: 101,
      isAdmin: false,
    })
    expect(wrapper.find('[data-testid="comment-delete"]').exists()).toBe(false)
  })
})
