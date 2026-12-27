// FE 型検査を分割して別プロセスで流す（CMP-261224-2242）。
//
// 全体を1つの vue-tsc で検査すると 8192MB の old space 上限に届く（OOM）。上限を上げずに、
// 検査対象を shards.mjs の分割に分け、分割ごとに
//   node --max-old-space-size=8192 node_modules/vue-tsc/bin/vue-tsc.js --noEmit -p .nuxt/tsconfig.typecheck-<分割>.json
// を別プロセスで流す。分割 tsconfig の生成はこのファイルの writeShardConfigs だけが行い、
// 型検査の前に番人（guard.mjs）が生成物を検査する。
//
// 使い方（frontend で）:
//   node scripts/typecheck/run.mjs                 番人 → 全分割を順に（TYPECHECK_JOBS=2 などで並列）
//   node scripts/typecheck/run.mjs --shard unit-2  番人 → 指定の分割だけ（カンマ区切り・複数指定可）
//   node scripts/typecheck/run.mjs --guard-only    生成と番人だけ
//   node scripts/typecheck/run.mjs --list          分割ごとの件数を表示
//   --skip-prepare                                  nuxt prepare を省く（.nuxt が最新のとき）
//
// 指標: 各分割の全 GC（Mark-Compact）後の最大生存ヒープ（--trace-gc）と子プロセスの最大 RSS。
// 最大生存ヒープが上限の7割（5734MB）超で warning、9割（7373MB）超で失敗。取れなければ warning。
//
// 環境変数（手元検証用。上限・閾値は下げる方向にしか変えられない）:
//   TYPECHECK_JOBS            並列数（既定1）
//   TYPECHECK_APP_SHARDS / TYPECHECK_UNIT_SHARDS  分割数の上書き（shards.mjs）
//   TYPECHECK_WARN_MB / TYPECHECK_FAIL_MB        閾値の引き下げ
//   TYPECHECK_HEAP_OVERRIDE   分割ごとのヒープ上限の引き下げ（例: unit-2:512）
//   TYPECHECK_RESULT_DIR      分割ごとの結果 JSON（typecheck-result-<分割>.json）の出力先
import { spawn, spawnSync } from 'node:child_process'
import {
  existsSync,
  mkdirSync,
  readdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
  appendFileSync,
  mkdtempSync,
} from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join, relative, sep } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { listShards, partition, resolveCounts } from './shards.mjs'
import { formatGuardErrors, listConfigFiles, loadToolchain, runGuard } from './guard.mjs'

const here = dirname(fileURLToPath(import.meta.url))
const FRONTEND_ROOT = join(here, '..', '..')

/** 子プロセスの old space 上限（MB）。上げない。 */
export const HEAP_MB = 8192
/** 上限の7割。超えたら warning（分割を増やす合図）。 */
export const WARN_MB = 5734
/** 上限の9割。超えたら失敗。 */
export const FAIL_MB = 7373

const CONFIG_PREFIX = 'tsconfig.typecheck-'

function toPosix(p) {
  return p.split(sep).join('/')
}

function relFrom(fromDir, target) {
  const r = toPosix(relative(fromDir, target))
  return r.startsWith('.') ? r : `./${r}`
}

/**
 * 分割 tsconfig を outDir に書き出す（生成はここだけ）。
 * 親（baseConfig）を extends し、include を空にして files で対象を列挙する。
 * 親の exclude・compilerOptions・paths はそのまま引き継ぐ。
 * @returns {Record<string,string>} 分割名 → 生成した tsconfig の絶対パス（分割一覧の順）
 */
export function writeShardConfigs({ root, outDir, baseConfig, files, counts }) {
  mkdirSync(outDir, { recursive: true })
  for (const f of readdirSync(outDir)) {
    if (f.startsWith(CONFIG_PREFIX) && f.endsWith('.json')) rmSync(join(outDir, f))
  }
  const { shared, shards } = partition(files, counts)
  const out = {}
  for (const name of listShards(counts)) {
    const list = [...shared, ...shards[name]].map((f) => relFrom(outDir, join(root, f)))
    const config = {
      // 生成物（scripts/typecheck/run.mjs）。手で編集しない。
      extends: relFrom(outDir, baseConfig),
      include: [],
      files: list,
    }
    const path = join(outDir, `${CONFIG_PREFIX}${name}.json`)
    writeFileSync(path, `${JSON.stringify(config, null, 2)}\n`)
    out[name] = path
  }
  return out
}

const GC_LINE_RE = /^\[\d+:0x[0-9a-f]+\]\s+[\d.]+ ms: /
const GC_SIZES_RE =
  /^\[\d+:0x[0-9a-f]+\]\s+[\d.]+ ms: (.+?) ([\d.]+) \(([\d.]+)\) -> ([\d.]+) \(([\d.]+)\) MB/

/** --trace-gc の1行を解釈する。GC 行でなければ null。 */
export function parseGcLine(line) {
  const m = GC_SIZES_RE.exec(line)
  if (!m) return null
  return { type: m[1], beforeMB: Number(m[2]), afterMB: Number(m[4]) }
}

/** GC 集計の器。行を順に feed する。 */
export function createGcSummary() {
  const s = { maxLiveAfterMarkCompactMB: null, peakBeforeMB: null, markCompacts: 0 }
  return {
    feed(line) {
      const g = parseGcLine(line)
      if (!g) return
      s.peakBeforeMB = Math.max(s.peakBeforeMB ?? 0, g.beforeMB)
      if (g.type.includes('Mark-Compact')) {
        s.markCompacts++
        s.maxLiveAfterMarkCompactMB = Math.max(s.maxLiveAfterMarkCompactMB ?? 0, g.afterMB)
      }
    },
    result: () => ({ ...s }),
  }
}

/** --trace-gc の出力全体から、全 GC 後の最大生存ヒープなどを取り出す。 */
export function summarizeGc(text) {
  const acc = createGcSummary()
  for (const line of String(text).split('\n')) acc.feed(line)
  return acc.result()
}

/** 閾値。環境変数では下げる方向にだけ変えられる。 */
export function resolveLimits(env = process.env) {
  const pick = (name, def) => {
    const raw = env[name]
    if (raw === undefined || raw === '') return def
    if (!/^[1-9]\d*$/.test(raw))
      throw new Error(`${name} は1以上の整数で指定する（指定値: ${raw}）`)
    const v = Number(raw)
    if (v > def) throw new Error(`${name}=${v} は既定 ${def} を超える。閾値は上げられない`)
    return v
  }
  return {
    heapMB: HEAP_MB,
    warnMB: pick('TYPECHECK_WARN_MB', WARN_MB),
    failMB: pick('TYPECHECK_FAIL_MB', FAIL_MB),
  }
}

/** 分割ごとのヒープ上限の引き下げ（AC-7 の検証用）。上限より上は拒否する。 */
export function resolveHeapOverrides(env = process.env) {
  const raw = env.TYPECHECK_HEAP_OVERRIDE
  const out = {}
  if (!raw) return out
  for (const part of raw
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean)) {
    const m = /^([a-z0-9-]+):([1-9]\d*)$/.exec(part)
    if (!m) throw new Error(`TYPECHECK_HEAP_OVERRIDE の書式が不正: ${part}（例: unit-2:512）`)
    const v = Number(m[2])
    if (v > HEAP_MB) throw new Error(`TYPECHECK_HEAP_OVERRIDE ${part} は上限 ${HEAP_MB}MB を超える`)
    out[m[1]] = v
  }
  return out
}

/** 指標を閾値で判定する。最大生存ヒープで判定し、取れない指標は warning にする。 */
export function evaluateMetrics({ maxLiveMB, maxRssMB }, limits = {}) {
  const { warnMB, failMB } = { warnMB: WARN_MB, failMB: FAIL_MB, ...limits }
  const messages = []
  let level = 'ok'
  const raise = (l) => {
    const order = { ok: 0, warning: 1, fail: 2 }
    if (order[l] > order[level]) level = l
  }
  if (maxLiveMB === null || maxLiveMB === undefined) {
    raise('warning')
    messages.push('最大生存ヒープを取得できない（--trace-gc に Mark-Compact が無い）')
  } else if (maxLiveMB > failMB) {
    raise('fail')
    messages.push(
      `最大生存ヒープ ${Math.round(maxLiveMB)}MB が上限の9割（${failMB}MB）を超えた。分割を増やす`,
    )
  } else if (maxLiveMB > warnMB) {
    raise('warning')
    messages.push(
      `最大生存ヒープ ${Math.round(maxLiveMB)}MB が上限の7割（${warnMB}MB）を超えた。分割を増やす準備を`,
    )
  }
  if (maxRssMB === null || maxRssMB === undefined) {
    raise('warning')
    messages.push('最大 RSS を取得できない')
  }
  return { level, messages }
}

const OOM_RE = /JavaScript heap out of memory|Reached heap limit|FATAL ERROR: .*Allocation failed/

/** 子プロセスの終了を判定する。exit 0 だけが成功。 */
export function judgeChild({ code, signal, stderr = '' }) {
  if (code === 0 && !signal) return { ok: true, cause: null }
  const how = signal ? `シグナル ${signal}` : code === null ? '終了コード不明' : `exit code ${code}`
  if (OOM_RE.test(stderr)) return { ok: false, cause: `OOM（ヒープ上限に到達。${how}）` }
  if (signal) return { ok: false, cause: `${how} で異常終了` }
  if (code === null) return { ok: false, cause: '終了コードもシグナルも無いまま終了した' }
  return { ok: false, cause: `${how}（型エラーなど）` }
}

/** 分割を jobs 本ずつ流す。途中で落ちても残りを流し、結果は分割順で返す。 */
export async function runShards(names, { jobs = 1, runOne }) {
  const results = new Array(names.length)
  let next = 0
  const worker = async () => {
    while (next < names.length) {
      const i = next++
      const name = names[i]
      try {
        results[i] = await runOne(name)
      } catch (e) {
        results[i] = { shard: name, ok: false, cause: `起動に失敗: ${e.message}`, level: 'ok' }
      }
    }
  }
  const n = Math.max(1, Math.min(jobs, names.length))
  await Promise.all(Array.from({ length: n }, worker))
  return results
}

/** 全体の終了コード。失敗した分割か、閾値で失敗した分割があれば1。 */
export function overallExitCode(results) {
  return results.some((r) => !r.ok || r.level === 'fail') ? 1 : 0
}

function stripHeapFlag(nodeOptions) {
  return (nodeOptions ?? '').replace(/--max-old-space-size=\S+/g, '').trim()
}

/** 1分割を子プロセスで型検査する。 */
function runChild({ root, name, config, heapMB, limits, live, tmp }) {
  const vueTsc = join(root, 'node_modules', 'vue-tsc', 'bin', 'vue-tsc.js')
  const rssFile = join(tmp, `${name}.rss`)
  const args = [
    `--max-old-space-size=${heapMB}`,
    '--trace-gc',
    '--require',
    join(here, 'rss-probe.cjs'),
    vueTsc,
    '--noEmit',
    '-p',
    config,
  ]
  const env = {
    ...process.env,
    TYPECHECK_RSS_FILE: rssFile,
    NODE_OPTIONS: stripHeapFlag(process.env.NODE_OPTIONS),
  }
  const started = Date.now()
  return new Promise((resolve) => {
    const child = spawn(process.execPath, args, {
      cwd: root,
      env,
      stdio: ['ignore', 'pipe', 'pipe'],
    })
    const gc = createGcSummary()
    const buffered = []
    let stderrTail = ''
    let pending = ''
    const emit = (text, stream) => {
      if (live) stream.write(text)
      else buffered.push([stream, text])
    }
    child.stdout.setEncoding('utf8')
    child.stdout.on('data', (chunk) => {
      pending += chunk
      const lines = pending.split('\n')
      pending = lines.pop()
      let out = ''
      for (const line of lines) {
        if (GC_LINE_RE.test(line)) gc.feed(line)
        else out += `${line}\n`
      }
      if (out) emit(out, process.stdout)
    })
    child.stderr.setEncoding('utf8')
    child.stderr.on('data', (chunk) => {
      stderrTail = (stderrTail + chunk).slice(-65536)
      emit(chunk, process.stderr)
    })
    const finish = (code, signal, spawnError) => {
      if (pending) {
        if (GC_LINE_RE.test(pending)) gc.feed(pending)
        else emit(`${pending}\n`, process.stdout)
        pending = ''
      }
      const judged = spawnError
        ? { ok: false, cause: `起動に失敗: ${spawnError.message}` }
        : judgeChild({ code, signal, stderr: stderrTail })
      const g = gc.result()
      let maxRssMB = null
      if (existsSync(rssFile)) {
        const kb = Number(readFileSync(rssFile, 'utf8'))
        if (Number.isFinite(kb) && kb > 0) maxRssMB = Math.round(kb / 1024)
      }
      const maxLiveMB =
        g.maxLiveAfterMarkCompactMB === null ? null : Math.round(g.maxLiveAfterMarkCompactMB)
      const metrics = evaluateMetrics({ maxLiveMB, maxRssMB }, limits)
      if (!live) {
        process.stdout.write(`\n── 分割 ${name} の出力 ──\n`)
        for (const [stream, text] of buffered) stream.write(text)
      }
      resolve({
        shard: name,
        ok: judged.ok,
        cause: judged.cause,
        level: metrics.level,
        messages: metrics.messages,
        maxLiveMB,
        peakBeforeMB: g.peakBeforeMB === null ? null : Math.round(g.peakBeforeMB),
        markCompacts: g.markCompacts,
        maxRssMB,
        heapMB,
        seconds: Math.round((Date.now() - started) / 100) / 10,
      })
    }
    let settled = false
    child.on('error', (e) => {
      if (!settled) {
        settled = true
        finish(null, null, e)
      }
    })
    child.on('close', (code, signal) => {
      if (!settled) {
        settled = true
        finish(code, signal)
      }
    })
  })
}

function parseArgs(argv) {
  const opts = { shards: [], guardOnly: false, list: false, skipPrepare: false }
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]
    if (a === '--shard')
      opts.shards.push(
        ...String(argv[++i] ?? '')
          .split(',')
          .filter(Boolean),
      )
    else if (a.startsWith('--shard=')) opts.shards.push(...a.slice(8).split(',').filter(Boolean))
    else if (a === '--guard-only') opts.guardOnly = true
    else if (a === '--list') opts.list = true
    else if (a === '--skip-prepare') opts.skipPrepare = true
    else throw new Error(`不明な引数: ${a}`)
  }
  return opts
}

function resolveJobs(env = process.env) {
  const raw = env.TYPECHECK_JOBS
  if (raw === undefined || raw === '') return 1
  if (!/^[1-9]\d*$/.test(raw))
    throw new Error(`TYPECHECK_JOBS は1以上の整数で指定する（指定値: ${raw}）`)
  return Number(raw)
}

function nuxtPrepare(root) {
  const nuxi = join(root, 'node_modules', '@nuxt', 'cli', 'bin', 'nuxi.mjs')
  // nuxt typecheck と同じく NODE_ENV 未指定なら production で型を生成する
  const env = { ...process.env, NODE_ENV: process.env.NODE_ENV || 'production' }
  const r = spawnSync(process.execPath, [nuxi, 'prepare'], { cwd: root, env, stdio: 'inherit' })
  if (r.status !== 0)
    throw new Error(
      `nuxt prepare が失敗した（${r.signal ? `シグナル ${r.signal}` : `exit code ${r.status}`}）`,
    )
}

function report(results) {
  const rows = results.map((r) => {
    const state = !r.ok
      ? `失敗: ${r.cause}`
      : r.level === 'fail'
        ? '失敗: 閾値超過'
        : r.level === 'warning'
          ? '警告'
          : '成功'
    return `| ${r.shard} | ${state} | ${r.maxLiveMB ?? '不明'} | ${r.maxRssMB ?? '不明'} | ${r.seconds ?? '不明'} | ${r.heapMB ?? HEAP_MB} |`
  })
  const table = [
    '| 分割 | 結果 | 最大生存ヒープ(MB) | 最大RSS(MB) | 時間(s) | 上限(MB) |',
    '|---|---|---|---|---|---|',
    ...rows,
  ].join('\n')
  console.log(`\n## 型検査の分割結果\n\n${table}\n`)
  for (const r of results) {
    if (!r.ok) console.log(`::error::型検査 ${r.shard} が失敗: ${r.cause}`)
    for (const m of r.messages ?? [])
      console.log(`::${r.level === 'fail' ? 'error' : 'warning'}::型検査 ${r.shard}: ${m}`)
  }
  if (process.env.GITHUB_STEP_SUMMARY) {
    appendFileSync(process.env.GITHUB_STEP_SUMMARY, `## 型検査の分割結果\n\n${table}\n\n`)
  }
}

export async function main(argv = process.argv.slice(2), root = FRONTEND_ROOT) {
  const opts = parseArgs(argv)
  const counts = resolveCounts()
  const limits = resolveLimits()
  const heapOverrides = resolveHeapOverrides()
  const jobs = resolveJobs()
  const names = listShards(counts)
  for (const s of opts.shards) {
    if (!names.includes(s)) throw new Error(`分割 ${s} は一覧 [${names.join(', ')}] に無い`)
  }
  for (const s of Object.keys(heapOverrides)) {
    if (!names.includes(s)) throw new Error(`TYPECHECK_HEAP_OVERRIDE の分割 ${s} は一覧に無い`)
  }

  if (!opts.skipPrepare) nuxtPrepare(root)
  const baseConfig = join(root, 'tsconfig.json')
  const toolchain = loadToolchain(root)
  const { files } = listConfigFiles(baseConfig, { root, toolchain })
  const shardConfigs = writeShardConfigs({
    root,
    outDir: join(root, '.nuxt'),
    baseConfig,
    files,
    counts,
  })

  const guard = runGuard({ root, baseConfig, shardConfigs, toolchain, counts })
  if (opts.list || guard.errors.length === 0) {
    console.log(
      `番人: 基準 ${guard.stats.total} 件（.vue ${guard.stats.vue} / unit ${guard.stats.unit} / e2e ${guard.stats.e2e} / app ${guard.stats.app} / 共有 ${guard.stats.shared}）`,
    )
  }
  if (opts.list) {
    for (const name of names) {
      const own =
        JSON.parse(readFileSync(shardConfigs[name], 'utf8')).files.length - guard.stats.shared
      console.log(
        `${name}\t${own} 件（＋共有 ${guard.stats.shared} 件）\t${toPosix(relative(root, shardConfigs[name]))}`,
      )
    }
  }
  if (guard.errors.length) {
    console.log(formatGuardErrors(guard.errors))
    return 1
  }
  console.log('番人: 合格')
  if (opts.guardOnly || opts.list) return 0

  const selected = opts.shards.length ? names.filter((n) => opts.shards.includes(n)) : names
  const tmp = mkdtempSync(join(tmpdir(), 'typecheck-rss-'))
  const started = Date.now()
  let results
  try {
    results = await runShards(selected, {
      jobs,
      runOne: (name) => {
        console.log(`\n▶ 型検査 ${name}（上限 ${heapOverrides[name] ?? HEAP_MB}MB）`)
        return runChild({
          root,
          name,
          config: shardConfigs[name],
          heapMB: heapOverrides[name] ?? HEAP_MB,
          limits,
          live: jobs === 1,
          tmp,
        })
      },
    })
  } finally {
    rmSync(tmp, { recursive: true, force: true })
  }
  report(results)
  console.log(`総時間: ${Math.round((Date.now() - started) / 1000)}s（並列 ${jobs}）`)
  const dir = process.env.TYPECHECK_RESULT_DIR
  if (dir) {
    mkdirSync(dir, { recursive: true })
    for (const r of results)
      writeFileSync(
        join(dir, `typecheck-result-${r.shard}.json`),
        `${JSON.stringify(r, null, 2)}\n`,
      )
  }
  return overallExitCode(results)
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().then(
    (code) => {
      process.exitCode = code
    },
    (e) => {
      console.error(`::error::型検査の実行に失敗: ${e.stack ?? e.message}`)
      process.exitCode = 1
    },
  )
}
