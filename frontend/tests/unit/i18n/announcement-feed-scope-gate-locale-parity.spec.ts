// @vitest-environment node
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { placeholderNames } from './localeResidue'

/**
 * CMP-261206-1822 — お知らせ一覧のスコープ門（見えないスコープは 404）に伴う i18n。
 *
 *   `announcement.feed.unavailable`（表示できません。再試行なし）と
 *   `announcement.feed.load_failed`（取得に失敗しました。再試行あり。直書きだった文言の移し先）が
 *   announcement.json の6言語にあり、空でなく、ja 以外に日本語（かな・漢字）を置かず、補間が ja と一致する。
 */
const LOCALES = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const KEYS = ['unavailable', 'load_failed'] as const
const JAPANESE_KANA = /[぀-ヿ]/

function feedMessage(locale: string, key: string): unknown {
  const path = resolve(__dirname, `../../../app/locales/${locale}/announcement.json`)
  const json = JSON.parse(readFileSync(path, 'utf8')) as { announcement?: { feed?: Record<string, unknown> } }
  return json.announcement?.feed?.[key]
}

describe('お知らせ一覧のスコープ門の i18n（CMP-261206-1822）', () => {
  for (const key of KEYS) {
    it.each(LOCALES)(`%s: announcement.feed.${key} が空でない`, (locale) => {
      const value = feedMessage(locale, key)
      expect(typeof value === 'string' && value.trim().length > 0, `${locale} に feed.${key} が無いか空`).toBe(true)
    })

    it.each(LOCALES.filter(l => l !== 'ja' && l !== 'zh'))(`%s: announcement.feed.${key} に日本語（かな）を置かない`, (locale) => {
      expect(String(feedMessage(locale, key))).not.toMatch(JAPANESE_KANA)
    })

    it(`zh: announcement.feed.${key} に日本語（かな）を置かず、ja と同じ文字列でない`, () => {
      const zh = String(feedMessage('zh', key))
      expect(zh).not.toMatch(JAPANESE_KANA)
      expect(zh).not.toBe(String(feedMessage('ja', key)))
    })

    it.each(LOCALES.filter(l => l !== 'ja'))(`%s: announcement.feed.${key} の補間が ja と一致する`, (locale) => {
      const ja = feedMessage('ja', key)
      const value = feedMessage(locale, key)
      expect(typeof ja).toBe('string')
      expect(typeof value).toBe('string')
      expect([...placeholderNames(String(value))].sort()).toEqual([...placeholderNames(String(ja))].sort())
    })
  }

  it('ja: 「表示できません」と「取得に失敗しました」は別の文言（再試行の有無で区別する）', () => {
    expect(feedMessage('ja', 'unavailable')).not.toBe(feedMessage('ja', 'load_failed'))
  })
})
