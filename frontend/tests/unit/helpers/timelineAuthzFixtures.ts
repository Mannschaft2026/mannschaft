import type { TimelinePostResponse } from '~/types/timeline'

/**
 * タイムラインの入口の出し分け試験（CMP-261216-0922 AC-24）で共通に使う役割・投稿・画面部品。
 * 操作者は userId=7。
 */
export const VIEWER_ID = 7

export interface Actor {
  name: string
  roleName: string | null
  permissions: string[]
  scopeAdmin: boolean
  scopeAdminOrDeputy: boolean
}

function actor(
  name: string,
  roleName: string | null,
  permissions: string[] = [],
  scopeAdmin = false,
  scopeAdminOrDeputy = false,
): Actor {
  return { name, roleName, permissions, scopeAdmin, scopeAdminOrDeputy }
}

export const ACTORS = {
  admin: actor('ADMIN', 'ADMIN', ['MANAGE_POSTS'], true, true),
  deputyWith: actor('MANAGE_POSTS 付き DEPUTY', 'DEPUTY_ADMIN', ['MANAGE_POSTS'], false, true),
  deputyWithout: actor('MANAGE_POSTS 無し DEPUTY', 'DEPUTY_ADMIN', [], false, true),
  member: actor('MEMBER', 'MEMBER'),
  supporter: actor('SUPPORTER', 'SUPPORTER'),
  guest: actor('GUEST', 'GUEST'),
}

export function permissionsResponse(value: Actor) {
  return {
    data: {
      roleName: value.roleName,
      permissions: value.permissions,
      scopeAdmin: value.scopeAdmin,
      scopeAdminOrDeputy: value.scopeAdminOrDeputy,
    },
  }
}

export function timelinePost(
  id: number,
  authorId: number,
  scopeType: 'TEAM' | 'ORGANIZATION',
  slug: string | null = 'scope-a',
  parentId: number | null = null,
): TimelinePostResponse {
  return {
    id,
    scope: { scopeType, scopeId: '101', ...(slug ? { slug } : {}) },
    author: { userId: authorId, socialProfileId: null, postedAsType: 'USER', postedAsId: null },
    content: { content: `body-${id}`, parentId, repostOfId: null, status: 'PUBLISHED', scheduledAt: null, isPinned: false },
    stats: { repostCount: 0, reactionCount: 0, replyCount: 0, attachmentCount: 0, editCount: 0 },
    audit: { createdAt: '', updatedAt: '' }, user: null, postedAs: null,
    isBookmarked: false, isEdited: false, isTruncated: false, mitayo: false, mitayoCount: 0,
    attachments: [], repostOf: null, poll: null,
  }
}

export const timelineStubs = {
  Button: {
    props: ['label', 'disabled'], emits: ['click'],
    template: `<button :disabled="disabled" @click="$emit('click', $event)">{{ label }}</button>`,
  },
  Menu: {
    props: ['model'],
    methods: { toggle() {} },
    template: '<div><button v-for="item in model" :key="item.label" type="button" :data-menu="item.label" @click="item.command()">{{ item.label }}</button></div>',
  },
  Dialog: { props: ['visible'], template: '<section v-if="visible"><slot /><slot name="footer" /></section>' },
  Textarea: {
    props: ['modelValue'], emits: ['update:modelValue'],
    template: `<textarea :value="modelValue" @input="$emit('update:modelValue', $event.target.value)" />`,
  },
  Avatar: true,
  TimelineMitayoButton: { template: '<button type="button" />' },
}
