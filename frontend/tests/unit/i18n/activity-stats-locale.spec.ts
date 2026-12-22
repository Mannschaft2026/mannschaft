import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * 活動統計の文言の置き場所（CMP-261124-0159 PR-A2 / AC-0159-85・89、F06.4 §15.6）。
 *
 * - 統計の文言は common.json の activity.stats.* だけに置く（6 言語とも同じ構成）。
 * - activity.json 直下の stats（旧 snake_case キー）は削除済みで、どの言語にも残っていない。
 * - 画面（ページ・本体）が参照する activity.stats.* のキーが 6 言語すべてで解決できる
 *   （生のキー文字列が画面に出ない）。
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const here = dirname(fileURLToPath(import.meta.url))
const appDir = resolve(here, '../../../app')

type Json = { [k: string]: unknown }
const isObj = (v: unknown): v is Json => !!v && typeof v === 'object' && !Array.isArray(v)
function readJson(lang: string, file: string): Json {
  return JSON.parse(readFileSync(resolve(appDir, 'locales', lang, file), 'utf-8').replace(/^\u{FEFF}/u, '')) as Json
}
function lookup(root: Json, path: string): unknown {
  return path.split('.').reduce<unknown>((node, k) => (isObj(node) ? node[k] : undefined), root)
}

const REQUIRED_KEYS = [
  'title', 'aggregate', 'fetchError', 'dateFrom', 'dateTo',
  'granularity.WEEK', 'granularity.MONTH', 'granularity.QUARTER', 'granularity.YEAR', 'granularityLabel',
  'totalActivities', 'totalParticipations', 'uniqueParticipants', 'averageParticipants',
  'byTemplate', 'byPeriod', 'noTemplate', 'topParticipants', 'withdrawnUser',
  'topParticipantsVisibleToMembers', 'membersOnly', 'invalidRange', 'rangeTooLong', 'exportCsv',
  'participationCount', 'settingsSaved', 'settingsSaveError', 'settingsLoadError', 'exportError',
]

const SOURCES = [
  'components/activity/ActivityStatsPanel.vue',
  'pages/teams/[slug]/activity-stats.vue',
]

function usedKeys(): string[] {
  const keys = new Set<string>()
  for (const src of SOURCES) {
    const text = readFileSync(resolve(appDir, src), 'utf-8')
    for (const m of text.matchAll(/['"`](activity\.stats\.[A-Za-z0-9_.]+)['"`]/g)) keys.add(m[1]!)
  }
  return [...keys]
}

describe.each(LANGS)('活動統計の文言（%s）', (lang) => {
  const common = readJson(lang, 'common.json')

  it('common.json の activity.stats に必要なキーがすべてある（空文字なし）', () => {
    for (const key of REQUIRED_KEYS) {
      const v = lookup(common, `activity.stats.${key}`)
      expect(typeof v, `activity.stats.${key}`).toBe('string')
      expect((v as string).trim().length, `activity.stats.${key}`).toBeGreaterThan(0)
    }
  })

  it('activity.json に旧 stats が残っていない', () => {
    const activity = readJson(lang, 'activity.json').activity as Json
    expect(isObj(activity)).toBe(true)
    expect(activity.stats).toBeUndefined()
  })

  it('画面が参照する activity.stats.* がすべて解決できる（生キー表示にならない）', () => {
    const keys = usedKeys()
    expect(keys.length).toBeGreaterThan(10)
    for (const key of keys) {
      expect(typeof lookup(common, key), key).toBe('string')
    }
  })
})

describe('画面のソース', () => {
  it.each(SOURCES)('%s は activity. 接頭辞の無い stats.* キーや旧 snake_case キーを参照しない', (src) => {
    const text = readFileSync(resolve(appDir, src), 'utf-8')
    expect(text).not.toMatch(/\bt\(\s*['"`]stats\./)
    expect(text).not.toMatch(/activity\.stats\.(period_start|period_end|total_activities|total_participants|avg_participants|monthly_chart_title|table_month|table_count|fetch_error)/)
  })

  it.each(SOURCES)('%s は toISOString を使わない（日付が 1 日ずれる）', (src) => {
    expect(readFileSync(resolve(appDir, src), 'utf-8')).not.toContain('toISOString')
  })

  it('ページ見出しを直書きしない', () => {
    const text = readFileSync(resolve(appDir, 'pages/teams/[slug]/activity-stats.vue'), 'utf-8')
    expect(text).not.toContain('>活動統計<')
  })
})
