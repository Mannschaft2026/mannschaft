// FE 型検査分割の番人（CMP-261224-2242）。
//
// run.mjs が生成した実物の分割 tsconfig を読み、@vue/language-core の解決（.vue を含む）で
// 次を確かめる。どれか1つでも崩れたら失敗にする。
// - 分割の和集合 = frontend/tsconfig.json の対象（漏れ・余分なし。親が除外したものを拾っていない）
// - テストはちょうど1つの、種別の合う分割に居る（unit-* / e2e）
// - テスト以外の .ts/.vue はちょうど1つの app 分割に居る（重複は .d.ts と .nuxt の生成物だけ）
// - .d.ts と .nuxt の生成物は全分割に居る
// - 基準の件数が下限以上で、代表ファイルが想定の分割に居る
// - .d.ts 以外に declare module / declare global が無い（分割すると他の分割から見えなくなるため）
// - 分割一覧（shards.mjs）と生成された構成の一覧が一致する
import { createRequire } from 'node:module'
import { existsSync, readFileSync } from 'node:fs'
import { dirname, join, relative, sep } from 'node:path'
import { classify, listShards, normalizePath, DEFAULT_COUNTS } from './shards.mjs'

/** 基準（frontend/tsconfig.json の対象）の件数下限。2026-12 時点の実数の約8割。 */
export const DEFAULT_MIN_COUNTS = Object.freeze({ total: 3900, vue: 1300, unit: 1200, e2e: 550 })

/** 代表ファイル。基準に居て、想定の種別の分割に居ること。 */
export const DEFAULT_REPRESENTATIVES = Object.freeze({
  app: 'app/app.vue',
  setup: 'tests/setup.ts',
  e2e: 'tests/e2e/fixtures/auth.ts',
  colocatedSpec: 'app/components/BaseSidebar.spec.ts',
})

const REPRESENTATIVE_KIND = { app: 'app', setup: 'unit', e2e: 'e2e', colocatedSpec: 'unit' }

/** vue-tsc が使うのと同じ typescript と @vue/language-core を読み込む。 */
export function loadToolchain(frontendRoot) {
  const fromRoot = createRequire(join(frontendRoot, 'package.json'))
  const vueTscPkg = fromRoot.resolve('vue-tsc/package.json')
  const fromVueTsc = createRequire(vueTscPkg)
  const ts = fromVueTsc('typescript')
  const core = fromVueTsc('@vue/language-core')
  return { ts, core }
}

function toRel(root, abs) {
  return normalizePath(relative(root, abs).split(sep).join('/'))
}

function formatDiagnostic(ts, d) {
  return ts.flattenDiagnosticMessageText(d.messageText, '\n')
}

/**
 * tsconfig の対象ファイル（ルート集合）を、vue-tsc と同じく @vue/language-core の
 * 拡張子解決で列挙する。返す経路は root 相対・/ 区切り。
 */
export function listConfigFiles(configPath, { root, toolchain }) {
  const { ts, core } = toolchain
  const posixConfig = configPath.split(sep).join('/')
  const { vueOptions } = core.createParsedCommandLine(ts, ts.sys, posixConfig)
  const extensions = core.getAllExtensions(vueOptions)
  const vueEnabled = extensions.includes('.vue')
  const extra = extensions.map((ext) => ({
    extension: ext.slice(1),
    isMixedContent: true,
    scriptKind: ts.ScriptKind.Deferred,
  }))
  const host = {
    ...ts.sys,
    onUnRecoverableConfigFileDiagnostic(d) {
      throw new Error(`${configPath}: ${formatDiagnostic(ts, d)}`)
    },
  }
  const parsed = ts.getParsedCommandLineOfConfigFile(
    posixConfig,
    {},
    host,
    undefined,
    undefined,
    extra,
  )
  if (!parsed) throw new Error(`${configPath} を解釈できない`)
  if (parsed.errors.length) {
    throw new Error(
      `${configPath}: ${parsed.errors.map((d) => formatDiagnostic(ts, d)).join(' / ')}`,
    )
  }
  const files = [...new Set(parsed.fileNames.map((f) => toRel(root, f)))].sort()
  const specs = parsed.options.configFile?.configFileSpecs
  return {
    files,
    vueEnabled,
    extensions,
    excludeSpecs: specs?.validatedExcludeSpecs ?? [],
    configDir: dirname(posixConfig),
  }
}

/** 親の exclude に当たるか（「exclude の書き忘れ」の判定用）。 */
function makeExcludeMatcher(ts, root, excludeSpecs, configDir) {
  if (!excludeSpecs.length || typeof ts.getRegularExpressionForWildcard !== 'function')
    return () => false
  const pattern = ts.getRegularExpressionForWildcard(excludeSpecs, configDir, 'exclude')
  if (!pattern) return () => false
  const re = new RegExp(pattern, ts.sys.useCaseSensitiveFileNames ? '' : 'i')
  return (rel) => re.test(join(root, rel).split(sep).join('/'))
}

const DECLARE_RE = /^[ \t]*(?:export[ \t]+)?declare[ \t]+(?:module|global)\b/m

/** .d.ts 以外で declare module / declare global を持つファイル。行頭のものだけ（コメント内は対象外）。 */
export function findDeclareOutsideDts(root, files) {
  const found = []
  for (const f of files) {
    if (classify(f) === 'shared') continue
    if (!/\.(vue|[cm]?[jt]sx?)$/.test(f)) continue
    const abs = join(root, f)
    if (!existsSync(abs)) continue
    if (DECLARE_RE.test(readFileSync(abs, 'utf8'))) found.push(f)
  }
  return found
}

/**
 * 番人本体。errors が空なら合格。
 * @param {object} p
 * @param {string} p.root frontend の絶対パス
 * @param {string} p.baseConfig frontend/tsconfig.json の絶対パス
 * @param {Record<string,string>} p.shardConfigs 分割名 → 生成された tsconfig の絶対パス
 */
export function runGuard({
  root,
  baseConfig,
  shardConfigs,
  toolchain,
  counts = DEFAULT_COUNTS,
  minCounts = DEFAULT_MIN_COUNTS,
  representatives = DEFAULT_REPRESENTATIVES,
}) {
  const grouped = new Map()
  const add = (kind, message, files = []) => {
    const key = `${kind}\u0000${message}`
    const cur = grouped.get(key) ?? { kind, message, files: [] }
    for (const f of files) if (!cur.files.includes(f)) cur.files.push(f)
    grouped.set(key, cur)
  }

  const base = listConfigFiles(baseConfig, { root, toolchain })
  if (!base.vueEnabled) {
    add(
      'vue-missing',
      `基準 ${baseConfig} の解決に .vue が無い（拡張子: ${base.extensions.join(', ')}）`,
    )
  }
  const baseSet = new Set(base.files)
  const isExcludedByBase = makeExcludeMatcher(toolchain.ts, root, base.excludeSpecs, base.configDir)

  // 分割一覧と構成の一覧
  const expectedNames = listShards(counts)
  const actualNames = Object.keys(shardConfigs)
  const missingNames = expectedNames.filter((n) => !actualNames.includes(n))
  const extraNames = actualNames.filter((n) => !expectedNames.includes(n))
  if (missingNames.length || extraNames.length) {
    add(
      'shard-set-mismatch',
      `分割一覧 [${expectedNames.join(', ')}] と生成された構成 [${actualNames.join(', ')}] が一致しない`,
    )
  }

  // 各分割の対象
  const owners = new Map()
  const shardNames = []
  for (const name of actualNames) {
    const cfg = shardConfigs[name]
    if (!existsSync(cfg)) {
      add('config-missing', `分割 ${name} の構成 ${cfg} が無い（run.mjs で生成する）`, [name])
      continue
    }
    const parsed = listConfigFiles(cfg, { root, toolchain })
    if (!parsed.vueEnabled) add('vue-missing', `分割 ${name} の解決に .vue が無い`, [name])
    shardNames.push(name)
    for (const f of parsed.files) {
      const list = owners.get(f) ?? []
      list.push(name)
      owners.set(f, list)
    }
  }

  // 余分（基準に無い）
  for (const f of owners.keys()) {
    if (baseSet.has(f)) continue
    if (isExcludedByBase(f))
      add('excluded', '親の tsconfig が除外したファイルを分割が拾っている（exclude の書き忘れ）', [
        f,
      ])
    else add('extra', '基準（frontend/tsconfig.json）に無いファイルが分割に入っている', [f])
  }

  // 基準の各ファイルの所属
  const stats = { total: base.files.length, vue: 0, unit: 0, e2e: 0, app: 0, shared: 0 }
  for (const f of base.files) {
    const kind = classify(f)
    stats[kind]++
    if (f.endsWith('.vue')) stats.vue++
    const own = owners.get(f) ?? []
    if (kind === 'shared') {
      const lacking = shardNames.filter((n) => !own.includes(n))
      if (lacking.length)
        add('shared-missing', `型環境（.d.ts / .nuxt）が全分割に入っていない`, [f])
      continue
    }
    if (own.length === 0) {
      add('leak', 'どの分割にも入っていない（検査から漏れる）', [f])
      continue
    }
    if (kind === 'unit' || kind === 'e2e') {
      if (own.length > 1) add('test-multi', 'テストが複数の分割に入っている', [f])
      else if (!(kind === 'e2e' ? own[0] === 'e2e' : own[0].startsWith('unit-'))) {
        add('test-wrong-kind', `${kind} のテストが種別の違う分割に入っている`, [f])
      }
      continue
    }
    if (own.length > 1)
      add(
        'duplicate',
        'テスト以外のファイルが複数の分割に入っている（重複は .d.ts と .nuxt だけ許す）',
        [f],
      )
    else if (!own[0].startsWith('app-'))
      add('app-misplaced', 'テスト以外のファイルが app 分割に入っていない', [f])
  }

  // 件数下限
  for (const [key, min] of Object.entries(minCounts)) {
    if ((stats[key] ?? 0) < min) {
      add(
        'min-count',
        `基準の ${key} が ${stats[key] ?? 0} 件で下限 ${min} を割っている（対象の取り違えの疑い）`,
      )
    }
  }

  // 代表ファイル
  for (const [role, file] of Object.entries(representatives)) {
    const want = REPRESENTATIVE_KIND[role]
    if (!baseSet.has(file)) {
      add('representative', `代表ファイル（${role}）${file} が基準に無い`, [file])
      continue
    }
    const own = owners.get(file) ?? []
    const okShard =
      own.length === 1 && (want === 'e2e' ? own[0] === 'e2e' : own[0].startsWith(`${want}-`))
    if (!okShard || (role === 'colocatedSpec' && !file.startsWith('app/'))) {
      add(
        'representative',
        `代表ファイル（${role}）${file} が ${want} の分割に居ない（所属: ${own.join(', ') || 'なし'}）`,
        [file],
      )
    }
  }

  // .d.ts 以外の declare module / declare global
  const declares = findDeclareOutsideDts(root, base.files)
  if (declares.length) {
    add(
      'declare-outside-dts',
      '.d.ts 以外に declare module / declare global がある。分割すると他の分割から見えなくなるため .d.ts へ移す',
      declares,
    )
  }

  return { errors: [...grouped.values()], stats, shards: shardNames }
}

/** 番人の結果を人が読める形で出す。 */
export function formatGuardErrors(errors, limit = 20) {
  const lines = []
  for (const e of errors) {
    lines.push(
      `::error::番人[${e.kind}] ${e.message}${e.files.length ? `（${e.files.length}件）` : ''}`,
    )
    for (const f of e.files.slice(0, limit)) lines.push(`  - ${f}`)
    if (e.files.length > limit) lines.push(`  …ほか ${e.files.length - limit} 件`)
  }
  return lines.join('\n')
}
