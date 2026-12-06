import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * CMP-261202-0850 受益者スコープ所属チェック: 新規 i18n キーの 6 言語揃い（AC11）。
 *
 * 加入画面（payment.membership.subscribe.*）と保護者一括支払い画面
 * （payment.guardianBulkPayment.*）の新キーが 6 言語すべてに存在し、
 * ja 以外に日本語（かな）が残っていないことを検証する。
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const here = dirname(fileURLToPath(import.meta.url))
const localesDir = resolve(here, '../../../app/locales')

const NEW_KEYS = [
  'payment.membership.subscribe.itemUnavailable',
  'payment.membership.subscribe.errorPayerNotAuthorized',
  'payment.membership.subscribe.backToDashboard',
  'payment.membership.subscribe.retry',
  'payment.guardianBulkPayment.itemUnavailable',
  'payment.guardianBulkPayment.payerNotAuthorized',
] as const

function load(lang: string): Record<string, unknown> {
  const raw = readFileSync(resolve(localesDir, lang, 'payment.json'), 'utf-8')
  return JSON.parse(raw.charCodeAt(0) === 0xfeff ? raw.slice(1) : raw) as Record<string, unknown>
}

function lookup(obj: Record<string, unknown>, path: string): unknown {
  return path.split('.').reduce<unknown>(
    (acc, k) => (acc && typeof acc === 'object' ? (acc as Record<string, unknown>)[k] : undefined),
    obj,
  )
}

describe('CMP-261202-0850 新キーの 6 言語揃い', () => {
  for (const lang of LANGS) {
    for (const key of NEW_KEYS) {
      it(`${lang}: ${key} が非空文字列で存在する`, () => {
        const v = lookup(load(lang), key)
        expect(typeof v).toBe('string')
        expect((v as string).trim().length).toBeGreaterThan(0)
      })
    }
  }

  it('ja 以外の言語にひらがな・カタカナを置かない', () => {
    const kana = /[぀-ヿ]/
    for (const lang of LANGS.filter((l) => l !== 'ja')) {
      for (const key of NEW_KEYS) {
        expect(lookup(load(lang), key) as string).not.toMatch(kana)
      }
    }
  })

  it('ja と en は別文言である', () => {
    for (const key of NEW_KEYS) {
      expect(lookup(load('ja'), key)).not.toBe(lookup(load('en'), key))
    }
  })
})
