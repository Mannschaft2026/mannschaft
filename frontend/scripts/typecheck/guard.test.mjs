// 型検査分割（CMP-261224-2242）の番人・振り分け・子プロセス判定・閾値判定の試験。
// 実行: cd frontend && node --test scripts/typecheck/guard.test.mjs
// 偽の構成（一時ディレクトリ）で番人を走らせるため、typescript と @vue/language-core は
// frontend/node_modules のものを使う（CI では Install ジョブの npm ci 後に流す）。
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { mkdtempSync, mkdirSync, writeFileSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const frontendRoot = join(here, '..', '..')

// 各試験で個別に読み込む（未実装のときも試験ごとに失敗が見えるように）。
const loadShards = () => import('./shards.mjs')
const loadGuard = () => import('./guard.mjs')
const loadRun = () => import('./run.mjs')

// ---------------------------------------------------------------------------
// 振り分け（shards.mjs）
// ---------------------------------------------------------------------------

// 経路の sha1（160bit 整数）を分割数で割った余り + 1。仕様から算出した固定値。
const GOLDEN_N3_M1 = {
  'tests/setup.ts': 'unit-2',
  'tests/unit/components/ChartForm.spec.ts': 'unit-1',
  'tests/mocks/server.ts': 'unit-3',
  'tests/fixtures/data.mjs': 'unit-1',
  'app/components/BaseSidebar.spec.ts': 'unit-1',
  'tests/e2e/real/ws-chat-subscribe-authz.spec.ts': 'e2e',
  'tests/e2e/fixtures/auth.ts': 'e2e',
  'app/app.vue': 'app-1',
  'app/composables/useUndoToast.ts': 'app-1',
  'nuxt.config.ts': 'app-1',
  'server/utils/extendedScopeClosure.ts': 'app-1',
  'scripts/audit-with-exemption.mjs': 'app-1',
  'app/types/frappe-gantt.d.ts': 'shared',
  '.nuxt/nuxt.d.ts': 'shared',
  '.nuxt/components.d.ts': 'shared',
}

const GOLDEN_N4_M2 = {
  'tests/setup.ts': 'unit-1',
  'tests/unit/components/ChartForm.spec.ts': 'unit-4',
  'tests/mocks/server.ts': 'unit-4',
  'app/components/BaseSidebar.spec.ts': 'unit-1',
  'tests/e2e/real/ws-chat-subscribe-authz.spec.ts': 'e2e',
  'app/app.vue': 'app-2',
  'app/composables/useUndoToast.ts': 'app-2',
  'nuxt.config.ts': 'app-1',
  'server/utils/extendedScopeClosure.ts': 'app-1',
  'scripts/audit-with-exemption.mjs': 'app-1',
  'app/types/frappe-gantt.d.ts': 'shared',
}

test('振り分け golden: N=3, M=1', async () => {
  const { assignShard } = await loadShards()
  for (const [path, expected] of Object.entries(GOLDEN_N3_M1)) {
    assert.equal(assignShard(path, { app: 1, unit: 3 }), expected, path)
  }
})

test('振り分け golden: N=4, M=2（分割数を変えるだけで追従する）', async () => {
  const { assignShard } = await loadShards()
  for (const [path, expected] of Object.entries(GOLDEN_N4_M2)) {
    assert.equal(assignShard(path, { app: 2, unit: 4 }), expected, path)
  }
})

test('振り分け: \\ 区切り・先頭 ./・NFD でも / 区切り NFC と同じ結果', async () => {
  const { assignShard, normalizePath } = await loadShards()
  const counts = { app: 2, unit: 4 }
  for (const path of Object.keys(GOLDEN_N4_M2)) {
    assert.equal(assignShard(path.replaceAll('/', '\\'), counts), GOLDEN_N4_M2[path], path)
    assert.equal(assignShard(`./${path}`, counts), GOLDEN_N4_M2[path], path)
  }
  const nfc = 'tests/unit/が.spec.ts'
  const nfd = nfc.normalize('NFD')
  assert.notEqual(nfc, nfd)
  assert.equal(normalizePath(nfd), nfc)
  assert.equal(assignShard(nfd, { app: 1, unit: 3 }), 'unit-2')
  assert.equal(assignShard(nfc, { app: 1, unit: 3 }), 'unit-2')
})

test('振り分け: 大小文字はそのまま扱う（Tests/e2e は e2e ではない）', async () => {
  const { classify } = await loadShards()
  assert.equal(classify('tests/e2e/a.spec.ts'), 'e2e')
  assert.equal(classify('Tests/e2e/a.spec.ts'), 'app')
})

test('振り分け: 1件足しても既存ファイルの所属は動かない', async () => {
  const { partition } = await loadShards()
  const counts = { app: 1, unit: 3 }
  const base = Object.keys(GOLDEN_N3_M1)
  const before = partition(base, counts)
  const after = partition([...base, 'tests/unit/new/added.spec.ts'], counts)
  for (const [name, files] of Object.entries(before.shards)) {
    for (const f of files) assert.ok(after.shards[name].includes(f), `${f} が ${name} から動いた`)
  }
  assert.deepEqual(after.shared, before.shared)
})

test('分割一覧: app-1..M, unit-1..N, e2e の順で、N・M に追従する', async () => {
  const { listShards } = await loadShards()
  assert.deepEqual(listShards({ app: 1, unit: 3 }), ['app-1', 'unit-1', 'unit-2', 'unit-3', 'e2e'])
  assert.deepEqual(listShards({ app: 2, unit: 4 }), [
    'app-1',
    'app-2',
    'unit-1',
    'unit-2',
    'unit-3',
    'unit-4',
    'e2e',
  ])
})

test('分割数の上書き: 環境変数で N・M を変えられ、不正値は拒否する', async () => {
  const { resolveCounts, DEFAULT_COUNTS } = await loadShards()
  assert.deepEqual(DEFAULT_COUNTS, { app: 1, unit: 3 })
  assert.deepEqual(resolveCounts({}), { app: 1, unit: 3 })
  assert.deepEqual(resolveCounts({ TYPECHECK_APP_SHARDS: '2', TYPECHECK_UNIT_SHARDS: '4' }), {
    app: 2,
    unit: 4,
  })
  assert.throws(() => resolveCounts({ TYPECHECK_UNIT_SHARDS: '0' }))
  assert.throws(() => resolveCounts({ TYPECHECK_APP_SHARDS: 'x' }))
})

test('集約: matrix の結果一覧が分割一覧と一致しなければ失敗（欠落・余分・失敗）', async () => {
  const { verifyResults } = await loadShards()
  const dir = mkdtempSync(join(tmpdir(), 'tc-results-'))
  try {
    const put = (shard, ok) =>
      writeFileSync(join(dir, `typecheck-result-${shard}.json`), JSON.stringify({ shard, ok }))
    put('app-1', true)
    put('unit-1', true)
    const expected = ['app-1', 'unit-1', 'e2e']
    let r = verifyResults(dir, expected)
    assert.ok(
      r.errors.some((e) => e.includes('e2e')),
      JSON.stringify(r.errors),
    )
    put('e2e', true)
    assert.deepEqual(verifyResults(dir, expected).errors, [])
    put('unit-9', true)
    r = verifyResults(dir, expected)
    assert.ok(
      r.errors.some((e) => e.includes('unit-9')),
      JSON.stringify(r.errors),
    )
    rmSync(join(dir, 'typecheck-result-unit-9.json'))
    put('unit-1', false)
    r = verifyResults(dir, expected)
    assert.ok(
      r.errors.some((e) => e.includes('unit-1')),
      JSON.stringify(r.errors),
    )
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

// ---------------------------------------------------------------------------
// 番人（guard.mjs）— 偽の構成で検査する
// ---------------------------------------------------------------------------

function write(root, rel, content) {
  const abs = join(root, rel)
  mkdirSync(dirname(abs), { recursive: true })
  writeFileSync(abs, content)
}

/** 偽の frontend を一時ディレクトリに作る。 */
function makeFakeProject({ vueExtensions } = {}) {
  const root = mkdtempSync(join(tmpdir(), 'tc-guard-'))
  const base = {
    compilerOptions: {
      strict: true,
      allowJs: true,
      noEmit: true,
      module: 'preserve',
      moduleResolution: 'Bundler',
    },
    include: ['**/*'],
    exclude: ['ignored/**', 'node_modules', 'gen'],
  }
  if (vueExtensions) base.vueCompilerOptions = { extensions: vueExtensions }
  write(root, 'tsconfig.json', JSON.stringify(base, null, 2))
  write(
    root,
    'app/app.vue',
    '<script setup lang="ts">\nconst a: number = 1\n</script>\n<template><div>{{ a }}</div></template>\n',
  )
  write(
    root,
    'app/components/Foo.vue',
    '<script setup lang="ts">\nconst b = "x"\n</script>\n<template><p>{{ b }}</p></template>\n',
  )
  write(root, 'app/composables/useBar.ts', 'export const useBar = (): number => 1\n')
  write(root, 'app/components/Foo.spec.ts', 'export const fooSpec = 1\n')
  write(root, 'app/types/global.d.ts', 'declare const __FAKE__: string\n')
  write(root, 'tests/setup.ts', 'export const setup = 1\n')
  write(root, 'tests/unit/a.spec.ts', 'export const a = 1\n')
  write(root, 'tests/unit/b.spec.ts', 'export const b = 2\n')
  write(root, 'tests/unit/c.spec.ts', 'export const c = 3\n')
  write(root, 'tests/e2e/login.spec.ts', 'export const login = 1\n')
  write(root, 'tests/e2e/fixtures/auth.ts', 'export const auth = 1\n')
  write(root, 'nuxt.config.ts', 'export default {}\n')
  write(root, 'scripts/tool.mjs', 'export const tool = 1\n')
  write(root, 'ignored/junk.ts', 'export const junk = 1\n')
  return root
}

const FAKE_REPRESENTATIVES = {
  app: 'app/app.vue',
  setup: 'tests/setup.ts',
  e2e: 'tests/e2e/login.spec.ts',
  colocatedSpec: 'app/components/Foo.spec.ts',
}
const FAKE_MIN_COUNTS = { total: 10, vue: 2, unit: 4, e2e: 1 }

async function prepareFake(counts = { app: 1, unit: 3 }, opts = {}) {
  const { loadToolchain, listConfigFiles } = await loadGuard()
  const { writeShardConfigs } = await loadRun()
  const root = makeFakeProject(opts)
  const toolchain = loadToolchain(frontendRoot)
  const baseConfig = join(root, 'tsconfig.json')
  const { files } = listConfigFiles(baseConfig, { root, toolchain })
  const shardConfigs = writeShardConfigs({
    root,
    outDir: join(root, 'gen'),
    baseConfig,
    files,
    counts,
  })
  return { root, toolchain, baseConfig, shardConfigs, counts, files }
}

async function guardFake(ctx, overrides = {}) {
  const { runGuard } = await loadGuard()
  return runGuard({
    root: ctx.root,
    baseConfig: ctx.baseConfig,
    shardConfigs: ctx.shardConfigs,
    toolchain: ctx.toolchain,
    counts: ctx.counts,
    representatives: FAKE_REPRESENTATIVES,
    minCounts: FAKE_MIN_COUNTS,
    ...overrides,
  })
}

const kinds = (result) => result.errors.map((e) => e.kind)

function editConfig(path, fn) {
  const json = JSON.parse(readFileSync(path, 'utf8'))
  fn(json)
  writeFileSync(path, JSON.stringify(json, null, 2))
}

test('番人（陽性対照）: 生成した構成は N=3,M=1 で合格し、.vue を基準に含む', async () => {
  const ctx = await prepareFake()
  try {
    assert.ok(ctx.files.includes('app/app.vue'), '基準の一覧に .vue が無い')
    assert.ok(!ctx.files.includes('ignored/junk.ts'), '基準の exclude が効いていない')
    const r = await guardFake(ctx)
    assert.deepEqual(r.errors, [])
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人（陽性対照）: N=4,M=2 に変えても生成・番人が追従して合格する', async () => {
  const ctx = await prepareFake({ app: 2, unit: 4 })
  try {
    assert.deepEqual(Object.keys(ctx.shardConfigs), [
      'app-1',
      'app-2',
      'unit-1',
      'unit-2',
      'unit-3',
      'unit-4',
      'e2e',
    ])
    const r = await guardFake(ctx)
    assert.deepEqual(r.errors, [])
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: 漏れ（どの分割にも無いファイル）を失敗にする', async () => {
  const ctx = await prepareFake()
  try {
    editConfig(ctx.shardConfigs['app-1'], (j) => {
      j.files = j.files.filter((f) => !f.endsWith('useBar.ts'))
    })
    const r = await guardFake(ctx)
    assert.ok(kinds(r).includes('leak'), JSON.stringify(r.errors))
    assert.ok(
      r.errors.some((e) => e.kind === 'leak' && e.files.includes('app/composables/useBar.ts')),
    )
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: 余分（基準に無いファイル）を失敗にする', async () => {
  const ctx = await prepareFake()
  try {
    write(ctx.root, 'outside/extra.ts', 'export const extra = 1\n')
    // 基準の include から外れる場所に置き、分割にだけ入れる
    editConfig(ctx.baseConfig, (j) => {
      j.exclude.push('outside/**')
    })
    editConfig(ctx.shardConfigs['app-1'], (j) => {
      j.files.push('../outside/extra.ts')
    })
    const r = await guardFake(ctx)
    assert.ok(
      kinds(r).some((k) => k === 'extra' || k === 'excluded'),
      JSON.stringify(r.errors),
    )
    assert.ok(r.errors.some((e) => e.files?.includes('outside/extra.ts')))
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: テストの二重所属を失敗にする', async () => {
  const ctx = await prepareFake()
  try {
    const { assignShard } = await loadShards()
    const owner = assignShard('tests/unit/a.spec.ts', ctx.counts)
    const other = ['unit-1', 'unit-2', 'unit-3'].find((s) => s !== owner)
    editConfig(ctx.shardConfigs[other], (j) => {
      j.files.push('../tests/unit/a.spec.ts')
    })
    const r = await guardFake(ctx)
    assert.ok(kinds(r).includes('test-multi'), JSON.stringify(r.errors))
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: exclude の書き忘れ（親が除外したファイルを分割が拾う）を失敗にする', async () => {
  const ctx = await prepareFake()
  try {
    // 親の exclude を引き継がず include で拾う誤った分割構成
    editConfig(ctx.shardConfigs['app-1'], (j) => {
      j.include = ['../ignored/**/*']
      j.exclude = []
    })
    const r = await guardFake(ctx)
    assert.ok(kinds(r).includes('excluded'), JSON.stringify(r.errors))
    assert.ok(r.errors.some((e) => e.kind === 'excluded' && e.files.includes('ignored/junk.ts')))
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: .vue 欠落（分割から .vue が抜ける）を失敗にする', async () => {
  const ctx = await prepareFake()
  try {
    editConfig(ctx.shardConfigs['app-1'], (j) => {
      j.files = j.files.filter((f) => !f.endsWith('.vue'))
    })
    const r = await guardFake(ctx)
    assert.ok(kinds(r).includes('leak'), JSON.stringify(r.errors))
    const leaked = r.errors.filter((e) => e.kind === 'leak').flatMap((e) => e.files)
    assert.ok(
      leaked.includes('app/app.vue') && leaked.includes('app/components/Foo.vue'),
      JSON.stringify(leaked),
    )
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: .vue を解決できない構成（vueCompilerOptions で .vue が外れる）を失敗にする', async () => {
  const ctx = await prepareFake({ app: 1, unit: 3 }, { vueExtensions: ['.notvue'] })
  try {
    const r = await guardFake(ctx)
    assert.ok(kinds(r).includes('vue-missing'), JSON.stringify(r.errors))
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: テスト以外のファイルが app 分割以外にだけ居れば失敗（重複は .d.ts だけ許す）', async () => {
  const ctx = await prepareFake()
  try {
    editConfig(ctx.shardConfigs['unit-1'], (j) => {
      j.files.push('../app/composables/useBar.ts')
    })
    const r = await guardFake(ctx)
    assert.ok(kinds(r).includes('duplicate'), JSON.stringify(r.errors))
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: 共有の .d.ts がどれかの分割に無ければ失敗', async () => {
  const ctx = await prepareFake()
  try {
    editConfig(ctx.shardConfigs['e2e'], (j) => {
      j.files = j.files.filter((f) => !f.endsWith('global.d.ts'))
    })
    const r = await guardFake(ctx)
    assert.ok(kinds(r).includes('shared-missing'), JSON.stringify(r.errors))
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: 生成された構成ファイルが無い分割は失敗', async () => {
  const ctx = await prepareFake()
  try {
    rmSync(ctx.shardConfigs['unit-2'])
    const r = await guardFake(ctx)
    assert.ok(kinds(r).includes('config-missing'), JSON.stringify(r.errors))
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: 分割一覧（counts）と構成の一覧が一致しなければ失敗', async () => {
  const ctx = await prepareFake()
  try {
    const r = await guardFake(ctx, { counts: { app: 1, unit: 4 } })
    assert.ok(kinds(r).includes('shard-set-mismatch'), JSON.stringify(r.errors))
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: 基準の件数が下限を割れば失敗', async () => {
  const ctx = await prepareFake()
  try {
    const r = await guardFake(ctx, { minCounts: { total: 10, vue: 50, unit: 4, e2e: 1 } })
    assert.ok(kinds(r).includes('min-count'), JSON.stringify(r.errors))
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: 代表ファイルが基準に無い／想定の分割に無ければ失敗', async () => {
  const ctx = await prepareFake()
  try {
    let r = await guardFake(ctx, {
      representatives: { ...FAKE_REPRESENTATIVES, e2e: 'tests/e2e/missing.spec.ts' },
    })
    assert.ok(kinds(r).includes('representative'), JSON.stringify(r.errors))
    // 同居 spec が unit 分割でなく app 分割に入っていたら失敗
    r = await guardFake(ctx, {
      representatives: { ...FAKE_REPRESENTATIVES, colocatedSpec: 'app/composables/useBar.ts' },
    })
    assert.ok(kinds(r).includes('representative'), JSON.stringify(r.errors))
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

test('番人: .d.ts 以外の declare module / declare global を失敗にする（.d.ts とコメントは対象外）', async () => {
  const ctx = await prepareFake()
  try {
    write(
      ctx.root,
      'app/types/ok.d.ts',
      "export {}\ndeclare module 'x-ok' {\n  interface A { a: 1 }\n}\n",
    )
    write(
      ctx.root,
      'app/composables/commented.ts',
      '/**\n * declare module の説明\n * declare global {\n */\n// declare module "y"\nexport const c = 1\n',
    )
    write(
      ctx.root,
      'app/composables/augment.ts',
      "declare module 'primevue/toast' {\n  interface T { data?: unknown }\n}\nexport const d = 1\n",
    )
    write(
      ctx.root,
      'tests/e2e/win.spec.ts',
      'declare global {\n  interface Window { __x?: number }\n}\nexport {}\n',
    )
    write(
      ctx.root,
      'app/components/Aug.vue',
      '<script lang="ts">\nexport {}\ndeclare global { interface Window { __y?: number } }\n</script>\n<template><div /></template>\n',
    )
    const { listConfigFiles } = await loadGuard()
    const { writeShardConfigs } = await loadRun()
    const { files } = listConfigFiles(ctx.baseConfig, { root: ctx.root, toolchain: ctx.toolchain })
    ctx.shardConfigs = writeShardConfigs({
      root: ctx.root,
      outDir: join(ctx.root, 'gen'),
      baseConfig: ctx.baseConfig,
      files,
      counts: ctx.counts,
    })
    const r = await guardFake(ctx)
    const flagged = r.errors.filter((e) => e.kind === 'declare-outside-dts').flatMap((e) => e.files)
    assert.deepEqual(flagged.sort(), [
      'app/components/Aug.vue',
      'app/composables/augment.ts',
      'tests/e2e/win.spec.ts',
    ])
  } finally {
    rmSync(ctx.root, { recursive: true, force: true })
  }
})

// ---------------------------------------------------------------------------
// 子プロセス判定・集約・閾値（run.mjs）
// ---------------------------------------------------------------------------

test('子プロセス判定: exit 0 だけが成功', async () => {
  const { judgeChild } = await loadRun()
  assert.equal(judgeChild({ code: 0, signal: null, stderr: '' }).ok, true)
  const typeErr = judgeChild({ code: 2, signal: null, stderr: '' })
  assert.equal(typeErr.ok, false)
  assert.match(typeErr.cause, /2/)
})

test('子プロセス判定: シグナル終了（code=null）は失敗で、シグナル名を出す', async () => {
  const { judgeChild } = await loadRun()
  const r = judgeChild({ code: null, signal: 'SIGKILL', stderr: '' })
  assert.equal(r.ok, false)
  assert.match(r.cause, /SIGKILL/)
  const unknown = judgeChild({ code: null, signal: null, stderr: '' })
  assert.equal(unknown.ok, false)
})

test('子プロセス判定: ヒープ枯渇は OOM と判定する（シグナル・exit code どちらでも）', async () => {
  const { judgeChild } = await loadRun()
  const stderr =
    'FATAL ERROR: Reached heap limit Allocation failed - JavaScript heap out of memory\n'
  for (const exit of [
    { code: null, signal: 'SIGABRT' },
    { code: 134, signal: null },
  ]) {
    const r = judgeChild({ ...exit, stderr })
    assert.equal(r.ok, false)
    assert.match(r.cause, /OOM/)
  }
})

test('集約: 途中の分割が落ちても残りを流し、全体を非0にする', async () => {
  const { runShards, overallExitCode } = await loadRun()
  const called = []
  const results = await runShards(['app-1', 'unit-1', 'unit-2', 'e2e'], {
    jobs: 1,
    runOne: async (name) => {
      called.push(name)
      if (name === 'unit-1')
        return { shard: name, ok: false, cause: 'シグナル SIGKILL', level: 'ok' }
      if (name === 'unit-2') throw new Error('spawn に失敗')
      return { shard: name, ok: true, level: 'ok' }
    },
  })
  assert.deepEqual(called, ['app-1', 'unit-1', 'unit-2', 'e2e'])
  assert.deepEqual(
    results.map((r) => [r.shard, r.ok]),
    [
      ['app-1', true],
      ['unit-1', false],
      ['unit-2', false],
      ['e2e', true],
    ],
  )
  assert.equal(overallExitCode(results), 1)
  assert.equal(overallExitCode(results.filter((r) => r.ok)), 0)
})

test('集約: 並列（jobs=2）でも全分割を流し、結果は分割順で返す', async () => {
  const { runShards } = await loadRun()
  let running = 0
  let peak = 0
  const results = await runShards(['a', 'b', 'c', 'd'], {
    jobs: 2,
    runOne: async (name) => {
      running++
      peak = Math.max(peak, running)
      await new Promise((r) => setTimeout(r, name === 'a' ? 30 : 5))
      running--
      return { shard: name, ok: true, level: 'ok' }
    },
  })
  assert.deepEqual(
    results.map((r) => r.shard),
    ['a', 'b', 'c', 'd'],
  )
  assert.equal(peak, 2)
})

test('集約: 閾値で失敗した分割があれば全体を非0にする（warning は0のまま）', async () => {
  const { overallExitCode } = await loadRun()
  assert.equal(overallExitCode([{ shard: 'a', ok: true, level: 'warning' }]), 0)
  assert.equal(overallExitCode([{ shard: 'a', ok: true, level: 'fail' }]), 1)
})

test('閾値: 8192MB 上限の7割(5734MB)超で warning、9割(7373MB)超で失敗、取れないとき warning', async () => {
  const { evaluateMetrics, HEAP_MB, WARN_MB, FAIL_MB } = await loadRun()
  assert.equal(HEAP_MB, 8192)
  assert.equal(WARN_MB, 5734)
  assert.equal(FAIL_MB, 7373)
  assert.equal(evaluateMetrics({ maxLiveMB: 4000, maxRssMB: 5000 }).level, 'ok')
  assert.equal(evaluateMetrics({ maxLiveMB: 5734, maxRssMB: 7000 }).level, 'ok')
  assert.equal(evaluateMetrics({ maxLiveMB: 5735, maxRssMB: 7000 }).level, 'warning')
  assert.equal(evaluateMetrics({ maxLiveMB: 7373, maxRssMB: 8000 }).level, 'warning')
  assert.equal(evaluateMetrics({ maxLiveMB: 7374, maxRssMB: 8000 }).level, 'fail')
  const missing = evaluateMetrics({ maxLiveMB: null, maxRssMB: null })
  assert.equal(missing.level, 'warning')
  assert.ok(missing.messages.length > 0)
  // 閾値を下げると warning / 失敗に変わる
  assert.equal(
    evaluateMetrics({ maxLiveMB: 3000, maxRssMB: 4000 }, { warnMB: 2000, failMB: 7373 }).level,
    'warning',
  )
  assert.equal(
    evaluateMetrics({ maxLiveMB: 3000, maxRssMB: 4000 }, { warnMB: 1000, failMB: 2000 }).level,
    'fail',
  )
})

test('閾値: 既定より上げる上書きは拒否する', async () => {
  const { resolveLimits } = await loadRun()
  assert.deepEqual(resolveLimits({}), { heapMB: 8192, warnMB: 5734, failMB: 7373 })
  assert.deepEqual(resolveLimits({ TYPECHECK_WARN_MB: '1000', TYPECHECK_FAIL_MB: '2000' }), {
    heapMB: 8192,
    warnMB: 1000,
    failMB: 2000,
  })
  assert.throws(() => resolveLimits({ TYPECHECK_FAIL_MB: '9000' }))
  assert.throws(() => resolveLimits({ TYPECHECK_WARN_MB: '6000' }))
})

test('GC ログ: Mark-Compact 後の最大生存ヒープを取り出す（Scavenge は使わない）', async () => {
  const { summarizeGc } = await loadRun()
  const log = [
    '[28077:0x6f02000]       24 ms: Scavenge 5.1 (5.6) -> 4.5 (6.6) MB, pooled: 0 MB, 0.55 / 0.00 ms  (average mu = 1.000, current mu = 1.000) allocation failure; ',
    '[28077:0x6f02000]     1297 ms: Mark-Compact 145.5 (176.0) -> 116.8 (160.7) MB, pooled: 0 MB, 4.55 / 0.00 ms  (+ 1.7 ms in 0 steps since start of marking, biggest step 0.0 ms, walltime since start of marking 50 ms) (average mu = 0.994, current mu = 0.995) finalize incremental marking via stack guard; GC in old space requested',
    '[28077:0x6f02000]     4783 ms: Mark-Compact 508.7 (536.6) -> 445.3 (541.7) MB, pooled: 0 MB, 10.39 / 0.00 ms  (average mu = 0.996, current mu = 0.996) finalize incremental marking via stack guard; GC in old space requested',
    '[28077:0x6f02000]     5000 ms: Scavenge 900.0 (950.0) -> 890.0 (960.0) MB, pooled: 0 MB, 0.55 / 0.00 ms  allocation failure; ',
    'app/x.vue(1,1): error TS2322: Type ...',
  ].join('\n')
  const s = summarizeGc(log)
  assert.equal(s.markCompacts, 2)
  assert.equal(Math.round(s.maxLiveAfterMarkCompactMB), 445)
  assert.equal(Math.round(s.peakBeforeMB), 900)
  const none = summarizeGc('no gc lines here')
  assert.equal(none.maxLiveAfterMarkCompactMB, null)
})
