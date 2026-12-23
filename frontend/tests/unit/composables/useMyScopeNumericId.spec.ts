/**
 * CMP-260902-1016 AC-1（Codex 10 回目検分 P2-a）: ルートの識別子が数値 ID（/teams/42/admin/settings）でも、
 * 所属一覧の id と照合して数値 ID を解決する。slug だけを照合すると管理者でも /admin/* 項目が黙って全部消える。
 *
 * 数字だけの slug は BE の SlugValidator が禁止する（数値文字列は内部 ID として先に解釈されるため）ので、
 * 数値文字列の識別子は id としてだけ照合しても曖昧さは生じない。それでも安全側に、slug 一致を先に試す。
 */
import { beforeEach, describe, expect, it } from 'vitest'
import { useMyScopeNumericId } from '~/composables/useMyScopeNumericId'

beforeEach(() => {
  useTeamStore().$reset()
  useOrganizationStore().$reset()
  useTeamStore().myTeams = [
    { id: 42, slug: 'example', name: 'チーム甲' },
    { id: 43, slug: 'other', name: 'チーム乙' },
  ] as never
  useOrganizationStore().myOrganizations = [{ id: 7, slug: 'org-a', name: '組織A' }] as never
})

describe('AC-1 Codex10 P2-a: 数値 ID のルートでも所属一覧から数値 ID を解決する', () => {
  it('AC-1 Codex10 P2-a: チーム — slug・数値 ID のどちらのルートでも同じ数値 ID と名前になる', () => {
    expect(useMyScopeNumericId('team', 'example').numericScopeId.value).toBe(42)
    const byId = useMyScopeNumericId('team', '42')
    expect(byId.numericScopeId.value).toBe(42)
    expect(byId.scopeName.value).toBe('チーム甲')
    expect(byId.loadError.value).toBeNull()
  })

  it('AC-1 Codex10 P2-a: 組織 — 数値 ID のルートでも解決する', () => {
    expect(useMyScopeNumericId('organization', '7').numericScopeId.value).toBe(7)
    expect(useMyScopeNumericId('organization', 'org-a').numericScopeId.value).toBe(7)
  })

  it('AC-1 Codex10 P2-a: 所属していない数値 ID・正の安全整数でない文字列は解決しない', () => {
    for (const ref of ['99', '0', '-42', '4.2', '042x', '9007199254740993', '']) {
      expect(useMyScopeNumericId('team', ref).numericScopeId.value).toBeNull()
    }
  })

  it('AC-1 Codex10 P2-a: slug 一致を先に試す（数字だけの slug が万一あっても slug を優先）', () => {
    useTeamStore().myTeams = [
      { id: 5, slug: '42', name: 'slug が 42 のチーム' },
      { id: 42, slug: 'example', name: 'id が 42 のチーム' },
    ] as never
    const found = useMyScopeNumericId('team', '42')
    expect(found.numericScopeId.value).toBe(5)
    expect(found.scopeName.value).toBe('slug が 42 のチーム')
  })

  it('AC-1 Codex10 P2-a: 数値 ID のルートで一覧の id が不正なら ScopeNumericIdUnresolved のままにせず null（slug を流さない）', () => {
    useTeamStore().myTeams = [{ id: 'abc', slug: 'example', name: 'x' }] as never
    expect(useMyScopeNumericId('team', '42').numericScopeId.value).toBeNull()
  })
})
