import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * payment.json の 6 言語キー揃い（CMP-261203-1523 AC-10）。
 *
 * - payment.json 全体のキー集合が 6 言語で完全一致すること（片言語だけの追加・欠落を検出する）。
 * - ペイウォールの購入可否の案内キー（payment.paywall.notPayable / goToTeam / goToOrganization）が
 *   6 言語すべてに非空文字列で存在し、ja 以外に日本語（かな）が残っていないこと。
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const here = dirname(fileURLToPath(import.meta.url))
const localesDir = resolve(here, '../../../app/locales')

const PAYWALL_KEYS = [
  'payment.paywall.notPayable',
  'payment.paywall.goToTeam',
  'payment.paywall.goToOrganization',
] as const

function load(lang: string): Record<string, unknown> {
  const raw = readFileSync(resolve(localesDir, lang, 'payment.json'), 'utf-8')
  return JSON.parse(raw.charCodeAt(0) === 0xfeff ? raw.slice(1) : raw) as Record<string, unknown>
}

function flattenKeys(obj: Record<string, unknown>, prefix = ''): string[] {
  return Object.entries(obj).flatMap(([key, value]) => {
    const path = prefix ? `${prefix}.${key}` : key
    return value && typeof value === 'object' && !Array.isArray(value)
      ? flattenKeys(value as Record<string, unknown>, path)
      : [path]
  })
}

function lookup(obj: Record<string, unknown>, path: string): unknown {
  return path.split('.').reduce<unknown>(
    (acc, k) => (acc && typeof acc === 'object' ? (acc as Record<string, unknown>)[k] : undefined),
    obj,
  )
}

describe('payment.json の 6 言語キー揃い', () => {
  const jaKeys = flattenKeys(load('ja')).sort()

  for (const lang of LANGS.filter((l) => l !== 'ja')) {
    it(`${lang}: キー集合が ja と完全一致する`, () => {
      expect(flattenKeys(load(lang)).sort()).toEqual(jaKeys)
    })
  }

  for (const lang of LANGS) {
    for (const key of PAYWALL_KEYS) {
      it(`${lang}: ${key} が非空文字列で存在する`, () => {
        const v = lookup(load(lang), key)
        expect(typeof v).toBe('string')
        expect((v as string).trim().length).toBeGreaterThan(0)
      })
    }
  }

  it('ペイウォール案内キー: ja 以外の言語にひらがな・カタカナを置かない', () => {
    const kana = /[぀-ヿ]/
    for (const lang of LANGS.filter((l) => l !== 'ja')) {
      for (const key of PAYWALL_KEYS) {
        expect(lookup(load(lang), key) as string).not.toMatch(kana)
      }
    }
  })
})
