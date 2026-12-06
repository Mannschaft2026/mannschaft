import { describe, it, expect } from 'vitest'
import { targetRoleLabel } from '../../../app/utils/permissionLabel'

const t = (key: string) => key

describe('targetRoleLabel', () => {
  it('MEMBER / DEPUTY_ADMIN は訳キーで表示する', () => {
    expect(targetRoleLabel(t, 'MEMBER')).toBe('teamAffiliations.group_form.target_role_member')
    expect(targetRoleLabel(t, 'DEPUTY_ADMIN')).toBe('teamAffiliations.group_form.target_role_deputy')
  })

  it('未知のロールはコードのまま返す', () => {
    expect(targetRoleLabel(t, 'OTHER')).toBe('OTHER')
  })

  it('未設定（undefined / null）は空表示にする', () => {
    expect(targetRoleLabel(t, undefined)).toBe('')
    expect(targetRoleLabel(t, null)).toBe('')
  })
})
