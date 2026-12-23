// @vitest-environment node
import { readdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'
import {
  applyHardcodedAllowlist,
  compareCounts,
  countByFile,
  findHardcodedJapanese,
  lowerBaseline,
  serializeBaseline,
  staleWarning,
  type Counts,
  type HardcodedAllowEntry,
  type HardcodedJapanese,
} from './vueHardcodedJapanese'

/**
 * `.vue` の日本語直書きを増やさない番人（CMP-260905-2214）。
 * ファイル別・template/script 別の件数を vue-hardcoded-japanese-baseline.json と比べ、
 * 増えたら赤にする。基準値に無いファイルは0件とみなす。
 * 減ったのに基準値を下げていないとき（と許容リストの未使用行）は、赤にせず警告を出す。
 * 番人を知らない PR が直書きを減らして main に入ると、無関係な PR まで赤になるため（#6186 の実例）。
 * 判定基準と直し方は FRONTEND_CODING_CONVENTION.md §15。
 *
 * 減らしたときの基準値の更新（増えた分は取り込まない）:
 *   cd frontend && HARDCODED_JA_BASELINE_LOWER=1 npx vitest run tests/unit/i18n/vue-no-hardcoded-japanese.spec.ts
 */
const here = dirname(fileURLToPath(import.meta.url))
const app = resolve(here, '../../../app')
const baselinePath = resolve(here, 'vue-hardcoded-japanese-baseline.json')
const allowlistPath = resolve(here, 'vue-hardcoded-japanese-allowlist.json')

function scanApp(): Map<string, HardcodedJapanese[]> {
  const files = readdirSync(app, { recursive: true, encoding: 'utf-8' })
    .map((file) => file.replaceAll('\\', '/'))
    .filter((file) => file.endsWith('.vue'))
  if (files.length === 0) throw new Error('検査対象の .vue が0件')
  return new Map(
    files.map((file) => [
      file,
      findHardcodedJapanese(readFileSync(resolve(app, file), 'utf-8'), file),
    ]),
  )
}

describe('本物の app 配下', () => {
  const allowlist = JSON.parse(readFileSync(allowlistPath, 'utf-8')) as HardcodedAllowEntry[]
  const { remaining, unused } = applyHardcodedAllowlist(scanApp(), allowlist)
  const actual = countByFile(remaining)
  if (process.env.HARDCODED_JA_BASELINE_LOWER === '1') {
    const current = JSON.parse(readFileSync(baselinePath, 'utf-8')) as Counts
    writeFileSync(baselinePath, serializeBaseline(lowerBaseline(actual, current)))
  }
  const baselineText = readFileSync(baselinePath, 'utf-8')
  const baseline = JSON.parse(baselineText) as Counts
  const { increased, decreased } = compareCounts(actual, baseline)

  it('日本語の直書きが基準値より増えていない', () => {
    const details = increased.flatMap((entry) => {
      const file = entry.slice(0, entry.lastIndexOf(' ('))
      const area = entry.includes(' (template): ') ? 'template' : 'script'
      const items = (remaining.get(file) ?? []).filter((item) => item.area === area)
      return [entry, ...items.map((item) => `    app/${file}:${item.line}: ${item.text}`)]
    })
    expect(
      increased,
      `UI の文言はロケールファイルへ置き $t() で参照してください（該当ファイルの全箇所を表示）:\n${details.join('\n')}`,
    ).toEqual([])
  })

  it('下げ忘れと許容リストの未使用行を警告する（失敗にはしない）', () => {
    const warning = staleWarning(decreased, unused, process.env.GITHUB_ACTIONS === 'true')
    if (warning) console.warn(warning)
  })

  it('基準値は1ファイル1行・パス昇順で、0件の行が無い', () => {
    expect(baselineText.replaceAll('\r\n', '\n')).toBe(serializeBaseline(baseline))
    expect(Object.entries(baseline).filter(([, c]) => c.template + c.script === 0)).toEqual([])
  })

  it('許容リストの全行が理由を持つ', () => {
    expect(allowlist.filter((entry) => !entry.reason?.trim())).toEqual([])
  })
})

describe('検出器の自己検査', () => {
  const textsOf = (source: string) =>
    findHardcodedJapanese(source, 'fixture.vue').map((f) => f.text)
  const inTemplate = (body: string) => textsOf(`<template>\n${body}\n</template>`)
  const inScript = (body: string) => textsOf(`<script setup lang="ts">\n${body}\n</script>`)

  it('template の本文・属性・式の中の文字列を1箇所ずつ数える', () => {
    expect(
      inTemplate(
        `<Button label="保存" :title="ok ? '完了' : 'NG'" @click="notify('送信')">閉じる{{ n + '件' }}</Button>`,
      ),
    ).toEqual(['保存', '完了', '送信', '閉じる', '件'])
  })

  it('子孫要素・v-if・v-for・名前付きスロットの中も数える', () => {
    expect(
      inTemplate(
        `<A><template #header="{ x }"><p v-if="x === '承認'">見出し</p></template><li v-for="d in ['月']" :key="d" /></A>`,
      ),
    ).toEqual(['承認', '見出し', '月'])
  })

  it('補間を挟むテンプレートリテラルは全体で1箇所と数える', () => {
    expect(inScript('const s = `全${a}件中${b}件`')).toEqual(['全${}件中${}件'])
  })

  it('script の文字列を数え、行番号は SFC 全体の行で返す', () => {
    const source =
      '<template><p /></template>\n<script setup lang="ts">\nconst a = 1\nconst b = \'下書き\'\n</script>'
    expect(findHardcodedJapanese(source, 'fixture.vue')).toEqual([
      { area: 'script', line: 4, text: '下書き' },
    ])
  })

  it('コメントは数えない', () => {
    expect(inTemplate(`<!-- 注記 -->\n<p>{{ a /* 注記 */ }}</p>`)).toEqual([])
    expect(inScript(`// 注記\n/* 注記 */\nconst a = 'x'`)).toEqual([])
  })

  it('開発者向けログの引数は数えず、トーストと例外は数える', () => {
    expect(inScript(`console.error('失敗')\ncaptureQuiet(e, { context: '取得' })`)).toEqual([])
    expect(inScript(`notifyError('保存に失敗')\nthrow new Error('不正')`)).toEqual([
      '保存に失敗',
      '不正',
    ])
  })

  it('handleApiError は報告用の第2引数だけを除き、画面に出る第3引数は数える', () => {
    expect(inScript(`handleApiError(e, isEdit ? '更新' : '作成', '通信に失敗')`)).toEqual([
      '通信に失敗',
    ])
  })

  it('style・記号だけの文字列・$t のキーは数えない', () => {
    expect(
      textsOf(
        `<template><p>・〜：{{ $t('a.b') }}</p></template>\n<style>p::before { content: '注' }</style>`,
      ),
    ).toEqual([])
  })

  it('解析できない SFC は0件と扱わず例外にする', () => {
    expect(() => findHardcodedJapanese('<template><p></template>', 'broken.vue')).toThrow()
  })
})

describe('基準値の比較と更新の自己検査', () => {
  const base: Counts = { 'a.vue': { template: 2, script: 1 }, 'b.vue': { template: 1, script: 0 } }

  it('増加・減少・新規ファイル・消えたファイルを区別する', () => {
    const actual: Counts = {
      'a.vue': { template: 3, script: 0 },
      'c.vue': { template: 0, script: 1 },
    }
    expect(compareCounts(actual, base)).toEqual({
      increased: ['a.vue (template): 2 → 3', 'c.vue (script): 0 → 1'],
      decreased: ['a.vue (script): 1 → 0', 'b.vue (template): 1 → 0'],
    })
  })

  it('下げ忘れと許容リストの未使用行は警告文になり、どちらも無ければ警告しない', () => {
    const stale = { file: 'a.vue', text: '中文', reason: '自称' }
    expect(staleWarning([], [], false)).toBeNull()
    const text = staleWarning(['a.vue (template): 2 → 1'], [stale], false)
    expect(text).toContain('a.vue (template): 2 → 1')
    expect(text).toContain('HARDCODED_JA_BASELINE_LOWER=1')
    expect(text).toContain('a.vue: 中文')
    expect(staleWarning([], [stale], false)).not.toContain('HARDCODED_JA_BASELINE_LOWER')
  })

  it('GitHub Actions では、改行と % をエスケープした1行の注釈にする', () => {
    const text = staleWarning(['100%.vue (script): 2 → 1'], [], true)
    expect(text).toMatch(/^::warning title=[^:]+::/)
    expect(text).toContain('100%25.vue (script): 2 → 1%0A')
    expect(text).not.toContain('\n')
  })

  it('template から script へ移しただけでも増加として出る', () => {
    expect(compareCounts({ ...base, 'b.vue': { template: 0, script: 1 } }, base).increased).toEqual(
      ['b.vue (script): 0 → 1'],
    )
  })

  it('基準値の更新は下げるだけで、増えた分と新規ファイルを取り込まない', () => {
    const actual: Counts = {
      'a.vue': { template: 5, script: 0 },
      'c.vue': { template: 1, script: 0 },
    }
    expect(lowerBaseline(actual, base)).toEqual({ 'a.vue': { template: 2, script: 0 } })
  })

  it('許容リストはファイルと文字列の両方が一致したものだけを除く', () => {
    const item: HardcodedJapanese = { area: 'script', line: 1, text: '日本語' }
    const entry = { file: 'a.vue', text: '日本語', reason: '自称' }
    const stale = { file: 'a.vue', text: '中文', reason: '自称' }
    const found = new Map([
      ['a.vue', [item, { ...item, text: '設定' }]],
      ['b.vue', [item]],
    ])
    const result = applyHardcodedAllowlist(found, [entry, stale])
    expect(countByFile(result.remaining)).toEqual({
      'a.vue': { template: 0, script: 1 },
      'b.vue': { template: 0, script: 1 },
    })
    expect(result.unused).toEqual([stale])
  })
})
