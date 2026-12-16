import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

/**
 * CMP-261211-1354 アリシゼーション #3 — 権限グループの閲覧専用の注記に内部ロール名（SYSTEM_ADMIN）を出さない。
 * 運営アカウントはチーム・組織に所属できない（docs/security/03 §3.6）ので「兼任している場合」はありえない状態の説明でもある。
 * チーム・組織・旧管理画面の注記と割当・作成のロック文言を 6 言語すべてで検査する。
 */
const LOCALES = ['ja', 'en', 'de', 'zh', 'ko', 'es'] as const
const root = resolve(__dirname, '../../../app/locales')

function get(obj: unknown, path: string): unknown {
  return path.split('.').reduce<unknown>((o, k) => (o as Record<string, unknown> | undefined)?.[k], obj)
}

const KEYS: Array<[file: string, key: string]> = [
  ['admin_console.json', 'adminConsole.permissionGroups.adminOnlyNotice'],
  ['team_affiliations.json', 'teamAffiliations.permission_groups.admin_only_notice'],
  ['team_affiliations.json', 'teamAffiliations.permission_groups.org_admin_only_notice'],
  ['team_affiliations.json', 'teamAffiliations.member_menu.admin_only_locked'],
  ['team_affiliations.json', 'teamAffiliations.group_form.admin_only_locked'],
]

describe('権限グループの注記に内部ロール名を出さない（CMP-261211-1354）', () => {
  it.each(LOCALES)('%s: 注記・ロック文言が存在し、SYSTEM_ADMIN を含まない', (locale) => {
    for (const [file, key] of KEYS) {
      const json = JSON.parse(readFileSync(resolve(root, locale, file), 'utf-8'))
      const value = get(json, key)
      expect(value, `${locale}/${file} ${key}`).toBeTypeOf('string')
      expect(value as string, `${locale}/${file} ${key}`).not.toMatch(/SYSTEM_ADMIN/)
    }
  })
})
