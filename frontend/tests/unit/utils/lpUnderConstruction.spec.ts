import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  LP_CLOSED_VARIANT_FAQ_IDS,
  LP_LEGACY_USE_CASE_CLOSED_PROSE,
  LP_UNDER_CONSTRUCTION_CHIP_KEYS,
  LP_UNDER_CONSTRUCTION_ITEMS,
  LP_UNDER_CONSTRUCTION_SCOPE_ITEMS,
} from '~/utils/lpUnderConstruction'

/**
 * 先行リリース A4-5 T10（CMP-261201-2347）: LP の工事中の札の棚卸し表と 6 言語の文言。
 *
 * AC-8a 共通の札の i18n キー（badge・note）が 6 言語にそろい、空でない
 * AC-8k 棚卸し表の各項目について、6 言語で配列の長さが同じで、ja の該当 index の文にキーワードが含まれる。
 *       `*_closed` キーが 6 言語にそろう（順番がずれたら赤になる）
 * AC-8h 閉鎖中の文言（料金注記・FAQ）が「工事中」の趣旨
 */

const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Json = Record<string, unknown>

const load = (l: string): Json =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${l}/landing.json`), 'utf8').replace(/^\uFEFF/, '')) as Json

function at(root: Json, path: string): unknown {
  return path.split('.').reduce<unknown>((cur, k) => (cur && typeof cur === 'object' ? (cur as Json)[k] : undefined), root)
}

const nonEmpty = (v: unknown): boolean => typeof v === 'string' && v.trim().length > 0

describe('LP 工事中の棚卸し表と文言（A4-5 T10）', () => {
  it.each(LANGS)('(AC-8a) %s に札と節下の説明がある', (l) => {
    const d = load(l)
    expect(nonEmpty(at(d, 'landing.under_construction.badge')), `${l}.badge`).toBe(true)
    expect(nonEmpty(at(d, 'landing.under_construction.note')), `${l}.note`).toBe(true)
  })

  it('札を付けるチップは範囲外の 8 件（survey・回覧板は付けない）', () => {
    expect([...LP_UNDER_CONSTRUCTION_CHIP_KEYS].sort()).toEqual(
      ['billing', 'files', 'karte', 'matching', 'reservation', 'shift', 'village', 'wallet'],
    )
    const ja = load('ja')
    for (const k of LP_UNDER_CONSTRUCTION_CHIP_KEYS) {
      expect(nonEmpty(at(ja, `landing.v2.features.items.${k}.title`)), k).toBe(true)
    }
  })

  describe('(AC-8k) 配列の項目', () => {
    it.each(LP_UNDER_CONSTRUCTION_ITEMS.map((i) => [`${i.path}[${i.index}]`, i] as const))('%s', (_label, item) => {
      const lengths = LANGS.map((l) => {
        const arr = at(load(l), item.path)
        expect(Array.isArray(arr), `${l}.${item.path}`).toBe(true)
        return (arr as unknown[]).length
      })
      expect(new Set(lengths).size, `${item.path} の長さが 6 言語でそろう`).toBe(1)
      const jaArr = at(load('ja'), item.path) as string[]
      expect(item.index).toBeLessThan(jaArr.length)
      expect(jaArr[item.index], `${item.path}[${item.index}]`).toContain(item.jaKeyword)
    })
  })

  it('(AC-8k) 範囲別タブの項目は ja のキーワードを含み 6 言語にある', () => {
    expect(LP_UNDER_CONSTRUCTION_SCOPE_ITEMS.map((s) => `${s.scope}.f${s.index}`).sort()).toEqual(
      ['org.f2', 'personal.f0', 'team.f0', 'team.f2'],
    )
    for (const s of LP_UNDER_CONSTRUCTION_SCOPE_ITEMS) {
      const key = `landing.v2.scope.${s.scope}.f${s.index}`
      for (const l of LANGS) expect(nonEmpty(at(load(l), key)), `${l}.${key}`).toBe(true)
      expect(at(load('ja'), key), key).toContain(s.jaKeyword)
    }
  })

  it('(AC-8k) *_closed キーが 6 言語にそろう', () => {
    const keys = [
      ...LP_CLOSED_VARIANT_FAQ_IDS.map((id) => `landing.v2.cta.faq.${id}.a_closed`),
      'landing.faq.items.0.a_closed',
      'landing.faq.items.1.a_closed',
      ...Object.entries(LP_LEGACY_USE_CASE_CLOSED_PROSE).flatMap(([i, fields]) =>
        fields.map((f) => `landing.useCases.items.${i}.${f}_closed`),
      ),
    ]
    expect(LP_CLOSED_VARIANT_FAQ_IDS).toEqual([0, 8, 9])
    for (const key of keys) {
      for (const l of LANGS) expect(nonEmpty(at(load(l), key)), `${l}.${key}`).toBe(true)
    }
  })

  it('(AC-8h) ja の閉鎖中の文言は「工事中」にそろい、「準備中」を使わない', () => {
    const ja = load('ja')
    const closedTexts: [string, unknown][] = [
      ['pricing_note', (at(ja, 'landing.v2.features.pricing_note_closed_segments') as string[]).join('')],
      ...LP_CLOSED_VARIANT_FAQ_IDS.map((id) => [`faq.${id}`, at(ja, `landing.v2.cta.faq.${id}.a_closed`)] as [string, unknown]),
      ['legacy faq.0', at(ja, 'landing.faq.items.0.a_closed')],
      ['legacy faq.1', at(ja, 'landing.faq.items.1.a_closed')],
    ]
    for (const [label, text] of closedTexts) {
      expect(text, label).toContain('工事中')
      expect(text, label).not.toContain('準備中')
    }
    // FAQ 8: 会費の代理支払いだけが工事中。FAQ 9: 見守り者の登録はできる、到着・退場と不在アラートは工事中
    expect(at(ja, 'landing.v2.cta.faq.8.a_closed')).toContain('会費')
    expect(at(ja, 'landing.v2.cta.faq.9.a_closed')).toContain('見守り者')
  })

  it('(AC-8h) en の料金注記の分節の間は NBSP で、「under construction」の趣旨', () => {
    const segs = at(load('en'), 'landing.v2.features.pricing_note_closed_segments') as string[]
    expect(segs[0]!.endsWith('\u00a0')).toBe(true)
    expect(segs.join('')).toMatch(/under construction/i)
  })
})
