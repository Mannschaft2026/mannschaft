import { NodeTypes, parse as parseTemplate, type TemplateChildNode } from '@vue/compiler-dom'
import { parse as parseSfc } from '@vue/compiler-sfc'
import ts from 'typescript'
import { hasKanaOrKanji } from './localeResidue'

/**
 * `.vue` の日本語直書きの検出器（CMP-260905-2214）。
 * 判定基準の正本は FRONTEND_CODING_CONVENTION.md §15「日本語の直書きを増やさない番人」。
 */
export type Area = 'template' | 'script'

export interface HardcodedJapanese {
  area: Area
  line: number
  text: string
}

export type AreaCounts = Record<Area, number>
export type Counts = Record<string, AreaCounts>

export interface HardcodedAllowEntry {
  file: string
  text: string
  reason: string
}

/** 引数が開発者向けログにしか出ない呼び出し。利用者の画面には出ないため数えない。 */
const DEV_LOG_CALLEE = /^(?:console\.\w+|captureQuiet)$/
/** 第2引数 context はエラー報告用で画面に出ない（useErrorHandler.ts）。第3引数の文言は画面に出る。 */
const API_ERROR_CALLEE = 'handleApiError'

/** 日本語を含む文字列リテラルとテンプレートリテラルを、1リテラル＝1箇所として集める。 */
function scanExpression(source: string, area: Area, startLine: number): HardcodedJapanese[] {
  const parsed = ts.createSourceFile('scan.ts', source, ts.ScriptTarget.Latest, true)
  const found: HardcodedJapanese[] = []
  function literalText(node: ts.Node): string | null {
    if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) return node.text
    if (ts.isTemplateExpression(node)) {
      return [node.head.text, ...node.templateSpans.map((span) => span.literal.text)].join('${}')
    }
    return null
  }
  function visit(node: ts.Node): void {
    if (ts.isCallExpression(node)) {
      const callee = node.expression.getText(parsed)
      if (DEV_LOG_CALLEE.test(callee)) return
      if (callee === API_ERROR_CALLEE) {
        node.arguments.filter((_, index) => index !== 1).forEach(visit)
        return
      }
    }
    const text = literalText(node)
    if (text !== null && hasKanaOrKanji(text)) {
      const line = parsed.getLineAndCharacterOfPosition(node.getStart(parsed)).line
      found.push({ area, line: startLine + line, text })
    }
    ts.forEachChild(node, visit)
  }
  visit(parsed)
  return found
}

export function findHardcodedJapanese(source: string, filename: string): HardcodedJapanese[] {
  const { descriptor, errors } = parseSfc(source, { filename })
  if (errors.length) throw new Error(`${filename}: SFC解析失敗: ${errors.join(', ')}`)
  const found: HardcodedJapanese[] = []

  if (descriptor.template) {
    const base = descriptor.template.loc.start.line - 1
    const visit = (node: TemplateChildNode): void => {
      if (node.type === NodeTypes.TEXT && hasKanaOrKanji(node.content)) {
        found.push({
          area: 'template',
          line: base + node.loc.start.line,
          text: node.content.trim(),
        })
      }
      if (node.type === NodeTypes.INTERPOLATION) {
        const { source: expression, start } = node.content.loc
        found.push(...scanExpression(expression, 'template', base + start.line))
      }
      if (node.type !== NodeTypes.ELEMENT) return
      for (const prop of node.props) {
        if (prop.type === NodeTypes.ATTRIBUTE) {
          if (prop.value && hasKanaOrKanji(prop.value.content)) {
            found.push({
              area: 'template',
              line: base + prop.loc.start.line,
              text: prop.value.content,
            })
          }
        } else if (prop.exp) {
          found.push(
            ...scanExpression(prop.exp.loc.source, 'template', base + prop.exp.loc.start.line),
          )
        }
      }
      node.children.forEach(visit)
    }
    parseTemplate(descriptor.template.content).children.forEach(visit)
  }

  for (const script of [descriptor.script, descriptor.scriptSetup]) {
    if (script) found.push(...scanExpression(script.content, 'script', script.loc.start.line))
  }
  return found
}

/** 許容リストと「ファイル＋文字列の完全一致」で当たるものを除く。使われなかった行も返す。 */
export function applyHardcodedAllowlist(
  found: Map<string, HardcodedJapanese[]>,
  allowlist: HardcodedAllowEntry[],
): { remaining: Map<string, HardcodedJapanese[]>; unused: HardcodedAllowEntry[] } {
  const remaining = new Map<string, HardcodedJapanese[]>()
  const used = new Set<HardcodedAllowEntry>()
  for (const [file, items] of found) {
    const rest = items.filter((item) => {
      const entry = allowlist.find((e) => e.file === file && e.text === item.text)
      if (entry) used.add(entry)
      return !entry
    })
    if (rest.length > 0) remaining.set(file, rest)
  }
  return { remaining, unused: allowlist.filter((entry) => !used.has(entry)) }
}

export function countByFile(found: Map<string, HardcodedJapanese[]>): Counts {
  const counts: Counts = {}
  for (const [file, items] of found) {
    counts[file] = {
      template: items.filter((item) => item.area === 'template').length,
      script: items.filter((item) => item.area === 'script').length,
    }
  }
  return counts
}

const NONE: AreaCounts = { template: 0, script: 0 }

/** 基準値との差。increased は直書きの追加（失敗）、decreased は基準値の下げ忘れ（警告）。 */
export function compareCounts(
  actual: Counts,
  baseline: Counts,
): { increased: string[]; decreased: string[] } {
  const increased: string[] = []
  const decreased: string[] = []
  for (const file of [...new Set([...Object.keys(actual), ...Object.keys(baseline)])].sort()) {
    for (const area of ['template', 'script'] as const) {
      const now = (actual[file] ?? NONE)[area]
      const base = (baseline[file] ?? NONE)[area]
      if (now > base) increased.push(`${file} (${area}): ${base} → ${now}`)
      if (now < base) decreased.push(`${file} (${area}): ${base} → ${now}`)
    }
  }
  return { increased, decreased }
}

/** 基準値を実測へ下げる。増えた分は取り込まないので、再生成しても直書きの追加は赤のまま残る。 */
export function lowerBaseline(actual: Counts, baseline: Counts): Counts {
  const lowered: Counts = {}
  for (const [file, base] of Object.entries(baseline)) {
    const now = actual[file] ?? NONE
    const template = Math.min(now.template, base.template)
    const script = Math.min(now.script, base.script)
    if (template + script > 0) lowered[file] = { template, script }
  }
  return lowered
}

/** 1ファイル1行・パス昇順で書き出す（並行 PR の競合を減らすため）。 */
export function serializeBaseline(counts: Counts): string {
  const lines = Object.keys(counts)
    .sort()
    .map((file) => {
      const { template, script } = counts[file] ?? NONE
      return `  ${JSON.stringify(file)}: { "template": ${template}, "script": ${script} }`
    })
  return lines.length > 0 ? `{\n${lines.join(',\n')}\n}\n` : '{}\n'
}

export const LOWER_COMMAND =
  'cd frontend && HARDCODED_JA_BASELINE_LOWER=1 npx vitest run tests/unit/i18n/vue-no-hardcoded-japanese.spec.ts'

/**
 * 基準値の下げ忘れと許容リストの未使用行を知らせる警告文。無ければ null。
 * annotate が true のときは GitHub Actions の注釈（1行）にし、PR と実行結果の画面に出るようにする。
 */
export function staleWarning(
  decreased: string[],
  unused: HardcodedAllowEntry[],
  annotate: boolean,
): string | null {
  if (decreased.length + unused.length === 0) return null
  const lines: string[] = []
  if (decreased.length > 0) {
    lines.push(
      '直書きが減っています。基準値を下げてください（失敗にはしません）:',
      ...decreased.map((d) => `  ${d}`),
      `  ${LOWER_COMMAND}`,
    )
  }
  if (unused.length > 0) {
    lines.push(
      '許容リストに使われていない行があります。消してください（失敗にはしません）:',
      ...unused.map((u) => `  ${u.file}: ${u.text}`),
    )
  }
  if (!annotate) return lines.join('\n')
  const body = lines
    .join('\n')
    .replaceAll('%', '%25')
    .replaceAll('\r', '%0D')
    .replaceAll('\n', '%0A')
  return `::warning title=日本語直書きの番人::${body}`
}
