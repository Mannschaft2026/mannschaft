import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

/**
 * CMP-261124-0159 PR-ALIC2: アリシゼーションの修正後の実機確認に残った FE の 2 点。
 * 1. 360px の /members で「予定の色」の列見出しが 48px 幅のまま縦に折り返す（ALIC-8 の取りこぼし）。
 * 2. ファイル共有の画面（FileBrowser）の本文が日本語の直書き（ALIC-9 の取りこぼし）。
 * レイアウトは jsdom では計算されないため、寸法を決める CSS（クラス・style）を直接固定する。
 */
const app = resolve(__dirname, '../../../app')
const read = (p: string) => readFileSync(resolve(app, p), 'utf-8')
const JA = /[぀-ヿ一-鿿]/
const COMMENT = /^\s*(\/\/|\*|\/\*|<!--)/
const stripBlocks = (s: string) => s.replace(/\/\*[\s\S]*?\*\/|<!--[\s\S]*?-->/g, m => m.replace(/[^\n]/g, ' '))
const literals = (p: string) => stripBlocks(read(p)).split(/\r?\n/).map((l, i) => ({ l, n: i + 1 })).filter(({ l }) => JA.test(l) && !COMMENT.test(l))

describe('ALIC-8（追補）: 360px のメンバー表の「予定の色」列', () => {
  it('列は固定幅ではなく最小幅で、見出しは折り返さない', () => {
    const table = read('components/MemberTable.vue')
    const column = table.match(/<Column[^>]*schedule\.memberColor\.column[^>]*>/)?.[0] ?? ''
    expect(column).not.toBe('')
    expect(column).toMatch(/style="min-width: 1\d\dpx"/)
    expect(column).not.toMatch(/style="width:/)
    expect(column).toMatch(/header-class="[^"]*whitespace-nowrap/)
  })
})

describe('ALIC-9（追補）: ファイル共有の画面の日本語直書きを置かない', () => {
  const langs = ['ja', 'en', 'zh', 'ko', 'es', 'de']
  const keys = ['root', 'createFolder', 'folderNamePlaceholder', 'empty', 'fileCount', 'loadFailed', 'downloadFailed',
    'fileDeleted', 'deleteFailed', 'folderCreated', 'createFailed']

  it('FileBrowser の UI 文字列に日本語の直書きが無い', () => {
    const f = 'components/filesharing/FileBrowser.vue'
    expect(literals(f).map(({ l, n }) => `${f}:${n}: ${l.trim()}`)).toEqual([])
  })

  it('FileBrowser が参照するキーが 6 言語すべてにあり、ja 以外に日本語が無い', () => {
    const src = read('components/filesharing/FileBrowser.vue')
    for (const key of keys) expect(src, key).toContain(`file_sharing.browser.${key}`)
    for (const lang of langs) {
      const json = JSON.parse(read(`locales/${lang}/file_sharing.json`)) as { file_sharing?: { browser?: Record<string, unknown> } }
      for (const key of keys) {
        const v = json.file_sharing?.browser?.[key]
        expect(typeof v, `${lang} ${key}`).toBe('string')
        if (lang !== 'ja') expect(v as string, `${lang} ${key}`).not.toMatch(lang === 'zh' ? /[぀-ヿ]/ : JA)
      }
      expect(json.file_sharing?.browser?.fileCount as string, `${lang} fileCount`).toContain('{count}')
    }
  })
})
