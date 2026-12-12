// @vitest-environment node
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { resolveApiErrorMessage } from '~/utils/resolveApiErrorMessage'
import { flattenStrings } from '../helpers/friendI18nContract'

/**
 * CMP-261205-2114 アリシゼーション ALIC-1 — カルテの顧客がチームに在籍しない（422 CHART_015）とき、
 * BE の日本語 message ではなく利用中の言語の文言を出す（英語画面に日本語の本文が混ざらない）。
 */

const LOCALES = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const KEY = 'chartRecord.error.CHART_015'
const BE_MESSAGE = '顧客がこのチームに所属していません'
const CJK = /[\u3040-\u30ff\u4e00-\u9fff]/
const KANA = /[\u3040-\u30ff]/

const messagesOf = (locale: string): Record<string, string> =>
  flattenStrings(
    JSON.parse(
      readFileSync(resolve(process.cwd(), `app/locales/${locale}/chart_record.json`), 'utf8').replace(
        /^\uFEFF/,
        '',
      ),
    ),
  )

const translatorOf = (locale: string) => {
  const messages = messagesOf(locale)
  return {
    t: (key: string) => messages[key] ?? key,
    te: (key: string) => Object.hasOwn(messages, key),
  }
}

describe('ALIC-1 CHART_015 は利用中の言語の文言を BE の message より優先する', () => {
  it('en では BE の日本語 message ではなく英語の訳を返す', () => {
    const message = resolveApiErrorMessage(translatorOf('en'), 'CHART_015', BE_MESSAGE)
    expect(message).toBe(messagesOf('en')[KEY])
    expect(message).not.toMatch(CJK)
  })

  it('ja では chartRecord の文言を返す', () => {
    expect(resolveApiErrorMessage(translatorOf('ja'), 'CHART_015', BE_MESSAGE)).toBe(BE_MESSAGE)
  })

  it.each(LOCALES)('%s の chart_record.json に空でない訳がある（ja 以外は日本語のままにしない）', (locale) => {
    const value = messagesOf(locale)[KEY]
    expect(value?.trim(), `${locale} の ${KEY}`).toBeTruthy()
    if (locale !== 'ja') {
      expect(value).not.toBe(messagesOf('ja')[KEY])
      expect(value).not.toMatch(KANA)
    }
  })
})

/**
 * CMP-261206-1753 — カルテの担当者がチームの管理者として在籍しない（422 CHART_022）ときも、
 * BE の日本語 message ではなく利用中の言語の文言を出す。存在の有無を漏らさないよう理由はぼかす。
 */
describe('CHART_022 は利用中の言語の文言を BE の message より優先する', () => {
  const STAFF_KEY = 'chartRecord.error.CHART_022'
  const STAFF_BE_MESSAGE = 'この利用者はこのチームのカルテの担当者に指定できません'

  it('en では BE の日本語 message ではなく英語の訳を返す', () => {
    const message = resolveApiErrorMessage(translatorOf('en'), 'CHART_022', STAFF_BE_MESSAGE)
    expect(message).toBe(messagesOf('en')[STAFF_KEY])
    expect(message).not.toMatch(CJK)
  })

  it('ja では chartRecord の文言を返す', () => {
    expect(messagesOf('ja')[STAFF_KEY]?.trim()).toBeTruthy()
    expect(resolveApiErrorMessage(translatorOf('ja'), 'CHART_022', STAFF_BE_MESSAGE)).toBe(
      messagesOf('ja')[STAFF_KEY],
    )
  })

  it.each(LOCALES)(
    '%s の chart_record.json に空でない訳がある（ja 以外は日本語のままにしない）',
    (locale) => {
      const value = messagesOf(locale)[STAFF_KEY]
      expect(value?.trim(), `${locale} の ${STAFF_KEY}`).toBeTruthy()
      if (locale !== 'ja') {
        expect(value).not.toBe(messagesOf('ja')[STAFF_KEY])
        expect(value).not.toMatch(KANA)
      }
    },
  )
})
