import { describe, expect, it } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { ScheduleCommentResponse } from '~/types/scheduleComment'
import ScheduleCommentItem from './ScheduleCommentItem.vue'

mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useRelativeTime', () => () => ({ formatRelative: () => 'now' }))

const comment: ScheduleCommentResponse = {
  id: '1', scheduleId: 1, parentId: null, rootId: null, depth: 0,
  body: '共有本文', isEdited: false, isDeleted: false, replyCount: 0,
  author: { userId: null, displayName: '名無しさん', avatarUrl: null },
  canEdit: false, canDelete: false, createdAt: '', updatedAt: '', replies: null,
}

describe('退会した予定コメント著者', () => {
  it('BE の匿名表示と本文を出し、作者プロフィールのリンクを出さない', async () => {
    const wrapper = await mountSuspended(ScheduleCommentItem, {
      props: { comment, canReply: false, editing: false, editSubmitting: false },
    })
    expect(wrapper.text()).toContain('名無しさん')
    expect(wrapper.text()).toContain('共有本文')
    expect(wrapper.find('a').exists()).toBe(false)
  })

  it('削除済みコメントは作者と本文を伏せる', async () => {
    const wrapper = await mountSuspended(ScheduleCommentItem, {
      props: { comment: { ...comment, isDeleted: true }, canReply: false, editing: false, editSubmitting: false },
    })
    expect(wrapper.text()).toContain('schedule.comment.deleted')
    expect(wrapper.text()).not.toContain('名無しさん')
    expect(wrapper.text()).not.toContain('共有本文')
  })
})
