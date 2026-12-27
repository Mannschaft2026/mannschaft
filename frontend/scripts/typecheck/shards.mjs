// FE 型検査の分割定義と振り分け（CMP-261224-2242）。
//
// 全体を1つの vue-tsc で検査すると 8192MB の old space 上限に届くため、検査対象を
// app-1..M（テスト以外）/ unit-1..N（tests/**（e2e を除く）と app/**/*.spec.ts 等）/ e2e
// に分け、別プロセスで検査する。.d.ts と .nuxt の生成物は型環境なので全分割に入れる。
//
// このファイルは依存パッケージなしで動く（CI の list ジョブは npm ci をしない）。
//
// CLI:
//   node scripts/typecheck/shards.mjs list [--json]
//   node scripts/typecheck/shards.mjs verify-results <dir> --expect-json '<分割名の JSON 配列>'
import { createHash } from 'node:crypto'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'

/** 既定の分割数。app が上限の7割を超えたら app を増やす。 */
export const DEFAULT_COUNTS = Object.freeze({ app: 1, unit: 3 })

const COUNT_ENV = { app: 'TYPECHECK_APP_SHARDS', unit: 'TYPECHECK_UNIT_SHARDS' }

/** 分割数を決める。環境変数での上書きは手元検証用（CI では設定しない）。 */
export function resolveCounts(env = process.env) {
  const counts = { ...DEFAULT_COUNTS }
  for (const [kind, name] of Object.entries(COUNT_ENV)) {
    const raw = env[name]
    if (raw === undefined || raw === '') continue
    if (!/^[1-9]\d*$/.test(raw))
      throw new Error(`${name} は1以上の整数で指定する（指定値: ${raw}）`)
    counts[kind] = Number(raw)
  }
  return counts
}

/** frontend 相対・/ 区切り・大小文字そのまま・NFC。 */
export function normalizePath(p) {
  let s = String(p).replaceAll('\\', '/').normalize('NFC')
  while (s.startsWith('./')) s = s.slice(2)
  return s
}

const TEST_FILE_RE = /\.(spec|test)\.[cm]?[jt]sx?$/

/**
 * 経路の種別。
 * - shared: .d.ts と .nuxt/ 配下（全分割に入れる型環境）
 * - e2e: tests/e2e/ 配下
 * - unit: それ以外の tests/ 配下と、app/ 配下の同居テスト（*.spec.ts / *.test.ts）
 * - app: それ以外（app/・server/・scripts/・設定ファイルなど）
 */
export function classify(path) {
  const p = normalizePath(path)
  if (
    p.endsWith('.d.ts') ||
    p.endsWith('.d.mts') ||
    p.endsWith('.d.cts') ||
    p.startsWith('.nuxt/')
  ) {
    return 'shared'
  }
  if (p.startsWith('tests/e2e/')) return 'e2e'
  if (p.startsWith('tests/')) return 'unit'
  if (p.startsWith('app/') && TEST_FILE_RE.test(p)) return 'unit'
  return 'app'
}

/** 経路の sha1（160bit の整数）を n で割った余り + 1。 */
export function bucketIndex(path, n) {
  const hex = createHash('sha1').update(normalizePath(path), 'utf8').digest('hex')
  return Number(BigInt(`0x${hex}`) % BigInt(n)) + 1
}

/** 経路の所属先（分割名、または 'shared'）。 */
export function assignShard(path, counts = DEFAULT_COUNTS) {
  const kind = classify(path)
  if (kind === 'shared') return 'shared'
  if (kind === 'e2e') return 'e2e'
  return `${kind}-${bucketIndex(path, counts[kind])}`
}

/** 分割名の一覧（app-1..M, unit-1..N, e2e）。 */
export function listShards(counts = DEFAULT_COUNTS) {
  const names = []
  for (let i = 1; i <= counts.app; i++) names.push(`app-${i}`)
  for (let i = 1; i <= counts.unit; i++) names.push(`unit-${i}`)
  names.push('e2e')
  return names
}

/** 経路一覧を分割する。全分割名を空配列で用意し、shared は別に返す。 */
export function partition(files, counts = DEFAULT_COUNTS) {
  const shards = Object.fromEntries(listShards(counts).map((n) => [n, []]))
  const shared = []
  for (const f of files) {
    const p = normalizePath(f)
    const to = assignShard(p, counts)
    if (to === 'shared') shared.push(p)
    else shards[to].push(p)
  }
  return { shared, shards }
}

/**
 * matrix の各ジョブが残した結果（typecheck-result-<分割>.json）と分割一覧を突き合わせる。
 * 欠落・余分・失敗をすべてエラーにする。
 */
export function verifyResults(dir, expected) {
  const errors = []
  const seen = new Map()
  let entries = []
  try {
    entries = readdirSync(dir).filter((f) => /^typecheck-result-.+\.json$/.test(f))
  } catch (e) {
    errors.push(`結果ディレクトリを読めない: ${dir}（${e.message}）`)
  }
  for (const f of entries) {
    try {
      const r = JSON.parse(readFileSync(join(dir, f), 'utf8'))
      seen.set(r.shard, r)
    } catch (e) {
      errors.push(`結果ファイルを読めない: ${f}（${e.message}）`)
    }
  }
  for (const name of expected) {
    const r = seen.get(name)
    if (!r) errors.push(`分割 ${name} の結果が無い（matrix が欠けている）`)
    else if (r.ok !== true)
      errors.push(`分割 ${name} が失敗している${r.cause ? `: ${r.cause}` : ''}`)
  }
  for (const name of seen.keys()) {
    if (!expected.includes(name)) errors.push(`分割一覧に無い結果がある: ${name}`)
  }
  return { errors, results: [...seen.values()] }
}

function main(argv) {
  const [cmd, ...rest] = argv
  if (cmd === 'list') {
    const names = listShards(resolveCounts())
    if (rest.includes('--json')) process.stdout.write(`${JSON.stringify(names)}\n`)
    else process.stdout.write(`${names.join('\n')}\n`)
    return 0
  }
  if (cmd === 'verify-results') {
    const dir = rest[0]
    const i = rest.indexOf('--expect-json')
    if (!dir || i < 0 || !rest[i + 1]) {
      console.error('使い方: shards.mjs verify-results <dir> --expect-json \'["app-1",...]\'')
      return 2
    }
    const expected = JSON.parse(rest[i + 1])
    const { errors, results } = verifyResults(dir, expected)
    for (const r of results.sort((a, b) => expected.indexOf(a.shard) - expected.indexOf(b.shard))) {
      console.log(
        `${r.shard}: ${r.ok ? 'OK' : 'NG'} 最大生存ヒープ=${r.maxLiveMB ?? '不明'}MB 最大RSS=${r.maxRssMB ?? '不明'}MB 時間=${r.seconds ?? '不明'}s`,
      )
    }
    for (const e of errors) console.log(`::error::${e}`)
    return errors.length ? 1 : 0
  }
  console.error('使い方: shards.mjs list [--json] | verify-results <dir> --expect-json <json>')
  return 2
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main(process.argv.slice(2))
}
