import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'
import { createI18n } from 'vue-i18n'

/**
 * CMP-261010-1127 AC-1127-35: 公開範囲・サポーター受け入れの設定欄の i18n キーの 6 言語完全性。
 *
 * - scope_settings.*（common.json）が 6 言語すべてに空でない文字列である。
 * - ja 以外の値にかなが残っていない（全体の番人は locale-no-japanese-residue.spec.ts）。
 * - 人数（scope_settings.memberCount）は 0・1・複数で数を含み、en は 1 と複数で文言が変わる。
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

/** 試練の部品 spec（OrgInfoTab.cmp1127・TeamDetailInfo.supporterToggle.cmp1127）が使うキー。 */
const SCOPE_SETTINGS_KEYS = [
  'scope_settings.visibility.label',
  'scope_settings.visibility.save',
  'scope_settings.visibility.saved',
  'scope_settings.visibility.confirmToPrivate.title',
  'scope_settings.visibility.confirmToPrivate.body',
  'scope_settings.visibility.confirmToPublic.title',
  'scope_settings.visibility.confirmToPublic.body',
  'scope_settings.supporter.label',
  'scope_settings.supporter.enabled',
  'scope_settings.supporter.disabled',
  'scope_settings.supporter.saved',
  'scope_settings.supporter.disableConfirm.title',
  'scope_settings.supporter.disableConfirm.body',
  'scope_settings.conflictReload',
  'scope_settings.savedButReloadFailed',
  'scope_settings.reloadFailedAfterConflict',
  'scope_settings.reloadRetry',
  'scope_settings.permissionLost',
  'scope_settings.versionMissing',
  'scope_settings.memberCount',
  // 実装で足したキー（検分 低⑥）
  'scope_settings.supporterCount',
  'scope_settings.applications.loadMore',
  'scope_settings.applications.bulkLimit',
  'scope_settings.applications.loadFailed',
]

/** vue-i18n の t() の型は全メッセージから展開されて深くなりすぎるため、使う形だけに絞る。 */
type PluralT = (key: string, named: Record<string, unknown>, plural: number) => string
const pluralT = (i18n: { global: unknown }): PluralT => (i18n.global as { t: PluralT }).t

const KANA = /[\u3040-\u309F\u30A0-\u30FF]/

describe.each(LANGS)('CMP-261010-1127 の i18n キー（%s）', (lang) => {
  const common = readCommon(lang)

  it.each(SCOPE_SETTINGS_KEYS)('%s が空でない文字列である', (key) => {
    const v = lookup(common, key)
    expect(typeof v, key).toBe('string')
    expect((v as string).trim().length, key).toBeGreaterThan(0)
  })

  if (lang !== 'ja') {
    it.each(SCOPE_SETTINGS_KEYS)('%s にかなが残っていない（その言語の訳である）', (key) => {
      const v = lookup(common, key)
      expect(typeof v, key).toBe('string')
      expect(v as string, key).not.toMatch(KANA)
    })
  }

  it.each([0, 1, 5])('memberCount は人数 %i を含む', (n) => {
    const i18n = createI18n({ legacy: false, locale: lang, messages: { [lang]: common } as never })
    expect(pluralT(i18n)('scope_settings.memberCount', { count: n }, n)).toContain(String(n))
  })
})

describe('人数の複数形（en）', () => {
  it('1 と 5 で文言が変わる（単数・複数）', () => {
    const i18n = createI18n({ legacy: false, locale: 'en', messages: { en: readCommon('en') } as never })
    const one = pluralT(i18n)('scope_settings.memberCount', { count: 1 }, 1).replace('1', '#')
    const many = pluralT(i18n)('scope_settings.memberCount', { count: 5 }, 5).replace('5', '#')
    expect(one).not.toBe(many)
  })
})
