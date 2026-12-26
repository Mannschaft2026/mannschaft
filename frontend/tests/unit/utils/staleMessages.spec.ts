import { describe, expect, it } from 'vitest'
import { STALE_MESSAGE_KEYS, classifyGroupStaleness } from '~/utils/classifyStaleBaseline'
import { permissionGroupFingerprint } from '~/utils/permissionGroupFingerprint'

/** 照合の分類と案内文の対応は、この表 1 か所。 */
describe('照合の分類と案内文', () => {
  it('すべての分類の文言', () => {
    expect(STALE_MESSAGE_KEYS).toEqual({
      assignment: {
        target: 'teamAffiliations.member_menu.assigned_changed',
        groups: 'teamAffiliations.member_menu.groups_changed_reload',
        unknown: 'teamAffiliations.member_menu.current_unknown',
      },
      group: {
        target: 'teamAffiliations.group_form.changed_elsewhere',
        groups: 'teamAffiliations.group_form.changed_elsewhere',
        unknown: 'teamAffiliations.group_form.unverified_reload',
      },
    })
  })

  const group = { id: 1, name: 'A', targetRole: 'MEMBER', permissions: ['MANAGE_POSTS'] }
  const seen = permissionGroupFingerprint(group)

  it.each([
    ['同じ', group, 'none'],
    ['変わった', { ...group, permissions: [] }, 'target'],
    ['消えた', undefined, 'target'],
    ['権限が読めない', { id: 1, name: 'A', targetRole: 'MEMBER' }, 'unknown'],
  ])('グループが%sときの分類', (_, latest, kind) => {
    expect(classifyGroupStaleness(seen, latest)).toBe(kind)
  })
})
