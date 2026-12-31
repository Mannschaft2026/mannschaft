// @vitest-environment node
import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * CMP-261231-0025 AC-14: ブログ編集画面で、未保存の入力は無いが送信中・アップロード中のときに出す離脱の確認の文言
 * （blog.leaveGuard.pendingConfirm。common.json）が 6 言語にあること。
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
/** かな（ひらがな・カタカナ）。ja 以外の値に残っていないことを確かめる。 */
const KANA = /[぀-ヿ]/

const here = dirname(fileURLToPath(import.meta.url))
interface Common {
  common: { unsavedChanges: { confirmLeave: string } }
  blog?: { leaveGuard?: { pendingConfirm?: unknown } }
}
const load = (lang: string) =>
  JSON.parse(readFileSync(resolve(here, '../../../app/locales', lang, 'common.json'), 'utf-8')) as Common
const pendingOf = (lang: string) => load(lang).blog?.leaveGuard?.pendingConfirm

describe('AC-14 送信中の離脱の確認の文言', () => {
  it.each(LANGS)('CMP-261231-0025 AC-14: %s に、未保存の文言とは別の空でない文言がある', (lang) => {
    const text = pendingOf(lang)
    expect(typeof text).toBe('string')
    expect(String(text).trim()).not.toBe('')
    expect(text).not.toBe(load(lang).common.unsavedChanges.confirmLeave)
    if (lang !== 'ja') expect(String(text)).not.toMatch(KANA)
  })

  it('CMP-261231-0025 AC-14: 6 言語の文言が互いに異なる（他言語の写しでない）', () => {
    expect(new Set(LANGS.map(pendingOf)).size).toBe(LANGS.length)
  })
})
