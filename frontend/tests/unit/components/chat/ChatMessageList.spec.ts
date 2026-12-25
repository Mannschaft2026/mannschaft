import { describe, it, expect } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import ChatMessageList from '~/components/chat/message-panel/ChatMessageList.vue'
import ChatMessageBubble from '~/components/chat/ChatMessageBubble.vue'
import type { ChatMessageResponse } from '~/types/chat'

/**
 * CMP-261105-1507 欠陥2: 本人にも編集・削除が出なかった。CMP-261222-2300 で、本人・権限の判定は
 * メッセージごとのサーバー判定（isMine / canEdit / canDelete）を吹き出しへ渡す形に変わった。
 */

function makeMessage(id: number, senderId: number | null): ChatMessageResponse {
  return {
    id,
    channelId: 10,
    sender: senderId === null ? null : { id: senderId, displayName: `user-${senderId}` },
    parentId: null,
    body: 'body',
    isEdited: false,
    isSystem: false,
    isPinned: false,
    replyCount: 0,
    reactionCount: 0,
    reactionSummary: {},
    myReactions: [],
    attachments: [],
    isBookmarked: false,
    forwardedFrom: null,
    isDeleted: senderId === null,
    createdAt: new Date().toISOString(),
    updatedAt: new Date().toISOString(),
    rootId: null,
    depth: 0,
    suggestBoardMigration: false,
    messageType: 'TEXT',
    inviteData: null,
    isMine: senderId === 42,
    canEdit: senderId === 42,
    canDelete: senderId === 42,
  }
}

describe('ChatMessageList.vue（サーバー判定の受け渡し）', () => {
  it('各吹き出しにメッセージのフラグがそのまま渡る', async () => {
    const wrapper = await mountSuspended(ChatMessageList, {
      props: {
        messages: [makeMessage(1, 42), makeMessage(2, 7), makeMessage(3, null)],
        loading: false,
        hasMore: false,
        nextCursor: null,
      },
    })
    const bubbles = wrapper.findAllComponents(ChatMessageBubble)
    expect(bubbles).toHaveLength(3)
    expect(bubbles.map((b) => b.props('message').canEdit)).toEqual([true, false, false])
  })

  it('子の edit イベントを親へ中継する', async () => {
    const wrapper = await mountSuspended(ChatMessageList, {
      props: { messages: [makeMessage(1, 42)], loading: false, hasMore: false, nextCursor: null },
    })
    wrapper.findComponent(ChatMessageBubble).vm.$emit('edit', 1)
    expect(wrapper.emitted('edit')?.[0]).toEqual([1])
  })
})
