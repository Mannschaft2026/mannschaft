import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';
import { createHash } from 'node:crypto';
import { splitSingleLedgerForTest } from './test-support/task-list-split.mjs';

// CMP-261121-1114: Task-List PR Gate の merge queue（merge_group）対応の静的検査。
// merge_group 経路は別 workflow（task-list-pr-gate-merge-group.yml）に分離し、必須チェック名
// "Task-List PR Gate" を報告すること、信頼 base（merge_group.base_sha）の検査器だけを使うこと、
// 権限が contents: read のみであること、PR 側の task-list-pr-gate.yml が merge_group を持たないことを固定する。

const read = (name) => readFileSync(fileURLToPath(new URL('../.github/workflows/' + name, import.meta.url)), 'utf8').replace(/\r\n/g, '\n');
const mergeGroupWorkflow = read('task-list-pr-gate-merge-group.yml');
const prWorkflow = read('task-list-pr-gate.yml');

function topLevelBlock(workflow, key) {
  const lines = workflow.split('\n');
  const start = lines.findIndex((line) => line === key + ':');
  assert.notEqual(start, -1, key + ': ブロックが無い');
  const body = [];
  for (const line of lines.slice(start + 1)) {
    if (/^\S/.test(line)) break;
    body.push(line);
  }
  return body.join('\n');
}

function steps(workflow) {
  const jobs = topLevelBlock(workflow, 'jobs');
  const stepsAt = jobs.indexOf('\n    steps:\n');
  assert.notEqual(stepsAt, -1, 'steps が無い');
  return jobs.slice(stepsAt).split(/\n(?=      - name: )/).slice(1).map((block) => ({
    block,
    name: block.match(/^      - name: (.+)$/m)[1].trim(),
    if: block.match(/^        if: (.+)$/m)?.[1].trim() ?? null,
    uses: block.match(/^        uses: (.+)$/m)?.[1].trim() ?? null,
    ref: block.match(/^          ref: (.+)$/m)?.[1].trim() ?? null,
    path: block.match(/^          path: (.+)$/m)?.[1].trim() ?? null,
  }));
}

test('AC-1/2: merge_group 用 workflow は on: merge_group（checks_requested）だけで起動する', () => {
  assert.equal(topLevelBlock(mergeGroupWorkflow, 'on'), '  merge_group:\n    types: [checks_requested]\n');
});

test('AC-1/2: ジョブは1つで、名前は必須チェック名 "Task-List PR Gate"', () => {
  const jobs = topLevelBlock(mergeGroupWorkflow, 'jobs');
  const jobKeys = jobs.split('\n').filter((line) => /^  [A-Za-z0-9_-]+:$/.test(line));
  assert.equal(jobKeys.length, 1, jobKeys.join(','));
  assert.match(jobs, /^    name: Task-List PR Gate$/m);
  assert.doesNotMatch(jobs, /^    if:/m, 'ジョブ単位の if で skip させない');
  assert.doesNotMatch(jobs, /^    permissions:/m, '権限は workflow 単位の contents: read だけにする');
});

test('AC-12 / 3回目の検分 A: 権限は contents: read のみ（作者検査は撤去）、concurrency は github.ref ベース', () => {
  assert.equal(topLevelBlock(mergeGroupWorkflow, 'permissions'), '  contents: read\n');
  assert.doesNotMatch(mergeGroupWorkflow, /github-script|checkMergeGroupAuthors|pull-requests:/);
  assert.match(topLevelBlock(mergeGroupWorkflow, 'concurrency'), /^  group: \S*\$\{\{ github\.ref \}\}$/m);
});

test('AC-12 / 3回目の検分 A: 検査器は確定した main の先端（base_ref）から直下へ、台帳は base_sha と head_sha から別ディレクトリへ取得する', () => {
  const all = steps(mergeGroupWorkflow);
  for (const step of all) assert.equal(step.if, null, 'step 単位の if は不要: ' + step.name);
  const checkouts = all.filter((step) => /^actions\/checkout@/.test(step.uses ?? ''));
  assert.equal(checkouts.length, 3);
  const rootCheckouts = checkouts.filter((step) => step.path === null);
  assert.equal(rootCheckouts.length, 1, 'ワークスペース直下へ checkout するのは検査器（main の先端）の1回だけ');
  assert.match(rootCheckouts[0].ref, /^\$\{\{ github\.event\.merge_group\.base_ref \}\}$/, '未マージの先行 PR を含みうる base_sha ではなく、確定した main の先端から検査器を読む');
  for (const [key, path] of [['base_sha', '.merge-group-base'], ['head_sha', '.merge-group-head']]) {
    const data = checkouts.find((step) => new RegExp('merge_group\\.' + key).test(step.ref ?? ''));
    assert.ok(data, key + ' の取得が無い');
    assert.equal(data.path, path, key + ' はワークスペース直下へ checkout しない');
    // CMP-261124-1222 AC-6: 新配置の月別ファイル（docs/task-list/）と索引の両方を取得する（検査コードは取らない）
    assert.match(data.block, /sparse-checkout: \|\n\s+docs\/task-list\.md\n\s+docs\/task-list\/\n/);
    assert.match(data.block, /sparse-checkout-cone-mode: false/);
    assert.ok(checkouts.indexOf(rootCheckouts[0]) < checkouts.indexOf(data), '検査器を先に checkout する');
  }
  for (const step of checkouts) assert.match(step.block, /persist-credentials: false/);
  const run = all.find((step) => /node scripts\/task-list-structure-check\.mjs/.test(step.block));
  assert.ok(run, '検査器を実行していない');
  assert.ok(run.block.includes('node scripts/task-list-structure-check.mjs .merge-group-head/docs/task-list.md --base .merge-group-base'), run.block);
  assert.doesNotMatch(topLevelBlock(mergeGroupWorkflow, 'jobs'), /github-script|pull_request/, 'merge_group 経路で PR 本文・作者の検査を行わない');
});

test('CMP-261124-1222 ④: merge_group 経路は構造検査に加え、base_sha（ワークスペース直下）と group head で申告の連鎖・等式を検査する', () => {
  const run = steps(mergeGroupWorkflow).find((step) => /node scripts\/task-list-structure-check\.mjs/.test(step.block));
  assert.ok(run, '検査器を実行していない');
  assert.ok(run.block.includes('node scripts/task-list-structure-check.mjs .merge-group-head/docs/task-list.md --base .merge-group-base'), run.block);
});

// CMP-261203-1110: GitHub が public リポジトリでの pull_request_target を既定で止めたため、PR 側は
// 受付（on: pull_request・権限なし・コード実行なし）と、workflow_run で main の検査器を動かすゲートの2段構成にした。
const triggerWorkflow = read('task-list-pr-gate-trigger.yml');

test('CMP-261203-1110: 受付 workflow は pull_request（main・従来と同じ types）で起動し、権限なし・checkout もコード実行もしない', () => {
  assert.match(triggerWorkflow, /^name: Task-List PR Gate \(trigger\)$/m);
  assert.equal(topLevelBlock(triggerWorkflow, 'on'), '  pull_request:\n    branches: [main]\n    types: [opened, synchronize, reopened, ready_for_review, edited]\n');
  assert.match(triggerWorkflow, /^permissions: \{\}$/m);
  const jobs = topLevelBlock(triggerWorkflow, 'jobs');
  assert.doesNotMatch(jobs, /uses:/, 'action（checkout を含む）を使わない');
  assert.doesNotMatch(jobs, /^    name: Task-List PR Gate$/m, 'ジョブ名を必須チェック名と重ねない（合図だけの成功で必須チェックを満たさない）');
  assert.doesNotMatch(triggerWorkflow, /pull_request_target:|\$\{\{ github\.event\.pull_request\.(title|body|head)/, 'PR 由来の文字列を run に埋め込まない');
});

// 引用符なしのスカラー値の「 #」以降は YAML のコメントとして切り捨てられる（PR #5193 の受付 run が
// `... for PR #${PR_NUMBER}.` の途中で切れ、bash が unexpected EOF で落ちた）。ブロックスカラー（| >）の中身は対象外。
function truncatedPlainScalars(workflow) {
  const found = [];
  let blockIndent = null;
  workflow.split('\n').forEach((line, index) => {
    const indent = line.match(/^ */)[0].length;
    if (blockIndent !== null) {
      if (line.trim() === '' || indent > blockIndent) return;
      blockIndent = null;
    }
    if (/^\s*#/.test(line) || line.trim() === '') return;
    const m = line.match(/^(\s*)(?:- )?[A-Za-z0-9_.-]+:(?: (.*))?$/);
    if (!m || m[2] === undefined) return;
    const value = m[2];
    if (/^[|>][-+0-9]*\s*(?:#.*)?$/.test(value)) { blockIndent = indent; return; }
    if (/^["'[{]/.test(value)) return;
    if (/ #/.test(value)) found.push(`${index + 1}: ${line.trim()}`);
  });
  return found;
}

test('PR #5193: Task-List PR Gate の workflow は、引用符なしの値に「 #」を含めない（コメントとして切り捨てられる）', () => {
  for (const [name, workflow] of [['task-list-pr-gate-trigger.yml', triggerWorkflow], ['task-list-pr-gate.yml', prWorkflow], ['task-list-pr-gate-merge-group.yml', mergeGroupWorkflow]]) {
    assert.deepEqual(truncatedPlainScalars(workflow), [], name);
  }
  // 検出器自体の確認: 切れる形を検出し、ブロック形式・引用符付きは検出しない
  assert.equal(truncatedPlainScalars('    steps:\n      - run: echo "PR #${N}."\n').length, 1);
  assert.deepEqual(truncatedPlainScalars('        run: |\n          echo "PR #${N}."\n        env: x\n'), []);
  assert.deepEqual(truncatedPlainScalars('        name: "PR #1"\n'), []);
  // 受付の run は echo の文字列が閉じた形で最後まで残っている
  const run = triggerWorkflow.split('\n').slice(triggerWorkflow.split('\n').findIndex((l) => /^        run: \|$/.test(l)) + 1);
  assert.match(run[0], /^          echo "[^"]*PR #\$\{PR_NUMBER\}\."$/);
});

// PR #6190（2026-12-23）: 古い head の受付が新しい head の受付より後に完了し、古い head のゲート起動が
// 新しい head の検査を取り消して、最新 head に必須チェックが付かなかった。group の式を実際に評価して挙動を固定する。
function concurrencyGroup(github) {
  const group = topLevelBlock(prWorkflow, 'concurrency').match(/^  group: (.+)$/m)?.[1];
  assert.ok(group, 'concurrency.group が無い');
  // `a || b || c` のプロパティ参照だけを解釈する。欠けた値は空扱いで次の項へ進む。
  return group.replace(/\$\{\{(.+?)\}\}/g, (_, expression) => {
    for (const term of expression.split('||').map((part) => part.trim())) {
      assert.match(term, /^github(\.[A-Za-z_]+|\[\d+\])+$/, '評価できない式: ' + term);
      const value = term.replace(/\[(\d+)\]/g, '.$1').split('.').slice(1).reduce((object, key) => object?.[key], github);
      if (value) return String(value);
    }
    return '';
  });
}

// cancel-in-progress: true の模擬。起動順に並べた列を受け取り、同じ group の先行起動を取り消して生き残りを返す。
function survivingRuns(runs) {
  const running = new Map();
  for (const run of runs) running.set(concurrencyGroup(run.github), run);
  return [...running.values()].map((run) => run.id);
}

const workflowRun = (id, headSha, pullNumbers) => ({
  id,
  github: { ref: 'refs/heads/main', event: { workflow_run: { head_sha: headSha, pull_requests: pullNumbers.map((number) => ({ number })) } } },
});

test('PR #6190: 古い head の受付が後に完了しても、新しい head の検査を取り消さない', () => {
  const survivors = survivingRuns([
    workflowRun('new-head', 'c86f0e96'.padEnd(40, '0'), [6190]),
    workflowRun('old-head', 'd0f24871'.padEnd(40, '0'), [6190]),
  ]);
  assert.ok(survivors.includes('new-head'), '新しい head の起動が古い head の起動に取り消された: ' + survivors.join(','));
});

test('PR #6190: 同じ head の再評価は pull_requests の有無に依らず同じ group になり、後の起動だけが残る', () => {
  const sha = 'c86f0e96'.padEnd(40, '0');
  for (const [first, second] of [[[6190], []], [[], [6190]], [[6190], [6190]]]) {
    assert.deepEqual(survivingRuns([workflowRun('first', sha, first), workflowRun('second', sha, second)]), ['second'],
      `pull_requests=${JSON.stringify(first)} -> ${JSON.stringify(second)}`);
  }
});

test('PR #6190: workflow_dispatch は head_sha が無いので github.ref の group になる', () => {
  assert.equal(concurrencyGroup({ ref: 'refs/heads/main', event: {} }), 'task-list-pr-gate-refs/heads/main');
});

test('CMP-261203-1110: PR 側ゲートは workflow_run（受付の completed）と workflow_dispatch だけで起動し、pull_request_target と merge_group を持たない', () => {
  const on = topLevelBlock(prWorkflow, 'on');
  assert.doesNotMatch(prWorkflow, /merge_group/);
  assert.doesNotMatch(prWorkflow, /pull_request_target:/);
  assert.equal(on, '  workflow_run:\n    workflows: ["Task-List PR Gate (trigger)"]\n    types: [completed]\n  workflow_dispatch:\n');
  assert.equal(topLevelBlock(prWorkflow, 'permissions'), '  contents: read\n  actions: read\n  checks: read\n  pull-requests: read\n  statuses: write\n');
  const concurrency = topLevelBlock(prWorkflow, 'concurrency');
  assert.match(concurrency, /^  group: task-list-pr-gate-\$\{\{ github\.event\.workflow_run\.head_sha \|\| github\.ref \}\}$/m);
  assert.match(concurrency, /^  cancel-in-progress: true$/m);
});

test('CMP-261203-1110: 検査器は main（github.sha）だけから checkout し、ジョブ名は必須チェック名と重ねない', () => {
  const checkouts = steps(prWorkflow).filter((step) => /^actions\/checkout@/.test(step.uses ?? ''));
  assert.equal(checkouts.length, 1);
  assert.equal(checkouts[0].ref, '${{ github.sha }}');
  assert.match(checkouts[0].block, /persist-credentials: false/);
  const jobs = topLevelBlock(prWorkflow, 'jobs');
  assert.doesNotMatch(jobs, /^    name: Task-List PR Gate$/m, 'workflow_run のジョブのチェックランは main の SHA に付く。必須チェック名と重ねない');
  assert.match(jobs, /^    name: Task-List PR Gate \(evaluate\)$/m);
  // CMP-261226-0135: 受付のジョブのチェックランは PR の head に付く。必須チェック名と同じだと、合図だけの成功が必須チェックを満たしてしまう。
  assert.deepEqual([...topLevelBlock(triggerWorkflow, 'jobs').matchAll(/^    name: (.+)$/gm)].map((match) => match[1]), ['Task-List PR Gate trigger']);
  assert.doesNotMatch(prWorkflow, /ref: \$\{\{ (steps\.|github\.event\.)/, 'PR の head も PR の base も checkout しない（main の github.sha だけ）');
});

test('CMP-261226-0135: 必須チェック "Task-List PR Gate" は commit status で PR の head に立て（pending）、always() で結果を報告する。チェックランは作らない', () => {
  const all = steps(prWorkflow);
  const names = all.map((step) => step.name);
  assert.deepEqual(names, ['Fetch latest pull request', 'Report pending status', 'Checkout trusted base', 'Validate registration and completion evidence', 'Report result status']);
  // GITHUB_TOKEN で作ったチェックランは付き先の check suite を選べず、受付の古い run の suite ごと隠れる（PR #6348）。
  assert.doesNotMatch(prWorkflow, /checks\s*\.\s*(create|update)|\/check-runs/, 'チェックランを作る・更新する呼び出しを持たない');
  const start = all.find((step) => step.name === 'Report pending status');
  assert.match(start.block, /^        id: start$/m);
  assert.match(start.block, /HEAD_SHA: \$\{\{ steps\.latest\.outputs\.head_sha \}\}/);
  const report = all.find((step) => step.name === 'Report result status');
  assert.equal(report.if, "always() && github.event_name == 'workflow_run' && steps.latest.outputs.stale != 'true'");
  assert.match(report.block, /PENDING_STATUS_ID: \$\{\{ steps\.start\.outputs\.status_id \}\}/);
  assert.match(report.block, /HEAD_SHA: \$\{\{ steps\.latest\.outputs\.head_sha \|\| github\.event\.workflow_run\.head_sha \}\}/);
  assert.match(report.block, /VALIDATE_OUTCOME: \$\{\{ steps\.validate\.outcome \}\}/);
  assert.match(report.block, /FAILURE: \$\{\{ steps\.validate\.outputs\.failure \|\| steps\.latest\.outputs\.error \}\}/);
  assert.match(report.block, /JOB_STATUS: \$\{\{ job\.status \}\}/);
  assert.match(all.find((step) => step.name === 'Validate registration and completion evidence').block, /^        id: validate$/m);
});

// ---------------------------------------------------------------------------
// CMP-261124-1222 AC-5: PR 側 gate の script を Contents API のモックで実際に走らせ、台帳の両配置で
// 「実装 PR は base で登録済み・実装中」を判定すること、取得失敗を空にしないことを確かめる。
// ---------------------------------------------------------------------------

function stepScript(name) {
  const block = steps(prWorkflow).find((step) => step.name === name)?.block;
  assert.ok(block, 'ステップが無い: ' + name);
  const lines = block.split('\n');
  const start = lines.findIndex((line) => line === '          script: |');
  assert.notEqual(start, -1, 'github-script の script ブロックが無い: ' + name);
  const body = [];
  for (const line of lines.slice(start + 1)) {
    if (line.trim() !== '' && !line.startsWith('            ')) break;
    body.push(line.slice(12));
  }
  return body.join('\n');
}
const gateScript = () => stepScript('Validate registration and completion evidence');
const fetchScript = () => stepScript('Fetch latest pull request');

const headerRow = '| ID | 戦役 | 状態 | 依存 | 完了条件 | 証拠(PR/テスト) | 台帳 |\n|---|---|---|---|---|---|---|';
const ledgerOf = (...rows) => '# 台帳\n\n' + headerRow + '\n' + rows.map(([id, state]) => '| ' + id + ' | 戦役 | ' + state + ' | — | 条件 | 証拠 | ledger |').join('\n') + '\n';

// 台帳の取得は GraphQL（Tree entries を1参照1回）。refs の各キー（base・head・ancestor・main）ごとに台帳の files を差し替えられる。
const SHA = { base: 'b'.repeat(40), head: 'e'.repeat(40), ancestor: 'c'.repeat(40), main: 'main' };
const LEDGER_PATH = /^docs\/task-list(?:\.md$|\/)/;

function treeEntriesOf(files, dir) {
  const prefix = dir + '/';
  const names = [...new Set(Object.keys(files).filter((p) => p.startsWith(prefix)).map((p) => p.slice(prefix.length).split('/')[0]))].sort();
  return names.map((name) => {
    const path = prefix + name;
    if (Object.prototype.hasOwnProperty.call(files, path)) return { name, type: 'blob', oid: blobOf(files[path], path).oid, object: blobOf(files[path], path) };
    return { name, type: 'tree', oid: 'tree:' + path, object: { __typename: 'Tree', entries: treeEntriesOf(files, path) } };
  });
}
function blobOf(text, path) {
  return { __typename: 'Blob', oid: createHash('sha1').update('blob ' + text).digest('hex'), text, isTruncated: false, isBinary: false, byteSize: Buffer.byteLength(text) };
}
function graphqlTreeResponse(files) {
  const hasDir = Object.keys(files).some((p) => p.startsWith('docs/task-list/'));
  return {
    repository: {
      commit: { __typename: 'Commit', oid: 'x'.repeat(40) },
      index: Object.prototype.hasOwnProperty.call(files, 'docs/task-list.md') ? blobOf(files['docs/task-list.md'], 'docs/task-list.md') : null,
      dir: hasDir ? { __typename: 'Tree', entries: treeEntriesOf(files, 'docs/task-list') } : null,
    },
  };
}

async function runGate({ files, refs = {}, title = '実装 CMP-261201-0000', failGraphql = false, latest = {}, latestSequence = null, refSha = SHA.head, base = {}, author = { login: 'someone', type: 'User' }, prFiles = [{ filename: 'scripts/x.mjs', status: 'modified' }], headContents = {}, pullRequests = [{ number: 1, base: { ref: 'main', repo: { name: 'r', url: 'https://api.github.com/repos/o/r' } } }], associated = [], byBranch = [], runEvent = 'pull_request', runHeadSha = SHA.head }) {
  const repoRoot = fileURLToPath(new URL('../', import.meta.url));
  const previous = process.cwd();
  process.chdir(repoRoot);
  const failed = [];
  const infos = [];
  const outputs = {};
  const calls = { graphql: 0, ledgerContents: 0, getBlob: 0 };
  let listFilesCalled = 0;
  let getCalls = 0;
  const lookups = { associated: 0, byBranch: 0 };
  const filesAt = (ref) => {
    const key = Object.keys(SHA).find((k) => SHA[k] === ref);
    if (!key) throw new Error('mock: 未知の ref ' + ref);
    return refs[key] ?? files;
  };
  const notFound = () => Object.assign(new Error('Not Found'), { status: 404 });
  const latestOf = (overrides) => ({ number: 1, title, body: '', created_at: '2026-11-25T00:00:00Z', changed_files: prFiles.length, user: author, base: { sha: SHA.base, ref: 'main', repo: { full_name: 'o/r' }, ...base }, ...overrides, head: { sha: SHA.head, ref: 'feature/x', repo: { name: 'r', owner: { login: 'o' } }, ...overrides?.head } });
  const github = {
    paginate: async (fn, params) => (await fn(params)).data,
    graphql: async (query, variables) => {
      calls.graphql++;
      if (failGraphql) throw Object.assign(new Error('Server Error'), { status: 502 });
      assert.match(query, /entries/);
      assert.equal(variables.index, variables.commit + ':docs/task-list.md');
      assert.equal(variables.dir, variables.commit + ':docs/task-list');
      return graphqlTreeResponse(filesAt(variables.commit));
    },
    rest: {
      git: {
        getRef: async () => ({ data: { object: { sha: refSha } } }),
        getBlob: async () => { calls.getBlob++; throw new Error('mock: getBlob は使わない'); },
      },
      pulls: {
        get: async () => {
          const overrides = latestSequence ? latestSequence[Math.min(getCalls, latestSequence.length - 1)] : latest;
          getCalls++;
          return { data: latestOf(overrides) };
        },
        listFiles: async () => { listFilesCalled++; return { data: prFiles }; },
        list: async (params) => { lookups.byBranch++; assert.equal(params.head, 'o:feature/x'); return { data: byBranch }; } },
      repos: {
        listPullRequestsAssociatedWithCommit: async (params) => { lookups.associated++; assert.equal(params.commit_sha, runHeadSha); return { data: associated }; },
        compareCommitsWithBasehead: async () => ({ data: { merge_base_commit: { sha: SHA.ancestor } } }),
        getContent: async ({ path, ref }) => {
          if (LEDGER_PATH.test(path)) calls.ledgerContents++;
          const source = ref === SHA.head ? { ...filesAt(ref), ...headContents } : filesAt(ref);
          if (Object.prototype.hasOwnProperty.call(source, path)) {
            return { data: { type: 'file', encoding: 'base64', content: Buffer.from(source[path], 'utf8').toString('base64'), sha: 's' } };
          }
          throw notFound();
        },
      },
    },
  };
  const context = {
    eventName: 'workflow_run',
    ref: 'refs/heads/main',
    repo: { owner: 'o', repo: 'r' },
    // workflow_run のペイロードは PR の本文を持たない（題名・本文は pulls.get で取り直す）。fork の PR では pull_requests が空になる。
    payload: { workflow_run: { event: runEvent, head_sha: runHeadSha, head_branch: 'feature/x', head_repository: { name: 'r', owner: { login: 'o' } }, pull_requests: pullRequests } },
  };
  const core = { info: (m) => infos.push(m), notice: (m) => infos.push(m), warning: (m) => infos.push(m), error: (m) => failed.push(m), setFailed: (m) => failed.push(m), setOutput: (k, v) => { outputs[k] = v; } };
  const AsyncFunction = Object.getPrototypeOf(async () => {}).constructor;
  const realSetTimeout = globalThis.setTimeout;
  globalThis.setTimeout = (fn) => realSetTimeout(fn, 0); // 反映待ちの 10 秒は実時間で待たない
  try {
    await new AsyncFunction('github', 'context', 'core', 'require', fetchScript())(github, context, core, createRequire(import.meta.url));
    if (outputs.stale === 'true') return { failed, infos, listFilesCalled, outputs, getCalls, calls, lookups };
    process.env.LATEST_PULL = outputs.pull;
    await new AsyncFunction('github', 'context', 'core', 'require', gateScript())(github, context, core, createRequire(import.meta.url));
    return { failed, infos, listFilesCalled, outputs, getCalls, calls, lookups };
  } finally {
    delete process.env.LATEST_PULL;
    globalThis.setTimeout = realSetTimeout;
    process.chdir(previous);
  }
}

const oldLayout = (...rows) => ({ 'docs/task-list.md': ledgerOf(...rows) });
const newLayout = (...rows) => splitSingleLedgerForTest(ledgerOf(...rows));

for (const [name, layout] of [['旧配置', oldLayout], ['新配置', newLayout]]) {
  test('AC-5: ' + name + ' の base で実装中の CMP-ID を持つ実装 PR は合格', async () => {
    const files = layout(['CMP-003', '完了'], ['CMP-261130-2359', '完了'], ['CMP-261201-0000', 'P4 実装中']);
    if (name === '新配置') assert.ok(files['docs/task-list/2026-12.md'].includes('CMP-261201-0000'));
    const { failed, infos } = await runGate({ files });
    assert.deepEqual(failed, []);
    assert.ok(infos.some((m) => /CMP-261201-0000 is registered as 実装中/.test(m)), infos.join('\n'));
  });

  test('AC-5: ' + name + ' の base に未登録・実装中でない CMP-ID は不合格', async () => {
    await assert.rejects(runGate({ files: layout(['CMP-261130-2359', 'P4 実装中']) }), /CMP-261201-0000 must appear exactly once/);
    await assert.rejects(runGate({ files: layout(['CMP-261201-0000', 'P4 未着手']) }), /must be registered as 実装中/);
  });
}

test('AC-5: 台帳取得（GraphQL）の 5xx は不在とみなさず例外にする', async () => {
  const files = newLayout(['CMP-261201-0000', 'P4 実装中']);
  await assert.rejects(runGate({ files, failGraphql: true }), /could not be read from base.*不在とは扱わない.*Server Error/);
});

test('AC-5: 索引が無い・行が0件の台帳は例外にする（0件は赤）', async () => {
  await assert.rejects(runGate({ files: { 'docs/task-list.md': '# 台帳\n' } }), /1件も読めなかった/);
  await assert.rejects(runGate({ files: {} }), /存在しない/);
});

test('AC-5: PR 側 gate は信頼 base の scripts/task-list-ledger.mjs だけを読み、head を checkout しない', () => {
  const script = gateScript();
  assert.match(script, /path\.join\(process\.cwd\(\), 'scripts', 'task-list-ledger\.mjs'\)/);
  assert.match(script, /createGraphqlLedgerSource\(/);
  assert.match(script, /path\.join\(process\.cwd\(\), 'scripts', 'task-list-pr-gate\.mjs'\)/);
  assert.doesNotMatch(script, /readContent\('docs\/task-list\.md'/, '台帳の単一ファイル読みを残さない');
  assert.doesNotMatch(script, /listContentDir/, '台帳を Contents API でディレクトリ単位に読まない（GraphQL の Tree entries で一括取得）');
  assert.match(script, /ledgerLibPathInBase = 'scripts\/task-list-ledger\.mjs'/);
  assert.match(script, /file\.previous_filename === ledgerLibPathInBase/);
  const checkouts = steps(prWorkflow).filter((step) => /^actions\/checkout@/.test(step.uses ?? ''));
  assert.equal(checkouts.length, 1);
  assert.doesNotMatch(prWorkflow, /pull_request\.head\.(sha|ref) \}\}/);
});

// CMP-261124-1222 AC-10: rerun は古いペイロードではなく最新の PR（title/body/base.sha）で判定し、head のずれた run は判定しない。
test('AC-10: ペイロードの題名が古くても、最新の PR の題名の CMP-ID で判定する', async () => {
  const files = oldLayout(['CMP-261201-0000', 'P4 実装中']);
  const { failed, infos } = await runGate({ files, title: '実装 CMP-261201-0000' });
  assert.deepEqual(failed, []);
  assert.ok(infos.some((m) => /CMP-261201-0000 is registered as 実装中/.test(m)), infos.join('\n'));
});

test('AC-10: ペイロードの head が古い run（ブランチ ref がさらに新しい commit）は判定せず notice で成功終了する', async () => {
  const files = oldLayout(['CMP-261201-0000', 'P4 未着手']); // 判定すれば赤になる台帳
  const { failed, infos, listFilesCalled, outputs } = await runGate({ files, latest: { head: { sha: 'f'.repeat(40) } }, refSha: 'f'.repeat(40) });
  assert.deepEqual(failed, []);
  assert.equal(listFilesCalled, 0, '判定処理に進んでいない');
  assert.equal(outputs.stale, 'true');
  assert.ok(infos.some((m) => /stale/.test(m)), infos.join('\n'));
});

test('AC-10: API の反映遅れ（ref は payload の head のまま）は上限付きで取り直し、反映後に判定する', async () => {
  const files = oldLayout(['CMP-261201-0000', 'P4 実装中']);
  const lag = { head: { sha: 'o'.repeat(40) } };
  const { failed, infos, getCalls, outputs } = await runGate({ files, latestSequence: [lag, lag, {}] });
  assert.equal(getCalls, 3);
  assert.notEqual(outputs.stale, 'true');
  assert.deepEqual(failed, []);
  assert.ok(infos.some((m) => /CMP-261201-0000 is registered as 実装中/.test(m)), infos.join('\n'));
});

test('AC-10: 反映遅れが上限まで続けば成功にせず失敗させる（検査されないまま緑にしない）', async () => {
  const files = oldLayout(['CMP-261201-0000', 'P4 未着手']);
  await assert.rejects(runGate({ files, latest: { head: { sha: 'o'.repeat(40) } } }), /kept returning a different head/);
});

test('AC-10: 最新の PR の base がこの repo の main でなければ、検査コードを取得する前に失敗させる', async () => {
  const files = oldLayout(['CMP-261201-0000', 'P4 実装中']);
  await assert.rejects(runGate({ files, base: { ref: 'unreviewed-branch' } }), /base must be main/);
  await assert.rejects(runGate({ files, base: { repo: { full_name: 'evil/r' } } }), /base must be main/);
  const all = steps(prWorkflow);
  assert.ok(all.findIndex((step) => step.name === 'Fetch latest pull request') < all.findIndex((step) => step.name === 'Checkout trusted base'));
  assert.match(all.find((step) => step.name === 'Validate registration and completion evidence').block, /if: steps\.latest\.outputs\.stale != 'true'/);
});

test('AC-10: 最初のステップで pulls.get して最新の PR を取る。checkout は main（github.sha）で、ペイロードの値で checkout しない', () => {
  const all = steps(prWorkflow);
  const names = all.map((step) => step.name);
  assert.ok(names.indexOf('Fetch latest pull request') < names.indexOf('Checkout trusted base'));
  assert.match(all[0].block, /pulls\.get/);
  assert.match(all[0].block, /git\.getRef/);
  assert.doesNotMatch(prWorkflow, /pull_request\.base\.sha/);
  assert.match(gateScript(), /process\.env\.LATEST_PULL/);
  assert.doesNotMatch(gateScript(), /context\.payload\.pull_request/, '判定はペイロードではなく取り直した PR で行う');
});

// CMP-261203-1110: workflow_run からの対象 PR の特定・古い起動の扱い・結果の報告。
test('CMP-261203-1110: workflow_run.pull_requests の PR 番号で pulls.get し、ペイロード以外の照会はしない', async () => {
  const files = oldLayout(['CMP-261201-0000', 'P4 実装中']);
  const { failed, outputs, lookups } = await runGate({ files });
  assert.deepEqual(failed, []);
  assert.equal(outputs.number, '1');
  assert.equal(outputs.head_sha, SHA.head);
  assert.deepEqual(lookups, { associated: 0, byBranch: 0 });
});

test('CMP-261203-1110: pull_requests が空（fork の PR）なら head_sha に関連付いた PR を API で引く', async () => {
  const files = oldLayout(['CMP-261201-0000', 'P4 実装中']);
  const associated = [
    { number: 9, state: 'closed', head: { sha: SHA.head }, base: { ref: 'main', repo: { full_name: 'o/r' } } },
    { number: 1, state: 'open', head: { sha: SHA.head }, base: { ref: 'main', repo: { full_name: 'o/r' } } },
  ];
  const { failed, infos, outputs, lookups } = await runGate({ files, pullRequests: [], associated });
  assert.deepEqual(failed, []);
  assert.equal(outputs.number, '1');
  assert.deepEqual(lookups, { associated: 1, byBranch: 0 });
  assert.ok(infos.some((m) => /CMP-261201-0000 is registered as 実装中/.test(m)), infos.join('\n'));
});

test('CMP-261203-1110: 関連付けでも見つからなければ head ブランチの open PR を引き、head_sha が一致するものだけを対象にする', async () => {
  const files = oldLayout(['CMP-261201-0000', 'P4 実装中']);
  const byBranch = [{ number: 1, head: { sha: SHA.head }, base: { ref: 'main', repo: { full_name: 'o/r' } } }];
  const { failed, outputs, lookups } = await runGate({ files, pullRequests: [], byBranch });
  assert.deepEqual(failed, []);
  assert.equal(outputs.number, '1');
  assert.deepEqual(lookups, { associated: 1, byBranch: 1 });
  const moved = await runGate({ files, pullRequests: [], byBranch: [{ number: 1, head: { sha: 'f'.repeat(40) }, base: { ref: 'main', repo: { full_name: 'o/r' } } }] });
  assert.equal(moved.outputs.stale, 'true', 'head_sha が一致しない PR は対象にしない');
});

test('CMP-261203-1110: 別 repo（fork 側）の PR 番号はペイロードにあっても使わない', async () => {
  const files = oldLayout(['CMP-261201-0000', 'P4 実装中']);
  const pullRequests = [{ number: 7, base: { ref: 'main', repo: { name: 'r', url: 'https://api.github.com/repos/fork/r' } } }];
  const { outputs, lookups, getCalls } = await runGate({ files, pullRequests });
  assert.equal(outputs.stale, 'true');
  assert.equal(getCalls, 0);
  assert.deepEqual(lookups, { associated: 1, byBranch: 1 });
});

test('CMP-261203-1110: 対象 PR が無い（閉じた・head が進んだ）起動は何もせず終える（status を投稿しない）', async () => {
  const files = oldLayout(['CMP-261201-0000', 'P4 未着手']);
  const { failed, infos, outputs, listFilesCalled } = await runGate({ files, pullRequests: [] });
  assert.deepEqual(failed, []);
  assert.equal(outputs.stale, 'true');
  assert.equal(listFilesCalled, 0);
  assert.ok(infos.some((m) => /nothing to check/.test(m)), infos.join('\n'));
  assert.equal(steps(prWorkflow).find((step) => step.name === 'Report pending status').if, "github.event_name == 'workflow_run' && steps.latest.outputs.stale != 'true'");
  // status を投稿する2つのステップの if を実際に評価し、古い起動では always() でも動かないことを確かめる。
  const runs = (name, stale) => new Function('github', 'steps', 'always', 'return ' + steps(prWorkflow).find((step) => step.name === name).if)(
    { event_name: 'workflow_run' }, { latest: { outputs: { stale } } }, () => true);
  for (const name of ['Report pending status', 'Report result status']) {
    assert.equal(runs(name, outputs.stale), false, name);
    assert.equal(runs(name, undefined), true, name);
  }
});

test('CMP-261203-1110: pull_request 以外から来た起動・PR が複数に当たる起動は失敗させ、理由を出力 error に残す', async () => {
  const files = oldLayout(['CMP-261201-0000', 'P4 実装中']);
  await assert.rejects(runGate({ files, runEvent: 'push' }), /must come from a pull_request event/);
  const both = [1, 2].map((number) => ({ number, base: { ref: 'main', repo: { name: 'r', url: 'https://api.github.com/repos/o/r' } } }));
  await assert.rejects(runGate({ files, pullRequests: both }), /ambiguous/);
});

test('CMP-261203-1110: 検査の不合格と例外は出力 failure に理由を残す（報告ステップが要約に載せる）', async () => {
  const outputsOf = async (options) => {
    const repoRoot = fileURLToPath(new URL('../', import.meta.url));
    const previous = process.cwd();
    process.chdir(repoRoot);
    const outputs = {};
    const core = { info() {}, notice() {}, warning() {}, error() {}, setFailed() {}, setOutput: (k, v) => { outputs[k] = v; } };
    const AsyncFunction = Object.getPrototypeOf(async () => {}).constructor;
    process.env.LATEST_PULL = JSON.stringify(options.pull);
    try {
      await new AsyncFunction('github', 'context', 'core', 'require', gateScript())(options.github, { eventName: 'workflow_run', ref: 'refs/heads/main', repo: { owner: 'o', repo: 'r' }, payload: {} }, core, createRequire(import.meta.url));
      return { outputs, error: null };
    } catch (error) {
      return { outputs, error };
    } finally {
      delete process.env.LATEST_PULL;
      process.chdir(previous);
    }
  };
  const pull = { number: 1, title: 't', body: '', created_at: '2026-11-25T00:00:00Z', changed_files: 1, user: null, base: { sha: SHA.base, ref: 'main' }, head: { sha: SHA.head } };
  const broken = await outputsOf({ pull, github: { graphql: async () => ({}), paginate: async () => { throw new Error('listFiles unavailable'); }, rest: { pulls: { listFiles() {} } } } });
  assert.match(broken.error?.message ?? '', /listFiles unavailable/, '例外は握りつぶさず再送出する');
  assert.match(broken.outputs.failure, /検査中に例外が起きた: listFiles unavailable/);
});

// CMP-261226-0135: commit status の報告。GitHub 側の status の列（新しい id が後）を模す。rest に checks は無いので、チェックランの API を呼べば落ちる。
function statusApi(posted = [], order = []) {
  return { rest: { repos: { createCommitStatus: async (params) => {
    order.push('status');
    const id = posted.length + 1;
    posted.push({ id, ...params });
    return { data: { id } };
  } } } };
}

async function runStatusStep(name, env, { runId = 42, posted = [], order = [], summaryError = null } = {}) {
  const context = { serverUrl: 'https://github.com', runId, repo: { owner: 'o', repo: 'r' } };
  const outputs = {};
  let written = '';
  const summary = {
    addRaw(text) { written += text; return summary; },
    addEOL() { written += '\n'; return summary; },
    async write() { order.push('summary'); if (summaryError) throw summaryError; return summary; },
  };
  const core = { info() {}, setFailed() {}, setOutput: (k, v) => { outputs[k] = v; }, summary };
  const keys = ['PENDING_STATUS_ID', 'HEAD_SHA', 'PULL_NUMBER', 'VALIDATE_OUTCOME', 'FAILURE', 'JOB_STATUS'];
  const saved = Object.fromEntries(keys.map((k) => [k, process.env[k]]));
  for (const k of keys) { if (env[k] === undefined) delete process.env[k]; else process.env[k] = env[k]; }
  try {
    const AsyncFunction = Object.getPrototypeOf(async () => {}).constructor;
    await new AsyncFunction('github', 'context', 'core', stepScript(name))(statusApi(posted, order), context, core);
    return { posted, outputs, summary: written, order };
  } finally {
    for (const k of keys) { if (saved[k] === undefined) delete process.env[k]; else process.env[k] = saved[k]; }
  }
}
const runStart = (env, options) => runStatusStep('Report pending status', env, options);
const runReport = (env, options) => runStatusStep('Report result status', env, options);
const RESULT = { PENDING_STATUS_ID: '77', HEAD_SHA: SHA.head, PULL_NUMBER: '1', VALIDATE_OUTCOME: 'success', JOB_STATUS: 'success' };
const FAILED = { ...RESULT, VALIDATE_OUTCOME: 'failure', JOB_STATUS: 'failure' };

test('CMP-261226-0135: 報告ステップは検査の成否を "Task-List PR Gate" の commit status へ success / failure で書き、理由の全文を job summary に残す', async () => {
  const ok = await runReport(RESULT);
  assert.equal(ok.posted.length, 1);
  assert.equal(ok.posted[0].context, 'Task-List PR Gate');
  assert.equal(ok.posted[0].sha, SHA.head);
  assert.equal(ok.posted[0].state, 'success');
  assert.equal(ok.posted[0].target_url, 'https://github.com/o/r/actions/runs/42');
  assert.match(ok.posted[0].description, /PR #1.*合格/);
  assert.match(ok.summary, /PR #1.*合格[\s\S]*actions\/runs\/42/);

  const ng = await runReport({ ...FAILED, FAILURE: 'Code PR must contain exactly one CMP-ID' });
  assert.equal(ng.posted.length, 1);
  assert.equal(ng.posted[0].state, 'failure');
  assert.match(ng.posted[0].description, /Code PR must contain exactly one CMP-ID/);
  assert.match(ng.summary, /Code PR must contain exactly one CMP-ID/);
});

test('CMP-261226-0135: 状態の対応表。success になるのは「取り消しでなく検査ステップが success」だけ', async () => {
  for (const jobStatus of ['success', 'failure', 'cancelled']) {
    for (const outcome of ['success', 'failure', 'cancelled', 'skipped', '', undefined]) {
      for (const pendingId of ['77', undefined]) {
        const { posted } = await runReport({ ...RESULT, PENDING_STATUS_ID: pendingId, VALIDATE_OUTCOME: outcome, JOB_STATUS: jobStatus });
        const expected = jobStatus === 'cancelled' ? (pendingId ? ['error'] : []) : [outcome === 'success' ? 'success' : 'failure'];
        assert.deepEqual(posted.map((status) => status.state), expected, JSON.stringify({ jobStatus, outcome, pendingId }));
      }
    }
  }
});

test('CMP-261203-1110: 検査ステップが走らなかった（PR の特定・checkout の失敗）場合も成功にせず failure を報告する', async () => {
  const skipped = await runReport({ ...RESULT, VALIDATE_OUTCOME: 'skipped', JOB_STATUS: 'failure' });
  assert.equal(skipped.posted[0].state, 'failure');
  assert.match(skipped.posted[0].description, /outcome: skipped/);
  // pending を立てる前に PR の特定で失敗した場合も、起動時の head_sha に failure を投稿する。
  const early = await runReport({ HEAD_SHA: SHA.head, VALIDATE_OUTCOME: '', FAILURE: '対象 PR を確定できなかった: ambiguous', JOB_STATUS: 'failure' });
  assert.equal(early.posted.length, 1);
  assert.equal(early.posted[0].context, 'Task-List PR Gate');
  assert.equal(early.posted[0].sha, SHA.head);
  assert.equal(early.posted[0].state, 'failure');
  assert.match(early.posted[0].description, /ambiguous/);
  assert.match(early.summary, /ambiguous/);
  // 有効な head SHA が無ければ、投稿先が無いので例外にする（黙って終えない）。
  for (const HEAD_SHA of [undefined, '', 'main', 'e'.repeat(39)]) {
    const posted = [];
    await assert.rejects(runReport({ ...FAILED, HEAD_SHA }, { posted }), /No valid head SHA/);
    assert.deepEqual(posted, []);
  }
});

test('CMP-261203-1110: 取り消された起動は立てた pending を error で閉じ、立てる前なら何も投稿しない（成功扱いにしない）', async () => {
  const cancelled = await runReport({ ...RESULT, VALIDATE_OUTCOME: 'cancelled', JOB_STATUS: 'cancelled' });
  assert.deepEqual(cancelled.posted.map((status) => status.state), ['error']);
  assert.match(cancelled.posted[0].description, /取り消/);
  assert.deepEqual((await runReport({ HEAD_SHA: SHA.head, VALIDATE_OUTCOME: '', JOB_STATUS: 'cancelled' })).posted, []);
});

test('CMP-261226-0135: description は140文字以内。改行は空白へ、超過は末尾を…で切り、サロゲートペアを割らない', async () => {
  const describe = async (FAILURE) => (await runReport({ ...FAILED, FAILURE })).posted[0].description;
  const prefix = (await describe('x')).slice(0, -1);
  assert.ok(prefix.length > 0 && prefix.length < 40, prefix);
  const reasonFor = (total) => 'a'.repeat(total - prefix.length);
  for (const total of [139, 140]) assert.equal(await describe(reasonFor(total)), prefix + reasonFor(total), String(total));
  const cut = await describe(reasonFor(141));
  assert.equal(cut, prefix + reasonFor(139) + '…');
  assert.equal(cut.length, 140);
  // 絵文字（2コード単位）がちょうど切れ目にまたがる場合は、絵文字ごと落とす。
  const emoji = '\u{1F600}';
  assert.equal(await describe(reasonFor(138) + emoji), prefix + reasonFor(138) + emoji, 'ちょうど140なら切らない');
  assert.equal(await describe(reasonFor(138) + emoji + 'b'), prefix + reasonFor(138) + '…');
  assert.equal(await describe(reasonFor(137) + emoji + 'bb'), prefix + reasonFor(137) + emoji + '…');
  assert.equal(await describe('1行目\r\n2行目\n\n3行目'), prefix + '1行目 2行目 3行目');
  // 理由が空・空白だけでも報告は成功し、空でない説明になる。
  for (const reason of [undefined, '', ' \n ']) {
    const description = await describe(reason);
    assert.ok(description.length > prefix.length && description.length <= 140, JSON.stringify(reason));
    assert.match(description, /outcome: failure/);
  }
});

test('CMP-261226-0135: job summary は理由の全文を HTML エスケープして書く。status の投稿が先で、summary の失敗でも status は残り、失敗は握りつぶさない', async () => {
  const reason = 'x'.repeat(500) + '\n</pre><img src="https://example.com/a.png" onerror=\'a\'> & 末尾';
  const { summary, order } = await runReport({ ...FAILED, FAILURE: reason });
  assert.deepEqual(order, ['status', 'summary']);
  assert.ok(summary.includes('x'.repeat(500) + '\n&lt;/pre&gt;&lt;img src=&quot;https://example.com/a.png&quot; onerror=&#39;a&#39;&gt; &amp; 末尾'), summary);
  assert.doesNotMatch(summary, /<img/);
  const posted = [];
  await assert.rejects(runReport({ ...FAILED, FAILURE: 'x' }, { posted, summaryError: new Error('summary unavailable') }), /summary unavailable/);
  assert.deepEqual(posted.map((status) => status.state), ['failure']);
});

// 1回の起動（開始 → 報告）を模す。報告は開始ステップの出力 status_id を受け取る。
async function runOnce(posted, runId, result) {
  const { outputs } = await runStart({ HEAD_SHA: SHA.head, PULL_NUMBER: '1' }, { posted, runId });
  await runReport({ ...RESULT, PENDING_STATUS_ID: outputs.status_id, ...result }, { posted, runId });
}
const latestState = (posted) => posted.filter((status) => status.context === 'Task-List PR Gate' && status.sha === SHA.head).at(-1)?.state;

test('CMP-261226-0135: 開始と報告は同じ head・context・target_url に書き、開始は pending', async () => {
  const posted = [];
  await runOnce(posted, 42, {});
  assert.deepEqual(posted.map((status) => status.state), ['pending', 'success']);
  for (const key of ['owner', 'repo', 'sha', 'context', 'target_url']) assert.equal(posted[0][key], posted[1][key], key);
  assert.equal(posted[0].sha, SHA.head);
  assert.equal(posted[0].context, 'Task-List PR Gate');
  assert.equal(posted[0].target_url, 'https://github.com/o/r/actions/runs/42');
  assert.ok(posted[0].description.length > 0 && posted[0].description.length <= 140);
});

test('CMP-261226-0135 回帰（PR #6348）: 同じ head で受付が2回動いても（失敗 → 説明文の更新 → 成功）、最新の status が success になる', async () => {
  const posted = [];
  await runOnce(posted, 1, { VALIDATE_OUTCOME: 'failure', JOB_STATUS: 'failure', FAILURE: 'found 0' });
  assert.equal(latestState(posted), 'failure');
  await runStart({ HEAD_SHA: SHA.head, PULL_NUMBER: '1' }, { posted, runId: 2 });
  assert.equal(latestState(posted), 'pending', '再評価の間は合格にしない');
  await runReport({ ...RESULT, PENDING_STATUS_ID: '3' }, { posted, runId: 2 });
  assert.equal(latestState(posted), 'success');
  // 逆順（成功 → 失敗）なら、古い成功を残さない。
  await runOnce(posted, 3, { VALIDATE_OUTCOME: 'failure', JOB_STATUS: 'failure', FAILURE: 'found 0' });
  assert.equal(latestState(posted), 'failure');
  // 取り消し → 後の起動（concurrency により、前の起動が error を書き終えてから始まる）でも最後は後の起動の結果になる。
  await runOnce(posted, 4, { VALIDATE_OUTCOME: 'cancelled', JOB_STATUS: 'cancelled' });
  assert.equal(latestState(posted), 'error');
  await runOnce(posted, 5, {});
  assert.equal(latestState(posted), 'success');
});

async function runBackfill({ pulls, checks = {}, statuses = {}, ref = 'refs/heads/main', failFor = null }) {
  const posted = [];
  const failed = [];
  const list = (source) => async (params) => ({ data: source[params.ref] ?? [] });
  const github = {
    paginate: async (fn, params) => (await fn(params)).data,
    rest: {
      pulls: { list: async () => ({ data: pulls }) },
      checks: { listForRef: list(checks) },
      repos: {
        listCommitStatusesForRef: list(statuses),
        createCommitStatus: async (params) => {
          if (params.sha === failFor) throw new Error('unavailable');
          posted.push(params);
          return { data: { id: posted.length } };
        },
      },
    },
  };
  const core = { info() {}, notice() {}, warning() {}, error() {}, setOutput() {}, setFailed: (m) => failed.push(m) };
  const AsyncFunction = Object.getPrototypeOf(async () => {}).constructor;
  await new AsyncFunction('github', 'context', 'core', 'require', gateScript())(github,
    { eventName: 'workflow_dispatch', ref, serverUrl: 'https://github.com', runId: 42, repo: { owner: 'o', repo: 'r' }, payload: {} }, core, createRequire(import.meta.url));
  return { posted, failed };
}

test('CMP-261226-0135: legacy backfill も commit status で書き、成功のチェックランか最新 status が success の PR は飛ばす', async () => {
  const legacy = (number) => ({ number, created_at: '2026-10-01T00:00:00Z', head: { sha: String(number).repeat(40) } });
  const pulls = [1, 2, 3, 4, 5, 6].map(legacy).concat({ ...legacy(7), created_at: '2026-10-08T00:00:00Z' });
  const sha = (number) => legacy(number).head.sha;
  const status = (id, state, context = 'Task-List PR Gate') => ({ id, state, context, created_at: '2026-10-09T00:00:00Z' });
  const options = {
    pulls,
    checks: { [sha(2)]: [{ name: 'Task-List PR Gate', conclusion: 'success' }], [sha(6)]: [{ name: 'Task-List PR Gate', conclusion: 'failure' }] },
    // 3 は最新が success（飛ばす）。4 は古い success の後に failure（書く）。5 は別 context の success だけ（書く）。並び順には頼らない。
    statuses: { [sha(3)]: [status(1, 'failure'), status(2, 'success')], [sha(4)]: [status(1, 'success'), status(2, 'failure')], [sha(5)]: [status(1, 'success', 'other')] },
  };
  const { posted, failed } = await runBackfill(options);
  assert.deepEqual(failed, []);
  assert.deepEqual(posted.map((item) => item.sha), [1, 4, 5, 6].map(sha));
  for (const item of posted) {
    assert.equal(item.context, 'Task-List PR Gate');
    assert.equal(item.state, 'success');
    assert.equal(item.target_url, 'https://github.com/o/r/actions/runs/42');
    assert.ok(item.description.length > 0 && item.description.length <= 140);
  }
  const broken = await runBackfill({ ...options, failFor: sha(4) });
  assert.deepEqual(broken.posted.map((item) => item.sha), [1, 5, 6].map(sha), '1件の失敗で残りを止めない');
  assert.equal(broken.failed.length, 1);
  const branch = await runBackfill({ ...options, ref: 'refs/heads/x' });
  assert.deepEqual(branch.posted, []);
  assert.equal(branch.failed.length, 1);
});

// ---------------------------------------------------------------------------
// CMP-261124-1222 ④ 段1c: PR ゲートの台帳取得（GraphQL 一括）・仮想 head の等式と連鎖・実効台帳での登録／完了証拠の判定。
// ---------------------------------------------------------------------------

const CH = 'docs/task-list/changes/';
const chMeta = (op, id, b) => '<!-- ledger-change v1 op=' + op + ' id=' + id + ' base=' + b + ' -->';
const rowHash = (line) => 'sha256:' + createHash('sha256').update(line.replace(/\r/g, ''), 'utf8').digest('hex');
const chAdd = (line, id) => chMeta('add', id, 'none') + '\n' + line + '\n';
const chUpd = (from, to, id) => chMeta('update', id, rowHash(from)) + '\n' + to + '\n';
const chName = (id, t, r = '000001') => CH + id + '--' + t + '--' + r + '.md';
const R = (id, state, evidence = '証拠') => '| ' + id + ' | 戦役 | ' + state + ' | — | 条件 | ' + evidence + ' | ledger |';
const IDXT = '# 台帳（索引）\n\n前置き。\n';
const HT = '| ID | 戦役 | 状態 | 依存 | 完了条件 | 証拠(PR/テスト) | 台帳 |\n|---|---|---|---|---|---|---|';
const month = (...rows) => '# 2026-11\n\n' + HT + '\n' + rows.join('\n') + '\n';
const T = 'CMP-261124-1222';
const P = 'CMP-261101-0000';
const A0 = R(T, 'P2 実装中');
const B0 = R(T, 'P2 実装中（④着手）');
const C0 = R(T, 'P2 実装中（別系統）');
const ledgerFiles = (rows, changes = {}) => ({ 'docs/task-list.md': IDXT, 'docs/task-list/2026-11.md': month(...rows), ...changes });
const docsOnly = (...names) => names.map((filename) => ({ filename, status: 'added' }));
const BOT = { login: 'mannschaft-ledger-bot[bot]', type: 'Bot' };

test('性能: 台帳取得の API 呼び出し数は申告の件数に依らない（GraphQL 1参照1回・Contents API で台帳を読まない）', async () => {
  const counts = [];
  for (const n of [0, 3, 60]) {
    const changes = {};
    for (let i = 0; i < n; i++) {
      const id = 'CMP-2611' + String(10 + (i % 18)).padStart(2, '0') + '-' + String(1000 + i).padStart(4, '0');
      changes[chName(id, '20261127T0100' + String(i % 60).padStart(2, '0') + 'Z', String(100000 + i))] = chAdd(R(id, 'P3 未着手'), id);
    }
    const base = ledgerFiles([A0]);
    const head = ledgerFiles([A0], changes);
    const { failed, calls } = await runGate({ files: base, refs: { head }, title: '実装 ' + T, prFiles: docsOnly(...Object.keys(changes), 'scripts/x.mjs') });
    assert.deepEqual(failed, [], 'n=' + n);
    assert.equal(calls.ledgerContents, 0, 'Contents API で台帳を読まない');
    counts.push(calls.graphql);
  }
  assert.deepEqual(counts, [counts[0], counts[0], counts[0]], '件数で呼び出し数が変わらない: ' + counts.join(','));
  assert.ok(counts[0] <= 4, '参照は base・head・分岐点・base.ref の4つまで: ' + counts[0]);
});

test('AC-8: 申告だけで実装中になった CMP（base の月別は未着手）でコード PR の登録規則が通る', async () => {
  const before = R(T, 'P4 未着手');
  const after = R(T, 'P4 実装中');
  const files = ledgerFiles([before], { [chName(T, '20261127T010000Z')]: chUpd(before, after, T) });
  const { failed, infos } = await runGate({ files, title: '実装 ' + T });
  assert.deepEqual(failed, []);
  assert.ok(infos.some((m) => m.includes(T + ' is registered as 実装中')), infos.join('\n'));
  // 対照: 申告が無ければ未着手のままで赤
  await assert.rejects(runGate({ files: ledgerFiles([before]), title: '実装 ' + T }), /must be registered as 実装中/);
});

test('AC-6（PR 側・人）: 申告の改変は赤', async () => {
  const n = chName(T, '20261127T010000Z');
  const base = ledgerFiles([A0], { [n]: chUpd(A0, B0, T) });
  const head = ledgerFiles([A0], { [n]: chUpd(A0, C0, T) });
  const { failed } = await runGate({ files: base, refs: { head }, title: '実装 ' + T, prFiles: docsOnly(n) });
  assert.ok(failed.some((m) => /change-modified/.test(m)), failed.join('\n'));
});

test('AC-6（PR 側・人）: 畳み込みでない申告の削除は赤', async () => {
  const n = chName(T, '20261127T010000Z');
  const base = ledgerFiles([A0], { [n]: chUpd(A0, B0, T) });
  const head = ledgerFiles([A0]);
  const { failed } = await runGate({ files: base, refs: { head }, prFiles: docsOnly(n) });
  assert.ok(failed.some((m) => /change-deleted/.test(m)), failed.join('\n'));
});

test('AC-6（PR 側・bot）: bot でも不正な畳み込み（申告を消したのに月別へ反映しない）は赤', async () => {
  const n = chName(T, '20261127T010000Z');
  const base = ledgerFiles([A0], { [n]: chUpd(A0, B0, T) });
  const head = ledgerFiles([A0]);
  const { failed } = await runGate({ files: base, refs: { head }, author: BOT, prFiles: docsOnly(n) });
  assert.ok(failed.some((m) => /change-deleted/.test(m)), failed.join('\n'));
});

test('AC-6（PR 側・bot）: bot の正しい畳み込みは緑で、警告も出さない', async () => {
  const n = chName(T, '20261127T010000Z');
  const base = ledgerFiles([P, A0].map((x) => (x === P ? R(P, '完了') : x)), { [n]: chUpd(A0, B0, T) });
  const head = ledgerFiles([R(P, '完了'), B0]);
  const { failed, infos } = await runGate({ files: base, refs: { head }, author: BOT, prFiles: docsOnly(n, 'docs/task-list/2026-11.md') });
  assert.deepEqual(failed, []);
  assert.ok(!infos.some((m) => /direct-edit|でない/.test(m)), infos.join('\n'));
  assert.ok(infos.some((m) => /畳み込み|fold/.test(m)), infos.join('\n'));
});

test('AC-6 / P2-4（PR 側・人・施行後）: 月別ファイルの直接編集は赤で、申告 CLI（add / update）と自動修復を案内する', async () => {
  const base = ledgerFiles([A0]);
  const head = ledgerFiles([B0]);
  const { failed } = await runGate({ files: base, refs: { head }, prFiles: docsOnly('docs/task-list/2026-11.md') });
  const text = failed.join('\n');
  assert.match(text, /direct-edit/);
  assert.ok(text.includes('someone') && text.includes('mannschaft-ledger-bot[bot]'), text);
  assert.match(text, /node scripts\/task-list-ledger\.mjs add/);
  assert.match(text, /node scripts\/task-list-ledger\.mjs update/);
  assert.match(text, /自動修復/);
});

// ---------------------------------------------------------------------------
// AC-6 の表（施行後）: 違反種別 × PR 側 / merge_group 側 × 人 / bot の各セルを独立に試す。
// merge_group 側（3回目の検分 A・殿の判断）: 作者は見ず、等式・連鎖だけで判定する（人／bot 共通）。行の中身を変える直接編集は等式で赤、
// 人の申告削除は PR 側で赤。merge_group で作者を見ないと通るのは行の並べ替え・前文の編集だけで、行順は意味を持たない（P1-2）ため無害。
// ---------------------------------------------------------------------------

const AC6_CHANGE = chName(T, '20261127T010000Z');
const AC6_CELLS = [
  // [種別, base の台帳, head の台帳, PR 側の期待（人）, PR 側の期待（bot）, merge_group 側の期待, 赤の識別子]
  ['月別ファイルの直接編集', ledgerFiles([A0]), ledgerFiles([B0]), 'red', 'red', 'red', /direct-edit/],
  ['申告の改変', ledgerFiles([A0], { [AC6_CHANGE]: chUpd(A0, B0, T) }), ledgerFiles([A0], { [AC6_CHANGE]: chUpd(A0, C0, T) }), 'red', 'red', 'red', /change-modified/],
  ['畳み込みでない申告の削除', ledgerFiles([A0], { [AC6_CHANGE]: chUpd(A0, B0, T) }), ledgerFiles([A0]), 'red', 'red', 'red', /change-deleted/],
  ['不正な畳み込み（申告を消し、月別へ別の内容を書く）', ledgerFiles([A0], { [AC6_CHANGE]: chUpd(A0, B0, T) }), ledgerFiles([C0]), 'red', 'red', 'red', /change-deleted/],
  ['正しい畳み込み（人は PR 側で赤）', ledgerFiles([A0], { [AC6_CHANGE]: chUpd(A0, B0, T) }), ledgerFiles([B0]), 'red', 'green', 'green', /change-deleted/],
  ['実効台帳が変わらない月別編集（行の並べ替え）', ledgerFiles([R(P, '完了'), A0]), ledgerFiles([A0, R(P, '完了')]), 'red', 'green', 'green', /direct-edit/],
];

for (const [kind, baseFiles, headFiles, human, bot, , marker] of AC6_CELLS) {
  for (const [who, author, expected] of [['人', { login: 'someone', type: 'User' }, human], ['bot', BOT, bot]]) {
    test('AC-6 表（PR 側・' + who + '）: ' + kind + ' は' + (expected === 'red' ? '赤' : '緑'), async () => {
      const prFiles = docsOnly(...new Set([...Object.keys(baseFiles), ...Object.keys(headFiles)].filter((p) => baseFiles[p] !== headFiles[p])));
      const { failed, infos } = await runGate({ files: baseFiles, refs: { head: headFiles }, author, prFiles });
      if (expected === 'red') assert.ok(failed.some((m) => marker.test(m)), failed.join('\n'));
      else {
        assert.deepEqual(failed, []);
        assert.ok(!infos.some((m) => /direct-edit/.test(m)), infos.join('\n'));
      }
    });
  }
}

/**
 * merge_group workflow の検査コマンドを一時ワークスペースで実際に走らせる。検査器は checkerRoot（既定はこの作業木＝新しい検査器）の
 * scripts/ から読み、データは .merge-group-base（base_sha の台帳）と .merge-group-head（group head の台帳）に置く。
 */
function runMergeGroupCheck(baseFiles, headFiles, { checkerRoot = fileURLToPath(new URL('../', import.meta.url)) } = {}) {
  const run = steps(mergeGroupWorkflow).find((step) => /node scripts\/task-list-structure-check\.mjs/.test(step.block));
  const command = run.block.match(/node (scripts\/task-list-structure-check\.mjs [^\n]+)/)[1].trim().split(/\s+/);
  const workspace = mkdtempSync(join(tmpdir(), 'task-list-mg-'));
  try {
    for (const [dir, files] of [['.merge-group-base', baseFiles], ['.merge-group-head', headFiles]]) {
      for (const [p, c] of Object.entries(files)) { const full = join(workspace, dir, p); mkdirSync(dirname(full), { recursive: true }); writeFileSync(full, c); }
    }
    return spawnSync(process.execPath, [join(checkerRoot, command[0]), ...command.slice(1)], { cwd: workspace, encoding: 'utf8' });
  } finally {
    rmSync(workspace, { recursive: true, force: true });
  }
}

for (const [kind, baseFiles, headFiles, , , expected, marker] of AC6_CELLS) {
  test('AC-6 表（merge_group 側・人／bot 共通）: ' + kind + ' は' + (expected === 'red' ? '赤' : '緑') + '（作者は見ず、等式・連鎖だけで判定）', () => {
    const r = runMergeGroupCheck(baseFiles, headFiles);
    if (expected === 'red') {
      assert.equal(r.status, 1, r.stdout + r.stderr);
      assert.match(r.stderr, marker);
    } else {
      assert.equal(r.status, 0, r.stdout + r.stderr);
      assert.doesNotMatch(r.stdout + r.stderr, /direct-edit/);
    }
  });
}

test('3回目の検分 A: merge_group では人の並べ替えは緑・行の追加/更新の直接編集は赤・申告削除を伴う正しい畳み込み形（人）は PR 側で赤済み', async () => {
  // 行の並べ替え（行順は意味を持たない P1-2）は merge_group では緑（作者を見ないので人でも通るが無害）
  assert.equal(runMergeGroupCheck(ledgerFiles([R(P, '完了'), A0]), ledgerFiles([A0, R(P, '完了')])).status, 0);
  // 行の更新・追加の直接編集は merge_group でも赤
  const upd = runMergeGroupCheck(ledgerFiles([A0]), ledgerFiles([B0]));
  assert.equal(upd.status, 1);
  assert.match(upd.stderr, /direct-edit/);
  const added = runMergeGroupCheck(ledgerFiles([A0]), ledgerFiles([A0, R('CMP-261128-0100', 'P3 未着手')]));
  assert.equal(added.status, 1);
  assert.match(added.stderr, /direct-edit/);
  // 人の「正しい畳み込み形」（申告を消して月別へ反映）は merge_group では緑だが、PR 側で作者が bot でないので赤（queue に入らない）
  const base = ledgerFiles([A0], { [AC6_CHANGE]: chUpd(A0, B0, T) });
  const head = ledgerFiles([B0]);
  assert.equal(runMergeGroupCheck(base, head).status, 0);
  const { failed } = await runGate({ files: base, refs: { head }, prFiles: docsOnly(AC6_CHANGE, 'docs/task-list/2026-11.md') });
  assert.ok(failed.some((m) => /change-deleted/.test(m) && m.includes('mannschaft-ledger-bot[bot]')), failed.join('\n'));
});

test('3回目の検分 A（移行互換）: 新しい merge_group workflow は、段3 の関数を持たない旧 base の検査器（#5000 の世代）でも動く', (t) => {
  const repoRoot = fileURLToPath(new URL('../', import.meta.url));
  const candidates = ['origin/feature/cmp-261124-1222-ledger-change-gate', 'origin/main'];
  const ref = candidates.find((r) => spawnSync('git', ['cat-file', '-e', r + ':scripts/task-list-structure-check.mjs'], { cwd: repoRoot }).status === 0
    && spawnSync('git', ['grep', '-q', 'checkVirtualHead', r, '--', 'scripts/task-list-structure-check.mjs'], { cwd: repoRoot }).status === 0);
  if (!ref) return t.skip('旧 base の検査器（--base 対応の task-list-structure-check.mjs）を持つ ref が手元に無い（浅い clone）');
  const old = mkdtempSync(join(tmpdir(), 'task-list-old-checker-'));
  try {
    mkdirSync(join(old, 'scripts'), { recursive: true });
    const listed = spawnSync('git', ['ls-tree', '--name-only', ref, 'scripts/'], { cwd: repoRoot, encoding: 'utf8' }).stdout.split('\n').filter((p) => /^scripts\/task-list-[^/]+\.mjs$/.test(p) && !p.endsWith('.test.mjs'));
    for (const p of listed) writeFileSync(join(old, p), spawnSync('git', ['show', ref + ':' + p], { cwd: repoRoot, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 }).stdout);
    // 申告の追加だけは緑、申告の改変は赤（旧検査器でも等式・連鎖は効く）
    const ok = runMergeGroupCheck(ledgerFiles([A0]), ledgerFiles([A0], { [AC6_CHANGE]: chUpd(A0, B0, T) }), { checkerRoot: old });
    assert.equal(ok.status, 0, ref + ': ' + ok.stdout + ok.stderr);
    const bad = runMergeGroupCheck(ledgerFiles([A0], { [AC6_CHANGE]: chUpd(A0, B0, T) }), ledgerFiles([A0], { [AC6_CHANGE]: chUpd(A0, C0, T) }), { checkerRoot: old });
    assert.equal(bad.status, 1, ref + ': ' + bad.stdout + bad.stderr);
    assert.match(bad.stderr, /change-modified/);
  } finally { rmSync(old, { recursive: true, force: true }); }
});

test('AC-6（merge_group 側）: 申告の追加だけの group は緑（施行後も申告は通る）', () => {
  const r = runMergeGroupCheck(ledgerFiles([A0]), ledgerFiles([A0], { [AC6_CHANGE]: chUpd(A0, B0, T) }));
  assert.equal(r.status, 0, r.stdout + r.stderr);
});

test('AC-6（merge_group 側）: workflow は直接編集を許す互換フラグ（--allow-direct-edit）を付けない（施行）', () => {
  const run = steps(mergeGroupWorkflow).find((step) => /node scripts\/task-list-structure-check\.mjs/.test(step.block));
  assert.doesNotMatch(run.block, /--allow-direct-edit/);
  assert.doesNotMatch(prWorkflow, /enforceDirectEdit:\s*false/);
});
test('AC-6（PR 側・人）: 人の畳み込み（等式は正しいが作者が bot でない申告の削除）は赤', async () => {
  const n = chName(T, '20261127T010000Z');
  const base = ledgerFiles([A0], { [n]: chUpd(A0, B0, T) });
  const head = ledgerFiles([B0]);
  const { failed } = await runGate({ files: base, refs: { head }, prFiles: docsOnly(n, 'docs/task-list/2026-11.md') });
  assert.ok(failed.some((m) => /change-deleted/.test(m) && m.includes('mannschaft-ledger-bot[bot]')), failed.join('\n'));
});

test('AC-6a: main だけで add・update・畳み込みが進んだ、台帳を触らない古い PR は緑', async () => {
  const ancestor = ledgerFiles([A0]);
  const id2 = 'CMP-261127-0900';
  const base = ledgerFiles([B0], { [chName(id2, '20261127T090000Z')]: chAdd(R(id2, 'P3 実装中'), id2), [chName(T, '20261127T100000Z')]: chUpd(B0, C0, T) });
  const { failed } = await runGate({ files: base, refs: { head: ancestor, ancestor }, title: '実装 ' + id2 });
  assert.deepEqual(failed, []);
});

test('AC-6b: 同じ行を main と競合して更新した古い PR は赤（仮想マージで fork）', async () => {
  const ancestor = ledgerFiles([A0]);
  const base = ledgerFiles([A0], { [chName(T, '20261127T090000Z', '111111')]: chUpd(A0, B0, T) });
  const head = ledgerFiles([A0], { [chName(T, '20261127T100000Z', '222222')]: chUpd(A0, C0, T) });
  const { failed } = await runGate({ files: base, refs: { head, ancestor }, prFiles: docsOnly(chName(T, '20261127T100000Z', '222222')) });
  assert.ok(failed.some((m) => /fork/.test(m)), failed.join('\n'));
});

test('AC-7: 古い枝の PR の base 不一致申告（main で既に畳み込まれた行を古い版から更新）は仮想マージで赤（孤児）', async () => {
  const ancestor = ledgerFiles([A0]);
  const base = ledgerFiles([B0]);
  const n = chName(T, '20261127T100000Z');
  const head = ledgerFiles([A0], { [n]: chUpd(A0, C0, T) });
  const { failed } = await runGate({ files: base, refs: { head, ancestor }, prFiles: docsOnly(n) });
  assert.ok(failed.some((m) => /孤児|orphan/.test(m)), failed.join('\n'));
});

test('AC-7: 対照: 同じ申告でも base の最新行から作れば緑', async () => {
  const ancestor = ledgerFiles([A0]);
  const base = ledgerFiles([B0]);
  const n = chName(T, '20261127T100000Z');
  const head = ledgerFiles([A0], { [n]: chUpd(B0, C0, T) });
  // 分岐点では B0 が無いので PR 系列内では孤児だが、連鎖は仮想マージで判定する（台帳は PR の差分＝申告の追加だけ）
  const { failed } = await runGate({ files: base, refs: { head, ancestor }, prFiles: docsOnly(n) });
  assert.deepEqual(failed.filter((m) => /fork|孤児|orphan|重複/.test(m)), []);
});

test('AC-9: 完了 update 申告は証拠 JSON 無しで赤', async () => {
  const done = R(T, '完了', '[証拠](../evidence/' + T + '.json)');
  const n = chName(T, '20261127T100000Z');
  const base = ledgerFiles([A0]);
  const head = ledgerFiles([A0], { [n]: chUpd(A0, done, T) });
  await assert.rejects(runGate({ files: base, refs: { head }, prFiles: docsOnly(n) }), /証拠JSONが空または不正/);
});

test('AC-9: 畳み込み PR では証拠の選定が0件（完了済みの申告を月別へ移すだけ）', async () => {
  const done = R(T, '完了', '[証拠](../evidence/' + T + '.json)');
  const n = chName(T, '20261127T100000Z');
  const base = ledgerFiles([A0], { [n]: chUpd(A0, done, T) });
  const head = ledgerFiles([done]);
  const { failed, infos } = await runGate({ files: base, refs: { head }, author: BOT, prFiles: docsOnly(n, 'docs/task-list/2026-11.md') });
  assert.deepEqual(failed, []);
  assert.ok(infos.some((m) => /validated for 0 changed\/new completion proof/.test(m)), infos.join('\n'));
});

test('AC-10: 最新 PR の作者（user）を取得ステップの出力に含める（bot 判定に使う）', async () => {
  const { outputs } = await runGate({ files: ledgerFiles([R('CMP-261201-0000', 'P4 実装中')]) });
  assert.deepEqual(JSON.parse(outputs.pull).user, { login: 'someone', type: 'User' });
});

test('検分 P1: 古い枝が最新 base の行から作った完了 update 申告は、仮想 head で完了遷移を拾い証拠 JSON 無しで赤', async () => {
  const done = R(T, '完了', '[証拠](../evidence/' + T + '.json)');
  const n = chName(T, '20261127T100000Z');
  const ancestor = ledgerFiles([A0]);
  const base = ledgerFiles([B0]);
  const head = ledgerFiles([A0], { [n]: chUpd(B0, done, T) });
  await assert.rejects(runGate({ files: base, refs: { head, ancestor }, prFiles: docsOnly(n) }), /証拠JSONが空または不正/);
});

test('検分 P1 / 施行後: 月別の直接編集による完了遷移は赤（段3 からは証拠検査より前に direct-edit で止まる）', async () => {
  const done = R(T, '完了', '[証拠](../evidence/' + T + '.json)');
  const { failed } = await runGate({ files: ledgerFiles([A0]), refs: { head: ledgerFiles([done]) }, prFiles: docsOnly('docs/task-list/2026-11.md') });
  assert.ok(failed.some((m) => /direct-edit/.test(m)), failed.join('\n'));
});

for (const [label, extra] of [
  ['.md 以外（changes/readme.txt）', { [CH + 'readme.txt']: 'x' }],
  ['不正な名前', { [CH + 'bad-name.md']: 'x' }],
  ['ネスト', { [chName(T, '20261127T010000Z') + '/x.md']: 'x' }],
]) {
  test('検分 P2: reader の問題（' + label + '）は赤', async () => {
    const base = ledgerFiles([A0]);
    const head = ledgerFiles([A0], extra);
    const { failed } = await runGate({ files: base, refs: { head }, prFiles: docsOnly(...Object.keys(extra)) });
    assert.ok(failed.length > 0, label + ' で緑になった');
  });
}
