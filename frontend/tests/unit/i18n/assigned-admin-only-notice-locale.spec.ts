// CMP-261225-0902（N7。CMP-261211-1354 のアリシゼーションの所感）: メンバー一覧の表の上に 1 回だけ出る注記
// teamAffiliations.member_menu.assigned_admin_only が、表全体への注記として自然な文であること。
// 主語を 1 人（This member など）にせず、「権限グループの割当があるメンバー」を主語にして、管理者だけが除名・ロール変更できることを伝える。
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const APP = resolve(__dirname, '../../../app')
const KEY = 'teamAffiliations.member_menu.assigned_admin_only'

function value(locale: string): string {
  const root = JSON.parse(readFileSync(resolve(APP, 'locales', locale, 'team_affiliations.json'), 'utf8'))
  const found = KEY.split('.').reduce<unknown>((o, k) => (o && typeof o === 'object' ? (o as Record<string, unknown>)[k] : undefined), root)
  if (typeof found !== 'string') throw new Error(`${locale}: ${KEY} が無い`)
  return found
}

describe('N7: 表の上の注記（assigned_admin_only）は 1 人を主語にしない', () => {
  it('en: 新しい文（権限グループの割当があるメンバーを主語にし、何を管理者だけができるかを明示する）', () => {
    expect(value('en')).toBe('Members with permission groups assigned can only be removed or have their role changed by an admin')
  })

  it.each([
    ['en', /\bThis member\b|\bremove them\b/],
    ['zh', /该成员/],
    ['es', /\bEste miembro\b/],
    ['de', /\bDiesem Mitglied\b/],
  ])('%s: 1 人を主語にした言い回しを残さない', (locale, singular) => {
    expect(value(locale)).not.toMatch(singular)
  })

  it.each([
    ['zh', '已分配权限组的成员'],
    ['ko', '권한 그룹이 할당된 멤버'],
    ['es', 'los miembros con grupos de permisos asignados'],
    ['de', 'Mitglieder mit zugewiesenen Berechtigungsgruppen'],
  ])('%s: 「権限グループの割当があるメンバー」を主語（対象）にする', (locale, subject) => {
    expect(value(locale)).toContain(subject)
  })

  it('ja は変えない（問題なし）', () => {
    expect(value('ja')).toBe('権限グループの割当があるため、除名・ロール変更は管理者だけができます')
  })
})
