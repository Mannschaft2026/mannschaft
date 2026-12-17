// @vitest-environment node
import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * CMP-261208-0559: ブログ編集画面の保存・自動保存の失敗の文言（common.json）の 6 言語パリティ。
 *
 * - blog.post.saveFailed / blog.autoSave.failed: 5xx・通信失敗（時間をおいて保存し直す）
 * - blog.post.saveInvalid / blog.autoSave.failedInvalid: 4xx（本文の字数超過など入力内容を受け付けない）
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const REQUIRED = [
  ['post', 'saveFailed'], ['post', 'saveInvalid'], ['autoSave', 'failed'], ['autoSave', 'failedInvalid'],
] as const
/** かな（ひらがな・カタカナ）。ja 以外の値に残っていないことを確かめる。 */
const KANA = /[぀-ヿ]/

const here = dirname(fileURLToPath(import.meta.url))
const localesDir = resolve(here, '../../../app/locales')

function values(lang: string): Record<string, unknown> {
  const json = JSON.parse(readFileSync(resolve(localesDir, lang, 'common.json'), 'utf-8')) as {
    blog?: Record<string, Record<string, unknown> | undefined>
  }
  return Object.fromEntries(REQUIRED.map(([ns, key]) => [`${ns}.${key}`, json.blog?.[ns]?.[key]]))
}

describe('CMP-261208-0559 ブログの保存失敗の文言の 6 言語パリティ', () => {
  for (const lang of LANGS) {
    it(`${lang}/common.json に保存失敗の文言が非空文字列で揃い、字数の上限（50,000）を含む`, () => {
      const v = values(lang)
      const missing = Object.entries(v).filter(([, s]) => typeof s !== 'string' || s.trim() === '').map(([k]) => k)
      expect({ lang, missing }).toEqual({ lang, missing: [] })
      expect(String(v['post.saveInvalid'])).toMatch(/50[,.]000/)
      expect(String(v['autoSave.failedInvalid'])).toMatch(/50[,.]000/)
    })
  }

  for (const lang of LANGS.filter(l => l !== 'ja')) {
    it(`${lang} の保存失敗の文言にかなが残っていない`, () => {
      const leftovers = Object.entries(values(lang)).filter(([, s]) => KANA.test(String(s))).map(([k]) => k)
      expect({ lang, leftovers }).toEqual({ lang, leftovers: [] })
    })
  }
})
