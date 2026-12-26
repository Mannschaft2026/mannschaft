import { describe, expect, it } from 'vitest'
import { STALE_MESSAGE_KEYS, classifyGroupStaleness, classifyStaleness } from '~/utils/classifyStaleBaseline'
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
    ['対象ロールが読めない', { id: 1, name: 'A', permissions: ['MANAGE_POSTS'] }, 'unknown'],
  ])('グループが%sときの分類', (_, latest, kind) => {
    expect(classifyGroupStaleness(seen, latest)).toBe(kind)
  })
})

describe('割当の照合: 根拠のグループが読めなければ、変わったと言わない', () => {
  const group = { id: 1, name: 'A', targetRole: 'MEMBER', permissions: ['MANAGE_POSTS'] }
  const seenGroups = [[1, permissionGroupFingerprint(group)] as const]
  const target = () => ({ seen: 'MEMBER:[]', latest: 'MEMBER:[]' })

  it.each([
    ['権限が読めない', { id: 1, name: 'A', targetRole: 'MEMBER' }, 'unknown'],
    ['対象ロールが読めない', { id: 1, name: 'A', permissions: ['MANAGE_POSTS'] }, 'unknown'],
    ['権限が変わった', { ...group, permissions: [] }, 'groups'],
    ['同じ', group, 'none'],
  ])('%s', (_, latest, kind) => {
    expect(classifyStaleness({ target, seenGroups, latestGroups: [latest] }).kind).toBe(kind)
  })
})

describe('根拠の必須属性が片側でも読めなければ、一致して見えても unknown', () => {
  const full = { id: 1, name: 'A', targetRole: 'MEMBER', permissions: [] as string[] }
  const noPermissions = { id: 1, name: 'A', targetRole: 'MEMBER' }
  const noRole = { id: 1, name: 'A', permissions: [] as string[] }

  it.each([
    ['権限が両側とも無い', noPermissions, noPermissions],
    ['対象ロールが両側とも無い', noRole, noRole],
    ['見た側だけ権限が無い', noPermissions, full],
    ['今の側だけ権限が無い', full, noPermissions],
  ])('%s', (_, seen, latest) => {
    const fingerprint = permissionGroupFingerprint(seen)
    expect(classifyGroupStaleness(fingerprint, latest)).toBe('unknown')
    expect(classifyStaleness({ target: () => ({ seen: 'x', latest: 'x' }), seenGroups: [[1, fingerprint]], latestGroups: [latest] }).kind).toBe('unknown')
  })
})
