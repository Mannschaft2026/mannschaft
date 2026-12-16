import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * CMP-261202-1047 AC-23: 非公開（UNPUBLISHED）・再公開と、状態ラベルの i18n キーが 6 言語にそろい、
 * ja 以外の値に日本語（ひらがな・カタカナ・漢字）が残っていないこと。
 *
 * ロケール全体の日本語残りは番人 locale-no-japanese-residue.spec.ts が見る。本テストは本戦役で足したキーの
 * 有無と訳の有無を直接確かめる（キーの欠落は番人では検出できないため）。
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const BOM = 0xfeff
const here = dirname(fileURLToPath(import.meta.url))
const localesDir = resolve(here, '../../../app/locales')

const COMMON_KEYS = [
  'blog.post.unpublished',
  'blog.post.republishButton',
  'blog.post.republishSuccess',
  'blog.post.unpublishButton',
  'blog.post.unpublishSuccess',
  'blog.post.publishButton',
  'blog.post.publishSuccess',
  'blog.post.deleteSuccess',
  'blog.post.status.draft',
  'blog.post.status.published',
  'blog.post.status.scheduled',
  'blog.post.status.pendingSelfReview',
  'blog.post.status.pendingReview',
  'blog.post.status.rejected',
  'blog.post.status.archived',
  'blog.post.status.unpublished',
]
const DASHBOARD_KEYS = ['dashboard.widgets.myBlog.status.unpublished']

/** ひらがな・カタカナ（zh は漢字を使うため漢字では判定しない。漢字の残りは番人 locale-no-japanese-residue が見る）。 */
const KANA = /[぀-ヿ]/

function readJson(lang: string, file: string): unknown {
  const raw = readFileSync(resolve(localesDir, lang, file), 'utf-8')
  return JSON.parse(raw.charCodeAt(0) === BOM ? raw.slice(1) : raw)
}

function lookup(root: unknown, key: string): unknown {
  return key.split('.').reduce<unknown>(
    (node, part) => (node && typeof node === 'object' ? (node as Record<string, unknown>)[part] : undefined),
    root,
  )
}

describe('ブログ非公開の i18n キー（CMP-261202-1047 AC-23）', () => {
  for (const lang of LANGS) {
    it(`${lang}: 追加したキーがあり、空でない文字列である`, () => {
      const common = readJson(lang, 'common.json')
      const dashboard = readJson(lang, 'dashboard.json')
      for (const key of COMMON_KEYS) {
        const value = lookup(common, key)
        expect(typeof value, `${lang} common ${key}`).toBe('string')
        expect((value as string).trim(), `${lang} common ${key}`).not.toBe('')
      }
      for (const key of DASHBOARD_KEYS) {
        const value = lookup(dashboard, key)
        expect(typeof value, `${lang} dashboard ${key}`).toBe('string')
        expect((value as string).trim(), `${lang} dashboard ${key}`).not.toBe('')
      }
    })
  }

  for (const lang of LANGS.filter(l => l !== 'ja')) {
    it(`${lang}: 追加したキーの値に日本語（かな）が残っていない`, () => {
      const common = readJson(lang, 'common.json')
      const dashboard = readJson(lang, 'dashboard.json')
      for (const key of COMMON_KEYS) {
        expect(String(lookup(common, key)), `${lang} ${key}`).not.toMatch(KANA)
      }
      for (const key of DASHBOARD_KEYS) {
        expect(String(lookup(dashboard, key)), `${lang} ${key}`).not.toMatch(KANA)
      }
    })
  }

  it('ja の非公開ラベルは「非公開」、再公開ボタンは「再公開」', () => {
    const common = readJson('ja', 'common.json')
    expect(lookup(common, 'blog.post.unpublished')).toBe('非公開')
    expect(lookup(common, 'blog.post.status.unpublished')).toBe('非公開')
    expect(lookup(common, 'blog.post.republishButton')).toBe('再公開')
  })
})
