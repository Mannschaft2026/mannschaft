import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * シフト管理画面の日本語直書き禁止番人（CMP-260908-2118）。
 *
 * ページ本体と、そこから直接描画する子コンポーネントに UI 文字列の日本語リテラルを直書きすると、
 * 全言語で日本語が表示される。コメント行を除き、かな・カナ・漢字を含む行を検出する。
 * 開発者向けログ（console.error / captureQuiet の context）は UI 文字列ではないため対象外とする。
 * あわせて新設キーが 6 言語すべてに存在し、ja 以外にかなが残らないことを保証する。
 */
const here = dirname(fileURLToPath(import.meta.url))
const app = resolve(here, '../../../app')
const JA = /[぀-ヿ一-鿿]/
const KANA = /[぀-ヿ]/
const COMMENT = /^\s*(\/\/|\*|\/\*|<!--)/
const DEV_LOG = /console\.(error|warn|log)\(|captureQuiet\(/

const TARGETS = [
  'pages/teams/[slug]/shifts.vue',
  'components/shift/ShiftPositionManager.vue',
  'components/shift/ShiftScheduleList.vue',
  'components/shift/ShiftAutoAssignRunHistory.vue',
  'components/shift/ShiftAutoAssignModal.vue',
]

describe('シフト管理画面 日本語直書き番人', () => {
  for (const rel of TARGETS) {
    it(`${rel} に日本語の直書きが無い`, () => {
      const hits = readFileSync(resolve(app, rel), 'utf-8')
        .replace(/<!--[\s\S]*?-->/g, (m) => m.replace(/[^\n]/g, ' ')) // 複数行 HTML コメントは行数を保って空白化
        .replace(/\/\*[\s\S]*?\*\//g, (m) => m.replace(/[^\n]/g, ' '))
        .split(/\r?\n/)
        .map((l, i) => ({ l, n: i + 1 }))
        .filter(({ l }) => JA.test(l) && !COMMENT.test(l) && !DEV_LOG.test(l))
        .map(({ l, n }) => `${rel}:${n}: ${l.trim()}`)
      expect(hits).toEqual([])
    })
  }
})

describe('シフト管理画面 新設ロケールキー', () => {
  const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
  const GROUPS = ['page', 'positionManager', 'scheduleList', 'runHistory', 'autoAssign'] as const
  const load = (lang: string) =>
    JSON.parse(readFileSync(resolve(app, 'locales', lang, 'shift.json'), 'utf-8')).shift as Record<string, Record<string, string>>
  // グループ欠落は黙って空扱いにせず、明示的に失敗させる（番人の検出力を保つ）
  const groupOf = (s: Record<string, Record<string, string>>, g: string): Record<string, string> => {
    const group = s[g]
    if (group === undefined) throw new Error(`shift.${g} グループが存在しません`)
    return group
  }
  const keysOf = (lang: string) =>
    GROUPS.flatMap((g) => Object.keys(load(lang)[g] ?? {}).map((k) => `${g}.${k}`)).sort()

  for (const lang of LANGS) {
    it(`${lang}: 6 言語で同じキー集合を持つ`, () => {
      expect(keysOf(lang)).toEqual(keysOf('ja'))
    })
  }

  for (const lang of LANGS.filter((l) => l !== 'ja')) {
    it(`${lang}: 新設グループにかなが残っていない`, () => {
      const s = load(lang)
      const page = groupOf(s, 'page')
      const pageKeys = ['createDialogTitle', 'createSuccess', 'createFailed', 'titlePlaceholder', 'tabSchedules', 'tabSwaps', 'tabPositions']
      const missing = pageKeys.filter((k) => page[k] === undefined).map((k) => `page.${k}`)
      expect(missing).toEqual([])
      const hits = ['positionManager', 'scheduleList', 'runHistory']
        .flatMap((g) => Object.entries(groupOf(s, g)).map(([k, v]) => [`${g}.${k}`, v] as const))
        .concat(pageKeys.map((k) => [`page.${k}`, page[k] ?? ''] as const))
        .filter(([, v]) => KANA.test(v))
      expect(hits).toEqual([])
    })
  }
})
