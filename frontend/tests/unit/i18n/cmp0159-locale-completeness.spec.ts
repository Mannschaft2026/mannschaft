import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * CMP-261124-0159 PR-Z: 本戦役で追加した FE の i18n キーの 6 言語完全性（AC-0159-89）。
 *
 * - F01.2 02「チームの非公開化」の team_visibility.*（common.json）が 6 言語すべてに空でない文字列である。
 * - ja 以外の値にかな（ひらがな・カタカナ）が残っていない（日本語の置き去りを防ぐ。漢字は zh と区別できないため
 *   かなで判定する。全体の番人は locale-no-japanese-residue.spec.ts）。
 * - 公開範囲 MEMBERS_AND_ABOVE の表示は ja で「メンバー限定」（F00.5 §2.6 の用語）。
 * - F06.4 §15.6 の activity.stats.* は activity-stats-locale.spec.ts が固定する。F00 §20.8 の 403/404 表示は既存の
 *   common.scopeNotFound.* を使う（新規キーなし。2026-11-27 マスター裁定で team.access.* は作らない）。
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const here = dirname(fileURLToPath(import.meta.url))
const appDir = resolve(here, '../../../app')

type Json = { [k: string]: unknown }
const isObj = (v: unknown): v is Json => !!v && typeof v === 'object' && !Array.isArray(v)
function readCommon(lang: string): Json {
  return JSON.parse(readFileSync(resolve(appDir, 'locales', lang, 'common.json'), 'utf-8').replace(/^\u{FEFF}/u, '')) as Json
}
function lookup(root: Json, path: string): unknown {
  return path.split('.').reduce<unknown>((node, k) => (isObj(node) ? node[k] : undefined), root)
}

/** F01.2 02「CMP-261124-0159: チームの非公開化」の i18n キー表。 */
const TEAM_VISIBILITY_KEYS = [
  'team_visibility.confirmMembersOnly.title',
  'team_visibility.confirmMembersOnly.body',
  'team_visibility.confirmMembersOnly.bodyNone',
  'team_visibility.confirmMembersOnly.confirm',
  'team_visibility.confirmMembersOnly.cancel',
  'team_visibility.supporterSettingInactive',
  'team_visibility.save',
  'team_visibility.confirmRequired',
  'team_visibility.conflictReload',
  'team_visibility.MEMBERS_AND_ABOVE',
  'team_visibility.transitionDone',
  'team_visibility.supporterInviteDisabled',
]

const KANA = /[\u3040-\u309F\u30A0-\u30FF]/

describe.each(LANGS)('CMP-261124-0159 の i18n キー（%s）', (lang) => {
  const common = readCommon(lang)

  it.each(TEAM_VISIBILITY_KEYS)('%s が空でない文字列である', (key) => {
    const v = lookup(common, key)
    expect(typeof v, key).toBe('string')
    expect((v as string).trim().length, key).toBeGreaterThan(0)
  })

  if (lang !== 'ja') {
    it.each(TEAM_VISIBILITY_KEYS)('%s にかなが残っていない（その言語の訳である）', (key) => {
      expect(lookup(common, key) as string, key).not.toMatch(KANA)
    })
  }
})

describe('用語', () => {
  it('ja の MEMBERS_AND_ABOVE は「メンバー限定」', () => {
    expect(lookup(readCommon('ja'), 'team_visibility.MEMBERS_AND_ABOVE')).toBe('メンバー限定')
  })
})
