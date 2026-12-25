import { describe, expect, it } from 'vitest'
import { permissionGroupFingerprint } from '~/utils/permissionGroupFingerprint'

const group = { id: 1, name: '予定', targetRole: 'MEMBER', permissions: ['A', 'B'] }

describe('permissionGroupFingerprint', () => {
  it('並び順・空の値・作成日時では変わらない', () => {
    expect(permissionGroupFingerprint({
      permissions: ['B', 'A'], targetRole: 'MEMBER', name: '予定', id: 1,
      retainedByExtendedScope: [], restrictedByExtendedScope: false, createdAt: '2026-01-01T00:00:00Z',
    })).toBe(permissionGroupFingerprint(group))
  })

  it.each([
    { name: '改名' },
    { targetRole: 'DEPUTY_ADMIN' },
    { permissions: ['A', 'B', 'C'] },
    { restrictedByExtendedScope: true },
    { retainedByExtendedScope: ['A'] },
    { 後で増える項目: '値' },
  ])('%o が変われば変わる', (changed) => {
    expect(permissionGroupFingerprint({ ...group, ...changed })).not.toBe(permissionGroupFingerprint(group))
  })
})
