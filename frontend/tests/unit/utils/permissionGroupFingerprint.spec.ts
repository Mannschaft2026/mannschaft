import { describe, expect, it } from 'vitest'
import { permissionGroupFingerprint, refreshedBaseline, sameGroupContent } from '~/utils/permissionGroupFingerprint'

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
    { description: '説明' },
  ])('%o が変われば変わる', (changed) => {
    expect(permissionGroupFingerprint({ ...group, ...changed })).not.toBe(permissionGroupFingerprint(group))
  })
})

/** 指紋に入るのは保存される内容だけ。表示版（開閉）から決まる属性と、保存内容でない属性は入れない。 */
describe('保存内容の許可リスト', () => {
  it.each([
    { restrictedByExtendedScope: true },
    { retainedByExtendedScope: [] },
    { memberCount: 3 },
    { updatedAt: '2026-02-01T00:00:00Z' },
    { 後で増える項目: '値' },
  ])('%o が変わっても保存内容は同じ', (changed) => {
    expect(sameGroupContent(permissionGroupFingerprint(group), permissionGroupFingerprint({ ...group, ...changed }))).toBe(true)
  })

  const open = permissionGroupFingerprint({ ...group, permissions: ['A', 'MANAGE_FILES'] })
  const retained = permissionGroupFingerprint({
    ...group, permissions: ['A', 'MANAGE_FILES'], restrictedByExtendedScope: true, retainedByExtendedScope: ['MANAGE_FILES'],
  })
  const hidden = permissionGroupFingerprint({ ...group, permissions: ['A'], restrictedByExtendedScope: true })

  it('開閉だけの違い（範囲外の名前が隠れる場合を含む）は、同じ内容とみなす', () => {
    expect(sameGroupContent(open, retained)).toBe(true)
    expect(sameGroupContent(open, hidden)).toBe(true)
    expect(sameGroupContent(hidden, open)).toBe(true)
  })

  it('範囲外の権限の変化は、両方で見えていれば検出する', () => {
    expect(sameGroupContent(open, permissionGroupFingerprint({ ...group, permissions: ['A'] }))).toBe(false)
    expect(sameGroupContent(open, permissionGroupFingerprint({ ...group, permissions: ['A', 'MANAGE_SHIFTS'] }))).toBe(false)
  })

  it('範囲内の変化は、範囲外が隠れていても検出する。消えた対象は同じ内容にしない', () => {
    expect(sameGroupContent(open, permissionGroupFingerprint({ ...group, permissions: ['B'], restrictedByExtendedScope: true }))).toBe(false)
    expect(sameGroupContent(open, '')).toBe(false)
  })

  it('隠れた取り直しでは、範囲外まで見えていた基準を手放さない', () => {
    expect(refreshedBaseline(open, hidden)).toBe(open)
    expect(refreshedBaseline(hidden, open)).toBe(open)
  })
})
