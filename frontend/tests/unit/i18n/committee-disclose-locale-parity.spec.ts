// @vitest-environment node
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * 試練: 委員会の開示項目（CMP-261126-1101 AC9）の文言が6言語すべてに、その言語の訳で入っていること。
 * あわせて、BE 契約（開示フラグ）が FE の型に入っていることを確かめる。
 *
 * 実装側が合わせる契約:
 *  - 文言は committee.json の `committee.disclose.*` に置く（REQUIRED_KEYS）。
 *  - 編集ボタンの文言は `committee.detail.edit`。
 *  - 生成型（openapi-typescript）の CommitteeCreateRequest / CommitteeUpdateRequest / CommitteeResponse に
 *    discloseStatus / disclosePeriod / disclosePurposeTag / discloseDescription が入る（docs/openapi.json 再生成）。
 *  - 手動型 `~/types/committee` の CommitteeDetail に同4項目がある。
 * 日本語残存の全体検査は既存の番人 locale-no-japanese-residue.spec.ts が受け持つ。
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const REQUIRED_KEYS = [
  'title', // 「組織のメンバーに見せる項目」見出し
  'hint', // 「名前はいつも見えます。ほかの項目は選んだものだけ見えます」
  'status', // 状態
  'period', // 活動期間
  'purpose_tag', // 目的タグ
  'description', // 説明文
  'always_on', // NAME_AND_PURPOSE で目的タグ・説明文が常に見えることの説明
] as const
const FLAGS = ['discloseStatus', 'disclosePeriod', 'disclosePurposeTag', 'discloseDescription'] as const

const here = dirname(fileURLToPath(import.meta.url))
const appDir = resolve(here, '../../../app')

function committeeLocale(lang: string): Record<string, unknown> {
  const json = JSON.parse(readFileSync(resolve(appDir, 'locales', lang, 'committee.json'), 'utf8'))
  return json.committee as Record<string, unknown>
}

function schemaBlock(source: string, name: string): string {
  const start = source.indexOf(`        ${name}: {`)
  expect(start, `生成型に ${name} がある`).toBeGreaterThanOrEqual(0)
  const end = source.indexOf('\n        };', start)
  return source.slice(start, end)
}

describe('CMP-261126-1101 委員会の開示項目の文言（6言語）', () => {
  for (const lang of LANGS) {
    it(`${lang}: committee.disclose.* と committee.detail.edit がある`, () => {
      const committee = committeeLocale(lang)
      const disclose = committee.disclose as Record<string, unknown> | undefined
      expect(disclose, `${lang} に committee.disclose がある`).toBeTruthy()
      for (const key of REQUIRED_KEYS) {
        expect(typeof disclose![key], `${lang}: committee.disclose.${key}`).toBe('string')
        expect((disclose![key] as string).trim().length, `${lang}: committee.disclose.${key} が空でない`).toBeGreaterThan(0)
      }
      const detail = committee.detail as Record<string, unknown>
      expect(typeof detail.edit, `${lang}: committee.detail.edit`).toBe('string')
    })
  }

  it('ja 以外は ja と同じ文字列を置かない（その言語の訳を入れる）', () => {
    const ja = committeeLocale('ja').disclose as Record<string, string> | undefined
    expect(ja).toBeTruthy()
    for (const lang of LANGS.filter((l) => l !== 'ja')) {
      const other = committeeLocale(lang).disclose as Record<string, string> | undefined
      expect(other, `${lang} に committee.disclose がある`).toBeTruthy()
      for (const key of REQUIRED_KEYS) {
        expect(other![key], `${lang}: committee.disclose.${key} が ja の写しでない`).not.toBe(ja![key])
      }
    }
  })
})

describe('CMP-261126-1101 検分対応の文言（期間の区切りと編集保存の通知、6言語）', () => {
  const PAIRS = [
    ['field', 'period_separator'],
    ['detail', 'edit_saved'],
  ] as const
  for (const lang of LANGS) {
    it(`${lang}: committee.field.period_separator と committee.detail.edit_saved がある`, () => {
      const committee = committeeLocale(lang)
      for (const [group, key] of PAIRS) {
        const value = (committee[group] as Record<string, unknown>)[key]
        expect(typeof value, `${lang}: committee.${group}.${key}`).toBe('string')
        expect((value as string).trim().length).toBeGreaterThan(0)
      }
    })
  }

  it('ja 以外は ja と同じ文字列を置かない', () => {
    const ja = committeeLocale('ja')
    for (const lang of LANGS.filter((l) => l !== 'ja')) {
      const other = committeeLocale(lang)
      for (const [group, key] of PAIRS) {
        expect((other[group] as Record<string, string>)[key], `${lang}: committee.${group}.${key}`)
          .not.toBe((ja[group] as Record<string, string>)[key])
      }
    }
  })
})

describe('CMP-261126-1101 開示フラグの型', () => {
  it('生成型の作成・更新リクエストと詳細レスポンスに開示フラグがある', () => {
    const generated = readFileSync(resolve(appDir, 'types/generated/index.ts'), 'utf8')
    for (const schema of ['CommitteeCreateRequest', 'CommitteeUpdateRequest', 'CommitteeResponse']) {
      const block = schemaBlock(generated, schema)
      for (const flag of FLAGS) {
        expect(block, `${schema}.${flag}`).toMatch(new RegExp(`\\b${flag}\\??: boolean;`))
      }
    }
  })

  it('手動型 CommitteeDetail に開示フラグがある', () => {
    const source = readFileSync(resolve(appDir, 'types/committee.ts'), 'utf8')
    const start = source.indexOf('export interface CommitteeDetail')
    expect(start).toBeGreaterThanOrEqual(0)
    const block = source.slice(start, source.indexOf('\n}', start))
    for (const flag of FLAGS) {
      expect(block, `CommitteeDetail.${flag}`).toMatch(new RegExp(`\\b${flag}\\??: boolean`))
    }
  })
})
