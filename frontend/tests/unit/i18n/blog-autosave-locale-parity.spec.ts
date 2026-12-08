// @vitest-environment node
import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * CMP-261206-0729 AC-16: 公開中の記事の自動保存停止の文言（common.json の blog.autoSave.*）の 6 言語パリティ。
 *
 * - blog.autoSave.suspendedWhilePublished: 公開中（PUBLISHED）は自動保存しない旨の常設の案内（保存で編集前の版が残る）
 * - blog.autoSave.suspendedWhileArchived: アーカイブ済みは自動保存しない旨の常設の案内（ARCHIVED の保存は版を作らないので、履歴に残るとは書かない）
 * - blog.autoSave.suspendedNotice: サーバが 409 CMS_030 を返して自動保存を止めたときの通知
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const REQUIRED_KEYS = ['suspendedWhilePublished', 'suspendedWhileArchived', 'suspendedNotice'] as const
/** かな（ひらがな・カタカナ）。ja 以外の値に残っていないことを確かめる。 */
const KANA = /[぀-ヿ]/

const here = dirname(fileURLToPath(import.meta.url))
const localesDir = resolve(here, '../../../app/locales')

function loadAutoSave(lang: string): Record<string, unknown> {
  const json = JSON.parse(readFileSync(resolve(localesDir, lang, 'common.json'), 'utf-8')) as {
    blog?: { autoSave?: Record<string, unknown> }
  }
  return json.blog?.autoSave ?? {}
}

describe('CMP-261206-0729 blog.autoSave の停止文言の 6 言語パリティ（AC-16）', () => {
  for (const lang of LANGS) {
    it(`${lang}/common.json に停止文言のキーが非空文字列で揃っている`, () => {
      const ns = loadAutoSave(lang)
      const missing = REQUIRED_KEYS.filter(k => typeof ns[k] !== 'string' || (ns[k] as string).trim() === '')
      expect({ lang, missing }).toEqual({ lang, missing: [] })
    })
  }

  for (const lang of LANGS.filter(l => l !== 'ja')) {
    it(`${lang} の停止文言にかなが残っていない`, () => {
      const ns = loadAutoSave(lang)
      const residue = REQUIRED_KEYS.filter(k => typeof ns[k] === 'string' && KANA.test(ns[k] as string))
      expect({ lang, residue }).toEqual({ lang, residue: [] })
    })
  }

  it('blog.autoSave のキー集合が 6 言語で一致する', () => {
    const base = Object.keys(loadAutoSave('ja')).sort()
    for (const lang of LANGS) {
      expect({ lang, keys: Object.keys(loadAutoSave(lang)).sort() }).toEqual({ lang, keys: base })
    }
  })
})
