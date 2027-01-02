import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

/**
 * CMP-261216-1827 PR-2（FE）AC-24: 大会の公開ページの文言は 6 言語すべてにキーがある（確かめ方は vitest）。
 *
 * - 新しい画面・部品が参照するキーを実ファイルから拾い、6 言語の tournament.json / public.json / match.json に
 *   空でない文字列として在ることを確かめる（拾い漏れを防ぐため、キーの一覧は手で並べず `t('…')` から集める）。
 * - プレースホルダ（{name} 等）の集合は ja と同じ。
 * - 日本語の直書きは番人 vue-no-hardcoded-japanese.spec.ts、ja 以外の日本語の残りは locale-no-japanese-residue.spec.ts が見る。
 */
const LOCALES = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const APP = resolve(__dirname, '../../../app')

const SOURCES = [
  'pages/public/organizations/[slug]/tournaments/index.vue',
  'pages/public/organizations/[slug]/tournaments/[tId].vue',
  'pages/public/organizations/[slug]/index.vue',
  'components/tournament/TournamentStandingsTable.vue',
  'components/tournament/TournamentMatrixTable.vue',
  'components/tournament/TournamentMatchdayResults.vue',
  'components/tournament/TournamentBracket.vue',
  'components/tournament/TournamentScrollArea.vue',
]

/** `t('a.b.c'` / `$t("a.b.c"` の静的キーを集める（動的キーはテンプレート部の接頭辞で別に確かめる）。 */
function collectKeys(): string[] {
  const keys = new Set<string>()
  for (const rel of SOURCES) {
    const src = readFileSync(resolve(APP, rel), 'utf8')
    for (const m of src.matchAll(/\$?t\(\s*['"]([a-zA-Z0-9_.]+)['"]/g)) keys.add(m[1]!)
  }
  return [...keys].filter(k => /^(tournament|public|match|loadErrorState)\./.test(k)).sort()
}

const FILE_OF: Record<string, string> = { tournament: 'tournament.json', public: 'public.json', match: 'match.json', loadErrorState: 'common.json' }

function lookup(locale: string, key: string): unknown {
  const ns = key.split('.')[0]!
  const json = JSON.parse(readFileSync(resolve(APP, 'locales', locale, FILE_OF[ns]!), 'utf8')) as Record<string, unknown>
  return key.split('.').reduce<unknown>((o, k) => (o && typeof o === 'object' ? (o as Record<string, unknown>)[k] : undefined), json)
}

function placeholders(v: string): string[] {
  return [...v.matchAll(/\{(\w+)\}/g)].map(m => m[1]!).sort()
}

describe('AC-24 大会の公開ページの文言（vitest）', () => {
  const keys = collectKeys()

  it('AC-24 新しい画面・部品は文言をロケールのキーで引く（公開ページ用のキーがある）', () => {
    expect(keys).toContain('public.tabs.tournaments')
    expect(keys.some(k => k.startsWith('tournament.publicPage.'))).toBe(true)
  })

  it.each(LOCALES)('AC-24 %s に全キーが空でない文字列で在り、プレースホルダは ja と同じ', (locale) => {
    const missing: string[] = []
    const mismatched: string[] = []
    for (const key of keys) {
      const v = lookup(locale, key)
      if (typeof v !== 'string' || v.trim() === '') {
        missing.push(key)
        continue
      }
      const ja = lookup('ja', key)
      if (typeof ja === 'string' && placeholders(ja).join(',') !== placeholders(v).join(',')) mismatched.push(key)
    }
    expect(missing).toEqual([])
    expect(mismatched).toEqual([])
  })

  it.each(LOCALES)('AC-24 %s に状態・形式・試合状態の表示名がある（動的キー）', (locale) => {
    for (const s of ['DRAFT', 'OPEN', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED', 'ARCHIVED']) {
      expect(typeof lookup(locale, `tournament.status.${s}`), s).toBe('string')
    }
    for (const f of ['LEAGUE', 'KNOCKOUT', 'GROUP_KNOCKOUT']) {
      expect(typeof lookup(locale, `tournament.formats.${f}`), f).toBe('string')
    }
    for (const s of ['SCHEDULED', 'IN_PROGRESS', 'COMPLETED', 'POSTPONED', 'CANCELLED']) {
      expect(typeof lookup(locale, `match.fixtures.status.${s}`), s).toBe('string')
    }
    // 順位表の略記・正式名・直近フォームの文字の凡例（アリシゼーションで足した動的キー）
    for (const c of ['played', 'winDrawLoss', 'goalDiff', 'setsWonLost', 'points', 'form']) {
      for (const kind of ['short', 'full']) {
        const v = lookup(locale, `tournament.standings.${kind}.${c}`)
        expect(typeof v === 'string' && v.trim() !== '', `${kind}.${c}`).toBe(true)
      }
    }
    for (const c of ['W', 'D', 'L']) {
      const v = lookup(locale, `tournament.standings.formLetter.${c}`)
      expect(typeof v === 'string' && v.trim() !== '', `formLetter.${c}`).toBe(true)
    }
  })
})
