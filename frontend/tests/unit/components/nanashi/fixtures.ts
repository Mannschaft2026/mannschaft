import { useNuxtApp } from '#app'
import type { TimelinePostResponse } from '~/types/timeline'
import type { ScheduleCommentResponse } from '~/types/scheduleComment'
import type { BeMessageResponse } from '~/composables/chat/chatMessageMapper'

export function anonymousText(): string {
  return useNuxtApp().$i18n.t('common.anonymousAuthor')
}

export function makePost(overrides: Partial<TimelinePostResponse> = {}): TimelinePostResponse {
  return {
    id: 11, scope: { scopeType: 'TEAM', scopeId: '22' },
    author: { userId: null, socialProfileId: null, postedAsType: 'USER', postedAsId: null },
    content: { content: '本文', parentId: null, repostOfId: null, status: 'PUBLISHED', scheduledAt: null, isPinned: false },
    stats: { repostCount: 0, reactionCount: 0, replyCount: 0, attachmentCount: 0, editCount: 0 },
    audit: { createdAt: '2026-12-24T00:00:00', updatedAt: '2026-12-24T00:00:00' },
    user: { id: 7, displayName: '山田', avatarUrl: null }, postedAs: null,
    isBookmarked: false, isEdited: false, isTruncated: false, mitayo: false, mitayoCount: 0,
    attachments: [], repostOf: null, poll: null,
    isMine: false, canEdit: false, canDelete: false,
    ...overrides,
  }
}

export function makeComment(overrides: Partial<ScheduleCommentResponse> = {}): ScheduleCommentResponse {
  return {
    id: 'c1', scheduleId: 1, parentId: null, rootId: null, depth: 0, body: '本文', isEdited: false,
    isDeleted: false, replyCount: 0, author: { userId: 1, displayName: '山田', avatarUrl: null },
    canEdit: false, canDelete: false, createdAt: '2026-12-24T00:00:00', updatedAt: '2026-12-24T00:00:00',
    replies: null, ...overrides,
  }
}

export function makeBeMessage(id: number, overrides: Partial<BeMessageResponse> = {}): BeMessageResponse {
  return {
    id, channelId: 77, senderId: 5,
    sender: { id: 5, displayName: '送り手', avatarUrl: null, anonymous: false },
    thread: null,
    content: { body: `本文${id}`, forwardedFromId: null, isEdited: false, isSystem: false, scheduledAt: null },
    engagement: null,
    audit: { createdAt: new Date().toISOString(), updatedAt: new Date().toISOString() },
    isMine: false, canEdit: false, canDelete: false,
    ...overrides,
  }
}

export function anonymousBeMessage(id: number): BeMessageResponse {
  return makeBeMessage(id, { senderId: null, sender: { id: null, displayName: null, avatarUrl: null, anonymous: true } })
}
