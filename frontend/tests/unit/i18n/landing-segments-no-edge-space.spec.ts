// @vitest-environment node
import { describe, it, expect } from 'vitest'
import { readdirSync, readFileSync, existsSync } from 'node:fs'
import { join } from 'node:path'

/**
 * LpWrapText は *_segments を分節ごとに inline-block で描画するため、
 * 分節の先頭・末尾の通常の空白(U+0020)は潰れて語が連結される。
 * 語間の空白は NBSP(U+00A0) で書く規約。全ロケールで通常の空白が端にないことを検査する。
 */
const LOCALES_DIR = join(process.cwd(), 'app', 'locales')

function collect(node: unknown, path: string, out: { path: string; value: string }[]): void {
  if (Array.isArray(node)) {
    if (path.endsWith('_segments')) {
      node.forEach((v, i) => {
        if (typeof v === 'string') out.push({ path: `${path}[${i}]`, value: v })
      })
    }
    node.forEach((v, i) => collect(v, `${path}[${i}]`, out))
  } else if (node && typeof node === 'object') {
    for (const [k, v] of Object.entries(node)) collect(v, path ? `${path}.${k}` : k, out)
  }
}

describe('landing.json *_segments の端の空白', () => {
  const locales = readdirSync(LOCALES_DIR).filter((l) => existsSync(join(LOCALES_DIR, l, 'landing.json')))

  it('ロケールが検出される', () => {
    expect(locales.length).toBeGreaterThan(0)
  })

  for (const locale of locales) {
    it(`${locale}: 分節の先頭・末尾に通常の空白がない`, () => {
      const json = JSON.parse(readFileSync(join(LOCALES_DIR, locale, 'landing.json'), 'utf-8'))
      const items: { path: string; value: string }[] = []
      collect(json, '', items)
      const bad = items.filter((i) => i.value.startsWith(' ') || i.value.endsWith(' ')).map((i) => i.path)
      expect(bad).toEqual([])
    })
  }
})
