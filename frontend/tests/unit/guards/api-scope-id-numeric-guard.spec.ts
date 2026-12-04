// @vitest-environment node
/**
 * 番人（CMP-261126-1100 AC6）: API のクエリ・ヘッダ・種類が変数のパスへ、スコープ ID を文字列（slug）で送らない。
 *
 * 背景: BE のグローバル String→Long 変換器（ScopeSlugIdConverter）は、slug 解決を
 * 「パターン上で直前がリテラル teams / organizations の @PathVariable」だけに許可する。
 * それ以外（クエリ・ヘッダ・/{scopeType}/{scopeId} のように種類が変数のパス）は数値のみで、非数値は 400。
 * 以前は同名のチームへ誤解決して別組織のデータに届きえた（越境）。FE はこれらの位置へ数値 ID だけを送る。
 * 画面のアドレス欄の slug は不変（/teams/{slug} 形のパスで API を呼ぶのは引き続き可）。
 *
 * 検出する「送り先（sink）」:
 *  - S1 クエリ文字列のテンプレート: `...?scopeId=${x}` / `&scope_id=${x}`（ID 系キー。画面遷移用の非 /api パスは除外）
 *  - S2 クエリ用オブジェクト: buildQuery / URLSearchParams 等の引数、または `query:` / `params:` の値に入る ID 系キー
 *  - S3 URLSearchParams#set / #append の ID 系キー
 *  - S4 ヘッダ `X-Organization-Id`
 *  - S5 種類が変数のパス: `${scope}/${scopeId}`（直前の置換が scope / scopeType 等）の ID
 * 違反の判定: 送る式の型が string を含む（`string` / `string | number` 等）、または型が解決できず式に slug を含む。
 * Number(...) / parseInt(...) で数値化した式は対象外。ただし引数が slug 名の識別子・route.params 由来なら
 * 「数値化したつもりの slug」（非数値は NaN）として違反にする。
 *
 * 判定できない限界（この番人は静的・名前と型だけで見る。以下は素通りする）:
 *  - noLib で型検査するため、Nuxt の自動 import（useRoute 等）や外部型は unresolved（any）になり、
 *    型で string と分からない。未解決の値は式に slug を含むときだけ検出する（slug と名前に出ない string は見逃す）。
 *  - クエリ文字列を組み立てて返すヘルパー（例: buildQuery の戻り値）を別ファイルの関数へ包むと、
 *    その戻り値に入る ID の型は追わない（ヘルパーへ渡す箇所のオブジェクトだけを検査する）。
 *  - Number(x) の x が slug と名前に出ない（例: route.query 由来）場合は数値化済みとみなす。
 *
 * 型は TypeScript の型検査器で判定する（Nuxt の自動 import は解決しないため、未解決は any 扱いで slug 名だけ見る）。
 * 棚卸し（試練時点の違反一覧）は fixtures/api-scope-id-numeric-inventory.json に残す。
 */
import { describe, it, expect } from 'vitest'
import { readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs'
import { join, relative, sep } from 'node:path'
import ts from 'typescript'
import inventory from './fixtures/api-scope-id-numeric-inventory.json'

const APP_DIR = join(__dirname, '..', '..', '..', 'app')
const SCAN_DIRS = [
  'composables',
  'components',
  'pages',
  'stores',
  'utils',
  'layouts',
  'middleware',
  'plugins',
]

const ID_KEY = /^(scopeId|scope_id|organizationId|organization_id|orgId|org_id|teamId|team_id)$/
const QUERY_STRING_KEY =
  /[?&](scopeId|scope_id|organizationId|organization_id|orgId|org_id|teamId|team_id)=$/
const QUERY_CALLEE = /(query|Query|URLSearchParams|qs|Qs|params|Params)/
const SCOPE_KIND_EXPR =
  /^(scope|scopeType|scope_type|scopeKind|scopePath|scopeSegment|scopePrefix)$/
const HEADER_NAME = /^x-organization-id$/i

/**
 * 範囲外（陣立て書「String で受ける scopeId は別行起票」）。BE が scopeId を String で受けて自前で解決するため、
 * グローバル String→Long 変換器（本課題の対象）を通らない。数値化は別行で扱う。
 * ここに足すときは BE 側が String で受けていることを確かめ、理由を書くこと。
 */
const OUT_OF_SCOPE: ReadonlyArray<{ prefix: string; reason: string }> = [
  {
    prefix: 'composables/useFileSharingApi.ts',
    reason: 'SharedFolderController は @RequestParam(scope_id) String で受け自前で解決する（Long ではない）',
  },
  {
    prefix: 'composables/bulletin/',
    reason: 'Bulletin*Controller は @PathVariable String scopeId',
  },
  {
    prefix: 'composables/useTimelineApi.ts',
    reason: 'TimelineFeedController#search/feed は @RequestParam String scopeId',
  },
  {
    prefix: 'composables/useDashboardApi.ts',
    reason: 'DashboardController は @RequestParam String scopeId',
  },
  {
    prefix: 'composables/useBlogApi.ts',
    reason: 'BlogPostController は String で受け引数名で明示解決（越境なし）',
  },
]

/**
 * 既知の違反（台帳で別行管理。最小限）。ここに足すときは台帳 ID と理由を書き、解消したら外す。
 */
const KNOWN_ISSUES: ReadonlyArray<{ file: string; expr: string; reason: string }> = [
  {
    file: 'pages/teams/[slug]/jobs/index.vue',
    expr: 'Number(teamSlug.value)',
    reason: 'CMP-261202-1618: チーム求人一覧が slug のとき NaN を送る。画面テストと合わせて別戦役で直す',
  },
]

export interface Hit {
  file: string
  line: number
  sink: 'query' | 'header' | 'variable-path'
  expr: string
  reason: string
}

function walk(dir: string, out: string[]): void {
  for (const name of readdirSync(dir)) {
    const p = join(dir, name)
    if (statSync(p).isDirectory()) {
      if (name === 'generated' || name === 'node_modules') continue
      walk(p, out)
    } else if (
      /\.(ts|vue)$/.test(name) &&
      !/\.(spec|test)\.ts$/.test(name) &&
      !name.endsWith('.d.ts')
    ) {
      out.push(p)
    }
  }
}

/** .vue は <script> の中身だけを TS として扱う（行番号を保つため、script 外は改行だけ残して空にする）。 */
function toTsSource(path: string, text: string): string {
  if (!path.endsWith('.vue')) return text
  const blank = (s: string) => s.replace(/[^\n]/g, '')
  let out = ''
  let cursor = 0
  const re = /(<script\b[^>]*>)([\s\S]*?)<\/script>/g
  let m: RegExpExecArray | null
  while ((m = re.exec(text)) !== null) {
    out += blank(text.slice(cursor, m.index + m[1]!.length)) + m[2]
    cursor = m.index + m[0].length - '</script>'.length
  }
  return out + blank(text.slice(cursor))
}

function isStringish(t: ts.Type): boolean {
  if (t.flags & (ts.TypeFlags.String | ts.TypeFlags.StringLiteral | ts.TypeFlags.TemplateLiteral))
    return true
  if (t.isUnion()) return t.types.some(isStringish)
  return false
}

function isUnresolved(t: ts.Type): boolean {
  return (t.flags & (ts.TypeFlags.Any | ts.TypeFlags.Unknown)) !== 0
}

/** Number(slug) は非数値で NaN になる。引数が slug 名の識別子や route.params 由来なら「数値化したつもりの slug」として違反扱いにする。 */
const SLUG_LIKE_ARG = /slug|\broute\.params\b|\bparams\.\w+/i

function isSlugNumberCall(expr: ts.Expression): boolean {
  let e: ts.Expression = expr
  while (ts.isParenthesizedExpression(e) || ts.isAsExpression(e) || ts.isNonNullExpression(e)) e = e.expression
  if (!ts.isCallExpression(e)) return false
  if (!/^(Number|parseInt|Number\.parseInt|Number\.parseFloat|parseFloat)$/.test(e.expression.getText())) return false
  const arg = e.arguments[0]
  return !!arg && SLUG_LIKE_ARG.test(arg.getText())
}

function unwrap(expr: ts.Expression): ts.Expression | null {
  let e: ts.Expression = expr
  for (;;) {
    if (ts.isParenthesizedExpression(e) || ts.isAsExpression(e) || ts.isNonNullExpression(e)) {
      e = e.expression
      continue
    }
    if (ts.isCallExpression(e)) {
      const callee = e.expression.getText()
      if (/^(Number|parseInt|Number\.parseInt|Number\.parseFloat|parseFloat)$/.test(callee)) {
        // 引数が slug 由来なら NaN が流れる（数値化済みとみなさず、呼び出し式ごと違反として返す）
        const arg = e.arguments[0]
        return arg && SLUG_LIKE_ARG.test(arg.getText()) ? e : null
      }
      if (/^(String|encodeURIComponent)$/.test(callee) && e.arguments.length > 0) {
        e = e.arguments[0]!
        continue
      }
    }
    return e
  }
}

function propertyKeyText(name: ts.PropertyName): string | null {
  if (ts.isIdentifier(name) || ts.isStringLiteral(name) || ts.isNoSubstitutionTemplateLiteral(name))
    return name.text
  return null
}

/** 与えたソース群（パス → TS ソース）を走査して違反を返す。 */
export function scanSources(sources: Map<string, string>, rootForReport = ''): Hit[] {
  const options: ts.CompilerOptions = {
    noLib: true,
    noResolve: true,
    allowJs: false,
    strict: true,
    target: ts.ScriptTarget.ES2022,
    module: ts.ModuleKind.ESNext,
    types: [],
  }
  const fileNames = [...sources.keys()].map((f) => (f.endsWith('.vue') ? `${f}.ts` : f))
  const lookup = new Map<string, string>()
  for (const [f, src] of sources) lookup.set(f.endsWith('.vue') ? `${f}.ts` : f, src)
  const host = ts.createCompilerHost(options)
  host.getSourceFile = (fileName, languageVersion) => {
    const src = lookup.get(fileName)
    return src === undefined ? undefined : ts.createSourceFile(fileName, src, languageVersion, true)
  }
  host.fileExists = (fileName) => lookup.has(fileName)
  host.readFile = (fileName) => lookup.get(fileName)
  const program = ts.createProgram(fileNames, options, host)
  const checker = program.getTypeChecker()
  const hits: Hit[] = []

  for (const fileName of fileNames) {
    const sf = program.getSourceFile(fileName)
    if (!sf) continue
    const report = (node: ts.Node, sink: Hit['sink'], raw: ts.Expression) => {
      const expr = unwrap(raw)
      if (!expr) return
      const type = checker.getTypeAtLocation(expr)
      const text = expr.getText(sf)
      let reason: string | null = null
      if (ts.isCallExpression(expr) && /^(Number|parseInt|Number\.parseInt|Number\.parseFloat|parseFloat)$/.test(expr.expression.getText(sf)))
        reason = 'Number(slug 由来) は非数値で NaN になる（resolveScopeNumericId で数値 ID へ解決する）'
      else if (isStringish(type)) reason = `string を含む型（${checker.typeToString(type)}）`
      else if (isUnresolved(type) && /slug/i.test(text)) reason = 'slug 由来の値'
      if (!reason) return
      const display = (rootForReport ? relative(rootForReport, fileName) : fileName)
        .replace(/\.vue\.ts$/, '.vue')
        .split(sep)
        .join('/')
      hits.push({
        file: display,
        line: sf.getLineAndCharacterOfPosition(node.getStart(sf)).line + 1,
        sink,
        expr: text,
        reason,
      })
    }

    const visit = (node: ts.Node): void => {
      // S1 / S5: テンプレート文字列
      if (ts.isTemplateExpression(node)) {
        const head = node.head.text
        const isFrontRoute = head.startsWith('/') && !head.startsWith('/api')
        let prevLiteral = head
        node.templateSpans.forEach((span, i) => {
          if (!isFrontRoute && QUERY_STRING_KEY.test(prevLiteral))
            report(span, 'query', span.expression)
          if (i > 0 && prevLiteral === '/') {
            const prevExpr = node.templateSpans[i - 1]!.expression.getText(sf)
            const leaf = prevExpr.split('.').pop() ?? prevExpr
            if (
              SCOPE_KIND_EXPR.test(leaf) &&
              /id$/i.test(span.expression.getText(sf).split('.').pop() ?? '')
            ) {
              report(span, 'variable-path', span.expression)
            }
          }
          prevLiteral = span.literal.text
        })
      }
      // S2: クエリ用オブジェクトの ID 系キー
      if (ts.isObjectLiteralExpression(node)) {
        const parent = node.parent
        let isQueryObject = false
        if (
          parent &&
          ts.isPropertyAssignment(parent) &&
          /^(query|params)$/.test(propertyKeyText(parent.name) ?? '')
        ) {
          isQueryObject = true
        }
        if (parent && (ts.isCallExpression(parent) || ts.isNewExpression(parent))) {
          const callee = parent.expression.getText(sf)
          if (QUERY_CALLEE.test(callee)) isQueryObject = true
        }
        for (const prop of node.properties) {
          if (ts.isPropertyAssignment(prop)) {
            const key = propertyKeyText(prop.name)
            if (key && isQueryObject && ID_KEY.test(key)) report(prop, 'query', prop.initializer)
            // S6: クエリ用オブジェクトでなくても、ID 系キーへ Number(slug 由来) を入れるのは NaN の元（API 引数オブジェクト等）
            else if (key && ID_KEY.test(key) && isSlugNumberCall(prop.initializer))
              report(prop, 'query', prop.initializer)
            // S4: ヘッダ
            if (key && HEADER_NAME.test(key)) report(prop, 'header', prop.initializer)
          } else if (
            ts.isShorthandPropertyAssignment(prop) &&
            isQueryObject &&
            ID_KEY.test(prop.name.text)
          ) {
            report(prop, 'query', prop.name)
          }
        }
      }
      // S3: URLSearchParams#set / #append
      if (ts.isCallExpression(node) && ts.isPropertyAccessExpression(node.expression)) {
        const method = node.expression.name.text
        const [k, v] = node.arguments
        if (
          (method === 'set' || method === 'append') &&
          k &&
          v &&
          ts.isStringLiteral(k) &&
          ID_KEY.test(k.text)
        ) {
          report(node, 'query', v)
        }
        // S4: headers.set('X-Organization-Id', x)
        if (
          (method === 'set' || method === 'append') &&
          k &&
          v &&
          ts.isStringLiteral(k) &&
          HEADER_NAME.test(k.text)
        ) {
          report(node, 'header', v)
        }
      }
      ts.forEachChild(node, visit)
    }
    visit(sf)
  }
  return hits.sort((a, b) => a.file.localeCompare(b.file) || a.line - b.line)
}

function scanApp(): Hit[] {
  const files: string[] = []
  for (const d of SCAN_DIRS) {
    try {
      walk(join(APP_DIR, d), files)
    } catch {
      // 存在しないディレクトリは走査対象外（ディレクトリ構成の差であって違反ではない）
    }
  }
  const sources = new Map<string, string>()
  for (const f of files) sources.set(f, toTsSource(f, readFileSync(f, 'utf8')))
  return scanSources(sources, APP_DIR).filter(
    (h) =>
      !OUT_OF_SCOPE.some((o) => h.file.startsWith(o.prefix)) &&
      !KNOWN_ISSUES.some((k) => k.file === h.file && k.expr === h.expr),
  )
}

function scanSnippet(code: string): Hit[] {
  return scanSources(new Map([['/virtual/snippet.ts', code]]))
}

describe('API スコープ ID 数値化の番人（CMP-261126-1100 AC6）', () => {
  describe('検出器の自己検査（合成コード）', () => {
    it('クエリ文字列に string の scopeId を入れると検出する', () => {
      const hits = scanSnippet(
        'export function f(api: any, scopeType: string, scopeId: string) { return api(`/api/v1/x?scopeType=${scopeType}&scopeId=${scopeId}`) }',
      )
      expect(hits.map((h) => h.sink)).toEqual(['query'])
    })

    it('クエリ文字列でも number の scopeId は検出しない', () => {
      expect(
        scanSnippet(
          'export function f(api: any, scopeId: number) { return api(`/api/v1/x?scope_id=${scopeId}`) }',
        ),
      ).toEqual([])
    })

    it('string | number の ID も違反として検出する', () => {
      const hits = scanSnippet(
        'declare function buildQuery(o: object): string\nexport function f(scopeType: string, scopeId: string | number) { return buildQuery({ scopeType, scopeId }) }',
      )
      expect(hits).toHaveLength(1)
      expect(hits[0]!.expr).toBe('scopeId')
    })

    it('query オプションの organization_id に string を入れると検出する', () => {
      const hits = scanSnippet(
        'export function f(api: any, organizationId: string) { return api("/api/v1/x", { query: { organization_id: organizationId } }) }',
      )
      expect(hits.map((h) => h.sink)).toEqual(['query'])
    })

    it('URLSearchParams#set の teamId に string を入れると検出する', () => {
      const hits = scanSnippet(
        'export function f(q: { set(k: string, v: string): void }, teamId: string) { q.set("teamId", teamId) }',
      )
      expect(hits.map((h) => h.sink)).toEqual(['query'])
    })

    it('X-Organization-Id ヘッダに string を入れると検出し、number なら検出しない', () => {
      expect(
        scanSnippet(
          'export function h(organizationId: string) { return { "X-Organization-Id": organizationId } }',
        ).map((h) => h.sink),
      ).toEqual(['header'])
      expect(
        scanSnippet(
          'export function h(organizationId: number) { return { "X-Organization-Id": String(organizationId) } }',
        ),
      ).toEqual([])
    })

    it('種類が変数のパス `${scope}/${scopeId}` に string の ID を入れると検出する', () => {
      const hits = scanSnippet(
        'export function f(api: any, scope: string, scopeId: string) { return api(`/api/v1/${scope}/${scopeId}/repair-plan/timeline`) }',
      )
      expect(hits.map((h) => h.sink)).toEqual(['variable-path'])
    })

    it('直前がリテラル teams / organizations のパスは slug 可（検出しない）', () => {
      expect(
        scanSnippet(
          'export function f(api: any, teamId: string, orgSlug: string) { api(`/api/v1/teams/${teamId}/x`); return api(`/api/v1/organizations/${orgSlug}/y`) }',
        ),
      ).toEqual([])
    })

    it('型が解決できない値でも slug 由来ならクエリで検出する', () => {
      const hits = scanSnippet(
        'export function f(api: any, route: any) { return api(`/api/v1/x?scope_id=${route.params.slug}`) }',
      )
      expect(hits.map((h) => h.reason)).toEqual(['slug 由来の値'])
    })

    it('Number(...) で数値化した値は対象外', () => {
      expect(
        scanSnippet(
          'export function f(api: any, n: string) { return api(`/api/v1/x?teamId=${Number(n)}`) }',
        ),
      ).toEqual([])
    })

    it('Number(slug) は NaN になるため、引数が slug 名の識別子なら違反として検出する', () => {
      const hits = scanSnippet(
        'export function f(api: any, slug: string) { return api(`/api/v1/x?teamId=${Number(slug)}`) }',
      )
      expect(hits).toHaveLength(1)
      expect(hits[0]!.reason).toContain('NaN')
    })

    it('Number(route.params.x) も違反として検出する', () => {
      const hits = scanSnippet(
        'export function f(api: any, route: any) { return api("/api/v1/x", { query: { scopeId: Number(route.params.id) } }) }',
      )
      expect(hits).toHaveLength(1)
    })

    it('クエリ用でない API 引数オブジェクトの teamId: Number(slug 由来) も検出する', () => {
      const hits = scanSnippet(
        'export function f(api: any, teamSlug: { value: string }) { return api.search({ teamId: Number(teamSlug.value) }) }',
      )
      expect(hits).toHaveLength(1)
      expect(hits[0]!.reason).toContain('NaN')
    })

    it('Number(slug 以外) は従来どおり対象外', () => {
      expect(
        scanSnippet(
          'export function f(api: any, raw: string) { return api(`/api/v1/x?teamId=${Number(raw)}`) }',
        ),
      ).toEqual([])
    })

    it('画面遷移用の非 /api パスのクエリは対象外', () => {
      expect(
        scanSnippet(
          'export function f(teamId: string) { return `/admin/vendors?scope=teams&scopeId=${teamId}` }',
        ),
      ).toEqual([])
    })
  })

  describe('実コードの走査', () => {
    it('棚卸しの主要箇所（陣立て書 AC6 列挙）が試練時点の棚卸し fixture に載っている', () => {
      // fixture は試練時点の違反一覧（記録）。主要箇所を検出器が捉えていたことだけを確かめる。
      const files = new Set((inventory.trialInventory.hits as Hit[]).map((h) => h.file))
      for (const f of [
        'composables/useShiftBudgetApi.ts',
        'composables/useAttendanceStatisticsApi.ts',
        'composables/useReceiptApi.ts',
        'composables/useFileSharingApi.ts',
      ]) {
        expect(files.has(f), f).toBe(true)
      }
    })

    it('クエリ・ヘッダ・種類が変数のパスへスコープ ID を文字列で送る箇所がゼロ', () => {
      const hits = scanApp()
      if (process.env.SCOPE_ID_INVENTORY_WRITE === '1') {
        // 棚卸し fixture の再生成（試練時点の記録用。通常の実行では書き込まない）
        writeFileSync(
          join(__dirname, 'fixtures', 'api-scope-id-numeric-inventory.json'),
          `${JSON.stringify({ ...inventory, count: hits.length, hits }, null, 2)}\n`,
        )
      }
      const lines = hits.map((h) => `${h.file}:${h.line} [${h.sink}] ${h.expr} — ${h.reason}`)
      expect(lines, `違反 ${hits.length} 件`).toEqual([])
    }, 180_000)
  })
})
