// @vitest-environment node
import { existsSync, readFileSync, readdirSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

/**
 * CMP-261204-1816 AC-9: カルテ画面（F07.4）の文言を chart_record.json の 6 言語へ移す。
 *
 *   CRL-01 6言語すべてにあり、キー集合が ja と一致する
 *   CRL-02 nuxt.config.ts に6言語とも登録されている
 *   CRL-03 値が空文字でなく、ja 以外にかな・カナが無い（zh は漢字を正当に使うため、かなだけ見る）
 *   CRL-04 カルテの画面・部品に日本語の直書きが無い（コメント行を除く）
 */
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const FILE = 'chart_record.json'
const KANA = /[぀-ヿ]/
const JA = /[぀-ヿ一-鿿]/
const COMMENT = /^\s*(\/\/|\*|\/\*|<!--)/

function path(locale: string) {
  return resolve(process.cwd(), 'app', 'locales', locale, FILE)
}

function read(locale: string): Record<string, unknown> {
  const raw = readFileSync(path(locale), 'utf8')
  return JSON.parse(raw.charCodeAt(0) === 0xfeff ? raw.slice(1) : raw)
}

function leaves(value: unknown, prefix = ''): [string, unknown][] {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return [[prefix, value]]
  return Object.entries(value).flatMap(([k, v]) => leaves(v, prefix ? `${prefix}.${k}` : k))
}

describe('chart_record.json', () => {
  it('CRL-01: 6言語にあり、キー集合が ja と一致', () => {
    for (const locale of locales) expect(existsSync(path(locale)), locale).toBe(true)
    const jaKeys = leaves(read('ja')).map(([k]) => k).sort()
    expect(jaKeys.length).toBeGreaterThan(30)
    for (const locale of locales) {
      expect(leaves(read(locale)).map(([k]) => k).sort(), locale).toEqual(jaKeys)
    }
  })

  it('CRL-02: nuxt.config.ts に登録', () => {
    const config = readFileSync(resolve(process.cwd(), 'nuxt.config.ts'), 'utf8')
    for (const locale of locales) expect(config, locale).toContain(`'${locale}/${FILE}'`)
  })

  it('CRL-03: 空文字が無く、ja 以外に日本語が無い', () => {
    for (const locale of locales) {
      const entries = leaves(read(locale))
      expect(entries.filter(([, v]) => typeof v !== 'string' || v.trim() === ''), locale).toEqual([])
      if (locale === 'ja') continue
      const pattern = locale === 'zh' ? KANA : JA
      expect(entries.filter(([, v]) => pattern.test(String(v))), locale).toEqual([])
    }
  })
})

describe('カルテ画面の日本語直書き番人（CRL-04）', () => {
  const app = resolve(process.cwd(), 'app')
  const targets = [
    ...readdirSync(resolve(app, 'components/chart')).filter(f => f.endsWith('.vue')).map(f => `components/chart/${f}`),
    'pages/teams/[slug]/charts.vue',
    'pages/my/charts.vue',
  ]

  for (const file of targets) {
    it(`${file} に日本語の直書きが無い`, () => {
      const hits = readFileSync(resolve(app, file), 'utf8')
        .split(/\r?\n/)
        .map((l, i) => ({ l, n: i + 1 }))
        .filter(({ l }) => JA.test(l) && !COMMENT.test(l))
        .map(({ l, n }) => `${file}:${n}: ${l.trim()}`)
      expect(hits).toEqual([])
    })
  }
})
