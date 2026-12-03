import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * CMP-261203-1520 受益者の適格喪失→期末解約: 新規 i18n キーの 6 言語揃い（AC8 / AC12）。
 * ja 以外にひらがな・カタカナが残っていないこと、{date} 補間が必要なキーに {date} があることも検証する。
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const here = dirname(fileURLToPath(import.meta.url))
const localesDir = resolve(here, '../../../app/locales')

const S = 'payment.membership.subscription.'
const B = 'payment.membership.subscribe.'

const KEYS_WITH_DATE = [
  `${S}cancelScheduledEligibilityLost`,
  `${S}cancelScheduledPayerWithdrawal`,
  `${B}errorEndingAtPeriodEnd`,
  `${S}cancelScheduledEligibilityLostMember`,
  `${S}cancelScheduledEligibilityLostFor`,
  `${S}cancelScheduledEligibilityLostMember`,
] as const

/** 注記に項目名 {item} を含むキー（アリシゼーション ALC-3）。 */
const KEYS_WITH_ITEM = [
  `${S}cancelScheduledEligibilityLost`,
  `${S}cancelScheduledEligibilityLostFor`,
  `${S}cancelScheduledEligibilityLostMember`,
] as const

const KEYS_PLAIN = [
  `${S}resumeIneligible`,
  `${S}resumeNotActive`,
  `${S}resumeEnding`,
  `${B}errorEndingAtPeriodEndNoDate`,
  `${B}toSubscriptionsList`,
  `${B}reselectBeneficiary`,
] as const

const NEW_KEYS = [...KEYS_WITH_DATE, ...KEYS_PLAIN]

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

describe('CMP-261203-1520 新キーの 6 言語揃い', () => {
  for (const lang of LANGS) {
    for (const key of NEW_KEYS) {
      it(`${lang}: ${key} が非空文字列で存在する`, () => {
        const v = lookup(load(lang), key)
        expect(typeof v).toBe('string')
        expect((v as string).trim().length).toBeGreaterThan(0)
      })
    }
    for (const key of KEYS_WITH_DATE) {
      it(`${lang}: ${key} は {date} を含む`, () => {
        expect(lookup(load(lang), key) as string).toContain('{date}')
      })
    }
  }

  for (const lang of LANGS) {
    for (const key of KEYS_WITH_ITEM) {
      it(`${lang}: ${key} は {item} を含む`, () => {
        expect(lookup(load(lang), key) as string).toContain('{item}')
      })
    }
    it(`${lang}: cancelScheduledEligibilityLostFor は {name} を含む`, () => {
      expect(lookup(load(lang), `${S}cancelScheduledEligibilityLostFor`) as string).toContain('{name}')
    })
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
