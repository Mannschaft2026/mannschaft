import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * CMP-261010-1128 AC-1128-39（FE 試練）: 限定公開へのサポーター申請の画面で足す i18n キーの 6 言語完全性。
 *
 * - 下の CMP1128_KEYS が common.json の 6 言語すべてに空でない文字列で入っている。
 * - ja 以外の値にかなが残っていない（その言語の訳である）。全体の番人は locale-no-japanese-residue.spec.ts（緑のまま保つ）。
 * - ja の値は日本語（かなを含む）。en と同じ文字列を置いただけの未訳を ja に入れない。
 * - キーは部品 spec（ScopeDeniedEntry・SupporterEntryCard・SupporterManagementPanel.cmp1128・TeamDetailInfo.cmp1128・
 *   OrgInfoTab.cmp1128）が使うもの。直書きしない（部品は t() で参照する）。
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

const CMP1128_KEYS = [
  // 入口カード（ScopeDeniedEntry・SupporterEntryCard）
  'common.supporterEntry.title',
  'common.supporterEntry.description',
  'common.supporterEntry.apply',
  'common.supporterEntry.statusPending',
  'common.supporterEntry.cancel',
  'common.supporterEntry.refresh',
  // 取消カード（SupporterPendingCancelCard）
  'common.supporterEntry.pendingCancelMessage',
  // 申請・入口の失敗（409 SUPPORTER_001・429・その他の拒否）と取得失敗の再試行
  'common.supporterEntry.alreadyApplied',
  'common.supporterEntry.rateLimited',
  'common.supporterEntry.applyFailed',
  'common.supporterEntry.loadFailed',
  'common.supporterEntry.retry',
  // 管理パネル（ブロック・在籍による承認失敗、自動承認の注記）
  'scope_settings.applications.approveBlocked',
  'scope_settings.applications.approveAlreadyMember',
  'scope_settings.applications.autoApproveRestricted',
  // 受け入れスイッチの注意書き（チーム・組織）
  'scope_settings.supporter.restrictedEntryNoticeTeam',
  'scope_settings.supporter.restrictedEntryNoticeOrg',
] as const

const KANA = /[\u3040-\u309F\u30A0-\u30FF]/

describe.each(LANGS)('CMP-261010-1128 の i18n キー（%s）', (lang) => {
  const common = readCommon(lang)

  it.each(CMP1128_KEYS)('%s が空でない文字列である', (key) => {
    const v = lookup(common, key)
    expect(typeof v, key).toBe('string')
    expect((v as string).trim().length, key).toBeGreaterThan(0)
  })

  if (lang === 'ja') {
    it.each(CMP1128_KEYS)('%s は日本語の文言である', (key) => {
      const v = lookup(common, key)
      expect(typeof v, key).toBe('string')
      expect(v as string, key).toMatch(KANA)
    })
  }
  else {
    it.each(CMP1128_KEYS)('%s にかなが残っていない（その言語の訳である）', (key) => {
      const v = lookup(common, key)
      expect(typeof v, key).toBe('string')
      expect(v as string, key).not.toMatch(KANA)
    })
  }
})

describe('訳し分け', () => {
  it.each(CMP1128_KEYS)('%s は en と ja で異なる（未訳の写しでない）', (key) => {
    const enV = lookup(readCommon('en'), key)
    const jaV = lookup(readCommon('ja'), key)
    expect(typeof enV, key).toBe('string')
    expect(enV, key).not.toBe(jaV)
  })

  it('チームと組織の注意書きは別の文言（チーム名・組織名を言い分ける）', () => {
    for (const lang of LANGS) {
      const c = readCommon(lang)
      const team = lookup(c, 'scope_settings.supporter.restrictedEntryNoticeTeam')
      expect(typeof team, lang).toBe('string')
      expect(team, lang).not.toBe(lookup(c, 'scope_settings.supporter.restrictedEntryNoticeOrg'))
    }
  })
})
