import test from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync, readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  isWorkflowPermissionRejection,
  selectCandidates,
  processPullRequest,
  countRecentFixes,
  pendingMergeability,
  createGitOps,
  ensureTextMergeAttribute,
  FIX_MARKER,
  ABORT_AFTER_DISABLE_MARKER,
  FIX_COMMIT_TRAILER,
  LEDGER_PATH,
  isLedgerPath,
} from './task-list-conflict-autofix.mjs';
import { newFileSkeleton, readLedger } from './task-list-ledger.mjs';
import { checkTaskListStructure, checkVirtualHead } from './task-list-structure-check.mjs';
import { createHash } from 'node:crypto';

// CMP-261124-1222: 台帳だけで衝突している PR・旧手順の PR を直して push する自動修復の試験（8回目の検分以降 union は使わない）。
// gh / git は ops を差し替えてモックし、マージ・変換の挙動は実際の git（一時リポジトリ）で確かめる。

const NOW = new Date('2026-11-24T12:00:00Z');
const header = '| ID | 戦役 | 状態 | 依存 | 完了条件 | 証拠(PR/テスト) | 台帳 |\n|---|---|---|---|---|---|---|';
const row = (id, state = 'P3 未着手') => '| ' + id + ' | 戦役 | ' + state + ' | — | 条件 | 証拠 | ledger |';
const ledger = (...rows) => '# 台帳\n\n' + header + '\n' + rows.join('\n') + '\n';

/** push 直前に取り直す PR の状態（既定は一覧と同じ: head 不変・queue 外・予約は一覧のまま）。 */
const liveState = (p) => ({ headRefOid: p.headRefOid, isInMergeQueue: false, autoMergeEnabled: p.autoMergeRequest != null, baseRefName: p.baseRefName, headRefName: p.headRefName, isCrossRepository: p.isCrossRepository, labels: (p.labels?.nodes ?? []).map((l) => l.name) });

function pr(overrides = {}) {
  return {
    id: 'PR_kw1',
    number: 101,
    baseRefName: 'main',
    headRefName: 'feature/101-x',
    headRefOid: 'head0001',
    isCrossRepository: false,
    mergeable: 'CONFLICTING',
    labels: { nodes: [] },
    autoMergeRequest: null,
    timelineItems: { nodes: [{ __typename: 'RemovedFromMergeQueueEvent', reason: 'merge_conflict' }] },
    comments: { nodes: [] },
    commits: { nodes: [] },
    ...overrides,
  };
}

// ---------------------------------------------------------------------------
// 選定
// ---------------------------------------------------------------------------

test('選定: 予約済み（autoMergeRequest 非 null）または queue 脱落が最新の CONFLICTING PR だけを選ぶ', () => {
  const removed = pr({ number: 1 });
  const reserved = pr({ number: 2, autoMergeRequest: { enabledAt: '2026-11-24T00:00:00Z' }, timelineItems: { nodes: [] } });
  const { candidates } = selectCandidates([removed, reserved]);
  assert.deepEqual(candidates.map((p) => p.number), [1, 2]);
});

test('選定: fork の PR は除外する', () => {
  const { candidates, skipped } = selectCandidates([pr({ isCrossRepository: true })]);
  assert.equal(candidates.length, 0);
  assert.match(skipped[0].reason, /fork/);
});

test('選定: no-ledger-autofix ラベル付きは除外する', () => {
  const { candidates, skipped } = selectCandidates([pr({ labels: { nodes: [{ name: 'no-ledger-autofix' }] } })]);
  assert.equal(candidates.length, 0);
  assert.match(skipped[0].reason, /no-ledger-autofix/);
});

test('選定: 予約なし・脱落イベントなしは除外する（マージ待ちの意思が無い）', () => {
  const none = pr({ timelineItems: { nodes: [] } });
  const reAdded = pr({ number: 3, timelineItems: { nodes: [{ __typename: 'AddedToMergeQueueEvent' }] } });
  const { candidates } = selectCandidates([none, reAdded]);
  assert.equal(candidates.length, 0);
});

test('選定: CONFLICTING 以外（MERGEABLE / UNKNOWN）は除外する', () => {
  const { candidates } = selectCandidates([pr({ mergeable: 'MERGEABLE' }), pr({ number: 5, mergeable: 'UNKNOWN' })]);
  assert.equal(candidates.length, 0);
});

test('選定: mergeable=UNKNOWN でマージ待ちの意思がある PR だけを計算待ちとして挙げる', () => {
  const prs = [
    pr({ number: 1, mergeable: 'UNKNOWN' }),
    pr({ number: 2, mergeable: 'UNKNOWN', timelineItems: { nodes: [] } }),
    pr({ number: 3, mergeable: 'UNKNOWN', isCrossRepository: true }),
    pr({ number: 4, mergeable: 'CONFLICTING' }),
    pr({ number: 5, mergeable: 'MERGEABLE' }),
  ];
  assert.deepEqual(pendingMergeability(prs), [1]);
});

test('選定: 予約なしで queue 脱落理由が merge_conflict 以外（manual / failed_checks）は除外する', () => {
  const manual = pr({ number: 1, timelineItems: { nodes: [{ __typename: 'RemovedFromMergeQueueEvent', reason: 'manual' }] } });
  const failed = pr({ number: 2, timelineItems: { nodes: [{ __typename: 'RemovedFromMergeQueueEvent', reason: 'failed_checks' }] } });
  const conflict = pr({ number: 3 });
  const { candidates, skipped } = selectCandidates([manual, failed, conflict]);
  assert.deepEqual(candidates.map((p) => p.number), [3]);
  assert.match(skipped.find((s) => s.number === 1).reason, /manual/);
});

test('選定: auto-merge 予約済みなら脱落理由が manual でも対象（予約が意思を示す）', () => {
  const reserved = pr({ autoMergeRequest: { enabledAt: '2026-11-24T00:00:00Z' }, timelineItems: { nodes: [{ __typename: 'RemovedFromMergeQueueEvent', reason: 'manual' }] } });
  assert.equal(selectCandidates([reserved]).candidates.length, 1);
});

test('選定: base が main 以外は除外する', () => {
  const { candidates } = selectCandidates([pr({ baseRefName: 'develop' })]);
  assert.equal(candidates.length, 0);
});

// ---------------------------------------------------------------------------
// 1件の処理（ops をモック）
// ---------------------------------------------------------------------------

function mockEnv({ merge, ledgerText = ledger(row('CMP-261124-0001'), row('CMP-261124-0002')), push = { ok: true }, changed = [LEDGER_PATH], autoMerge = { ok: true }, commentResult = { ok: true } } = {}) {
  const calls = [];
  const gitOps = {
    fetchMain: () => { calls.push('fetchMain'); return 'main0001'; },
    fetchHead: (p) => { calls.push('fetchHead'); return p.headRefOid; },
    mergeTree: () => { calls.push('mergeTree'); return merge ?? { ok: true, tree: 'tree0001', conflicts: [] }; },
    abortMerge: () => { calls.push('abortMerge'); },
    readFile: () => { calls.push('readFile'); return ledgerText; },
    changedPaths: () => { calls.push('changedPaths'); return changed; },
    commitMerge: () => { calls.push('commitMerge'); return 'merge0001'; },
    push: () => { calls.push('push'); return push; },
  };
  const comments = [];
  const autoMergeCalls = [];
  const ghOps = {
    pullRequestState: liveState,
    listComments: (p) => { calls.push('listComments'); return p.comments?.nodes ?? []; },
    comment: (number, body) => { comments.push({ number, body }); return commentResult; },
    enableAutoMerge: (p, expectedHeadOid) => { calls.push('enableAutoMerge'); autoMergeCalls.push(expectedHeadOid); return autoMerge; },
  };
  return { calls, comments, autoMergeCalls, deps: { gitOps, ghOps, now: NOW, log: () => {}, sleep: async () => {}, checkStructure: checkTaskListStructure, botEmail: 'bot@example.com' } };
}

test('処理: 台帳以外にも衝突が残る → push せず merge を取り消してスキップする', async () => {
  const env = mockEnv({ merge: { ok: false, tree: 'tree0001', conflicts: [LEDGER_PATH, 'backend/src/A.java'] } });
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'skip-conflict-outside-ledger');
  assert.match(result.reason, /backend\/src\/A\.java/);
  assert.ok(env.calls.includes('abortMerge'));
  assert.ok(!env.calls.includes('push'));
  assert.ok(!env.calls.includes('commitMerge'));
});

test('処理: merge 自体が失敗 → 取り消してスキップする', async () => {
  const env = mockEnv({ merge: { ok: false, conflicts: [], error: 'fatal: refusing to merge unrelated histories' } });
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'skip-merge-failed');
  assert.ok(env.calls.includes('abortMerge'));
  assert.ok(!env.calls.includes('push'));
});

test('処理: 構造検査 NG（重複）→ push せず PR にコメントする', async () => {
  const env = mockEnv({ ledgerText: ledger(row('CMP-261124-0001', 'P3 未着手'), row('CMP-261124-0001', 'P2 実装中')) });
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'structure-ng');
  assert.ok(!env.calls.includes('push'));
  assert.ok(!env.calls.includes('commitMerge'));
  assert.equal(env.comments.length, 1);
  assert.match(env.comments[0].body, /CMP-261124-0001/);
  assert.match(env.comments[0].body, /人手/);
});

test('処理: 構造検査 NG の同じ head への再コメントはしない（30分毎の再実行でコメントを積まない）', async () => {
  const env = mockEnv({ ledgerText: ledger(row('CMP-261124-0001'), row('CMP-261124-0001')) });
  const first = await processPullRequest(pr(), env.deps);
  assert.equal(first.outcome, 'structure-ng');
  const again = pr({ comments: { nodes: [{ body: env.comments[0].body, createdAt: NOW.toISOString() }] } });
  const env2 = mockEnv({ ledgerText: ledger(row('CMP-261124-0001'), row('CMP-261124-0001')) });
  await processPullRequest(again, env2.deps);
  assert.equal(env2.comments.length, 0);
});

test('処理: 正常 → push・auto-merge 予約・コメント（merge commit SHA 入り）', async () => {
  const env = mockEnv();
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'fixed');
  assert.ok(env.calls.includes('push'));
  assert.ok(env.calls.includes('enableAutoMerge'));
  assert.ok(env.calls.indexOf('push') < env.calls.indexOf('enableAutoMerge'));
  assert.equal(env.comments.length, 1);
  assert.match(env.comments[0].body, /merge0001/);
  assert.ok(env.comments[0].body.includes(FIX_MARKER));
});

test('処理: 既に auto-merge 予約済みなら予約し直さない', async () => {
  const env = mockEnv();
  const result = await processPullRequest(pr({ autoMergeRequest: { enabledAt: '2026-11-24T00:00:00Z' } }), env.deps);
  assert.equal(result.outcome, 'fixed');
  assert.ok(!env.calls.includes('enableAutoMerge'));
});

test('処理: auto-merge 予約に expectedHeadOid=作成した merge commit を渡す', async () => {
  const env = mockEnv();
  await processPullRequest(pr(), env.deps);
  assert.deepEqual(env.autoMergeCalls, ['merge0001']);
});

test('処理: push 後に head が動いて expectedHeadOid が不一致 → 再試行せず予約し直さない（ログとコメント）', async () => {
  const env = mockEnv({ autoMerge: { ok: false, headMismatch: true, error: 'head=other（期待 merge0001）' } });
  const logs = [];
  env.deps.log = (m) => logs.push(m);
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'fixed-head-moved');
  assert.equal(env.autoMergeCalls.length, 1);
  assert.ok(logs.some((l) => /予約し直さない/.test(l)));
  assert.equal(env.comments.length, 1);
  assert.match(env.comments[0].body, /予約し直していません/);
});

// CMP-261124-1222 AC-11: push 直後の head 取り直しは反映前の古い head（push 前の headRefOid）を返すことがある。
function sequencedAutoMerge(env, results) {
  let i = 0;
  env.deps.ghOps.enableAutoMerge = (p, expectedHeadOid) => { env.calls.push('enableAutoMerge'); env.autoMergeCalls.push(expectedHeadOid); return results[Math.min(i++, results.length - 1)]; };
}

test('処理 AC-11: head の反映遅れ（current が push 前 head）は待って再試行し、反映後に予約できる', async () => {
  const env = mockEnv();
  const target = pr();
  const stale = { ok: false, headMismatch: true, current: target.headRefOid, error: 'stale' };
  sequencedAutoMerge(env, [stale, stale, { ok: true }]);
  const sleeps = [];
  env.deps.sleep = async (ms) => { sleeps.push(ms); };
  const result = await processPullRequest(target, env.deps);
  assert.equal(result.outcome, 'fixed');
  assert.deepEqual(env.autoMergeCalls, ['merge0001', 'merge0001', 'merge0001']);
  assert.deepEqual(sleeps, [10_000, 10_000]);
});

test('処理 AC-11: 反映遅れが続いて6回待っても上限に達したら、第三の commit とは別の分類・別メッセージで失敗にする', async () => {
  const env = mockEnv();
  const target = pr();
  sequencedAutoMerge(env, [{ ok: false, headMismatch: true, current: target.headRefOid, error: 'stale' }]);
  const sleeps = [];
  env.deps.sleep = async (ms) => { sleeps.push(ms); };
  const result = await processPullRequest(target, env.deps);
  assert.equal(result.outcome, 'fixed-head-not-reflected');
  assert.equal(sleeps.length, 6);
  assert.equal(env.autoMergeCalls.length, 7);
  assert.match(env.comments[0].body, /反映を確認できず/);
  assert.doesNotMatch(env.comments[0].body, /別の commit へ進んだため/);
});

test('処理 AC-11: push 前 head でも作った commit でもない第三の commit は待たず headMismatch', async () => {
  const env = mockEnv();
  sequencedAutoMerge(env, [{ ok: false, headMismatch: true, current: 'third0001', error: 'third' }]);
  const sleeps = [];
  env.deps.sleep = async (ms) => { sleeps.push(ms); };
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'fixed-head-moved');
  assert.equal(env.autoMergeCalls.length, 1);
  assert.deepEqual(sleeps, []);
});

test('処理: push 後のコメント投稿失敗は結果に載せて返す（握りつぶさない）', async () => {
  const env = mockEnv({ commentResult: { ok: false, error: 'HTTP 403' } });
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'fixed');
  assert.equal(result.commentError, 'HTTP 403');
});

test('処理: 構造検査 NG のコメント重複確認は PR の全コメント（ページング済み）で行う', async () => {
  const env0 = mockEnv({ ledgerText: ledger(row('CMP-261124-0001'), row('CMP-261124-0001')) });
  await processPullRequest(pr(), env0.deps);
  const filler = Array.from({ length: 120 }, (_, i) => ({ body: 'その他 ' + i, createdAt: NOW.toISOString() }));
  const old = pr({ comments: { nodes: [{ body: env0.comments[0].body, createdAt: NOW.toISOString() }, ...filler] } });
  const env = mockEnv({ ledgerText: ledger(row('CMP-261124-0001'), row('CMP-261124-0001')) });
  await processPullRequest(old, env.deps);
  assert.ok(env.calls.includes('listComments'));
  assert.equal(env.comments.length, 0);
});

test('処理: auto-merge 予約の失敗はコメントに残す', async () => {
  const env = mockEnv({ autoMerge: { ok: false, error: 'Pull request is in clean status' } });
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'fixed-automerge-failed');
  assert.equal(env.comments.length, 1);
  assert.match(env.comments[0].body, /clean status/);
});

test('処理: push 競合（fast-forward 不可）は次回に回す', async () => {
  const env = mockEnv({ push: { ok: false, reason: 'non-fast-forward' } });
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'skip-push-rejected');
  assert.ok(!env.calls.includes('enableAutoMerge'));
  assert.equal(env.comments.length, 0);
});

test('処理: head が取得中に動いた → スキップ', async () => {
  const env = mockEnv();
  env.deps.gitOps.fetchHead = () => 'head9999';
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'skip-head-moved');
  assert.ok(!env.calls.includes('mergeTree'));
});

test('処理: workflow ファイルが変わる merge でも push を試みる（App に workflows 権限がある）', async () => {
  const env = mockEnv({ changed: [LEDGER_PATH, '.github/workflows/backend-ci.yml'] });
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'fixed');
  assert.ok(env.calls.includes('push'));
});

test('処理: workflow 権限不足で push が拒否されたら skip-workflow-permission', async () => {
  const reason = "! [remote rejected] refusing to allow a GitHub App to create or update workflow `.github/workflows/x.yml` without `workflows` permission";
  const env = mockEnv({ changed: [LEDGER_PATH, '.github/workflows/x.yml'], push: { ok: false, reason } });
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'skip-workflow-permission');
  assert.ok(!env.calls.includes('enableAutoMerge'));
  assert.equal(env.comments.length, 0);
  assert.equal(isWorkflowPermissionRejection('non-fast-forward'), false);
});

test('workflow: App token に workflows 権限を要求している', () => {
  assert.match(readRepo('.github/workflows/task-list-conflict-autofix.yml'), /permission-workflows: write/);
});

const fixCommit = (hoursAgo, { message = 'Merge origin/main\n\n' + FIX_COMMIT_TRAILER, email = 'someone@example.com' } = {}) => ({
  commit: { oid: 'c' + hoursAgo, message, committedDate: new Date(NOW - hoursAgo * 3600e3).toISOString(), author: { email }, committer: { email } },
});

test('上限: 直近24時間に bot が3回直した PR（commit 履歴で数える）はスキップしてコメントで知らせる', async () => {
  const target = pr({ commits: { nodes: [fixCommit(1), fixCommit(5), fixCommit(23)] } });
  assert.equal(countRecentFixes(target, NOW), 3);
  const env = mockEnv();
  const result = await processPullRequest(target, env.deps);
  assert.equal(result.outcome, 'skip-limit');
  assert.ok(!env.calls.includes('mergeTree'));
  assert.equal(env.comments.length, 1);
  assert.match(env.comments[0].body, /3回/);
});

test('上限: 24時間より前の修復は数えない', () => {
  assert.equal(countRecentFixes(pr({ commits: { nodes: [fixCommit(1), fixCommit(25), fixCommit(48)] } }), NOW), 1);
});

test('上限: 固定印が無くても作者/コミッタが bot の commit は数え、人の commit は数えない', () => {
  const nodes = [
    fixCommit(1, { message: 'Merge branch main', email: 'bot@example.com' }),
    fixCommit(2, { message: '人の修正', email: 'human@example.com' }),
    fixCommit(3),
  ];
  assert.equal(countRecentFixes(pr({ commits: { nodes } }), NOW, { botEmail: 'bot@example.com' }), 2);
  assert.equal(countRecentFixes(pr({ commits: { nodes } }), NOW), 1);
});

test('上限: 修復コメントを消しても commit 履歴で数える（コメントは数えない）', () => {
  const target = pr({ comments: { nodes: [1, 2, 3].map(() => ({ body: FIX_MARKER, createdAt: NOW.toISOString() })) }, commits: { nodes: [] } });
  assert.equal(countRecentFixes(target, NOW), 0);
});

test('上限: 上限到達の通知は24時間に1回だけ（コメントは全ページを見る）', async () => {
  const env = mockEnv();
  const first = pr({ commits: { nodes: [fixCommit(1), fixCommit(2), fixCommit(3)] } });
  await processPullRequest(first, env.deps);
  const env2 = mockEnv();
  const filler = Array.from({ length: 120 }, (_, i) => ({ body: 'その他 ' + i, createdAt: NOW.toISOString() }));
  const second = pr({ commits: first.commits, comments: { nodes: [{ body: env.comments[0].body, createdAt: NOW.toISOString() }, ...filler] } });
  const result = await processPullRequest(second, env2.deps);
  assert.equal(result.outcome, 'skip-limit');
  assert.equal(env2.comments.length, 0);
});

// ---------------------------------------------------------------------------
// 実際の git による統合試験（一時リポジトリ）
// ---------------------------------------------------------------------------

function sh(cwd, ...args) {
  const r = spawnSync('git', args, { cwd, encoding: 'utf8' });
  if (r.status !== 0) throw new Error('git ' + args.join(' ') + ' 失敗: ' + r.stderr);
  return r.stdout.trim();
}

function makeRealGit(cwd) {
  return (args, { input, env: extraEnv } = {}) => {
    const r = spawnSync('git', args, {
      cwd,
      encoding: 'utf8',
      input,
      env: { ...process.env, ...extraEnv, GIT_AUTHOR_NAME: 't', GIT_AUTHOR_EMAIL: 't@example.com', GIT_COMMITTER_NAME: 't', GIT_COMMITTER_EMAIL: 't@example.com' },
    });
    return { code: r.status, stdout: r.stdout ?? '', stderr: r.stderr ?? '' };
  };
}

/** bare の origin と作業用 clone を作り、base（表）→ feature と main がそれぞれ編集した状態にする。 */
function setupRepos({ baseLedger, featureLedger, mainLedger, featureExtra, mainExtra }) {
  const root = mkdtempSync(join(tmpdir(), 'ledger-autofix-'));
  const origin = join(root, 'origin.git');
  const seed = join(root, 'seed');
  spawnSync('git', ['init', '--bare', '-b', 'main', origin]);
  spawnSync('git', ['clone', '-q', origin, seed]);
  // 利用者の git 設定（Windows の core.autocrlf=true 等）で checkout 時に改行が変わり、偽の衝突が出ないよう固定する
  spawnSync('git', ['config', 'core.autocrlf', 'false'], { cwd: seed });
  const cfg = ['-c', 'user.name=t', '-c', 'user.email=t@example.com', '-c', 'core.autocrlf=false'];
  const commit = (files, msg) => {
    for (const [p, c] of Object.entries(files)) {
      const full = join(seed, p);
      spawnSync('node', ['-e', 'require("fs").mkdirSync(require("path").dirname(process.argv[1]),{recursive:true})', full]);
      writeFileSync(full, c);
    }
    sh(seed, ...cfg, 'add', '-A');
    sh(seed, ...cfg, 'commit', '-q', '-m', msg);
  };
  sh(seed, 'checkout', '-q', '-b', 'main');
  commit({ [LEDGER_PATH]: baseLedger, 'README.md': 'base\n' }, 'base');
  sh(seed, 'push', '-q', 'origin', 'main');
  sh(seed, 'checkout', '-q', '-b', 'feature/1-x');
  commit({ [LEDGER_PATH]: featureLedger, ...(featureExtra ?? {}) }, 'feature');
  sh(seed, 'push', '-q', 'origin', 'feature/1-x');
  sh(seed, 'checkout', '-q', 'main');
  commit({ [LEDGER_PATH]: mainLedger, ...(mainExtra ?? {}) }, 'main');
  sh(seed, 'push', '-q', 'origin', 'main');
  const featureOid = sh(seed, 'rev-parse', 'feature/1-x');
  const runner = join(root, 'runner');
  spawnSync('git', ['clone', '-q', origin, runner]);
  return { root, origin, runner, featureOid, cleanup: () => rmSync(root, { recursive: true, force: true }) };
}

const base = ledger(row('CMP-261124-0001', '完了'));
const tailA = ledger(row('CMP-261124-0001', '完了'), row('CMP-261124-1001', 'P3 未着手'));
const tailB = ledger(row('CMP-261124-0001', '完了'), row('CMP-261124-2002', 'P2 未着手'));

test('統合: union を使わないので末尾追記どうしは三者マージで衝突する', () => {
  const repos = setupRepos({ baseLedger: base, featureLedger: tailA, mainLedger: tailB });
  try {
    const ops = createGitOps({ git: makeRealGit(repos.runner) });
    const mainOid = ops.fetchMain();
    const headOid = ops.fetchHead({ headRefName: 'feature/1-x' });
    const result = ops.mergeTree(headOid, mainOid);
    assert.equal(result.ok, false);
    assert.deepEqual(result.conflicts, [LEDGER_PATH]);
  } finally {
    repos.cleanup();
  }
});

test('8回目の検分 P2: 旧配置どうし（main も旧配置）の末尾追記衝突は union で自動解消しない（索引の衝突として人手に回し、push しない）', async () => {
  const repos = setupRepos({ baseLedger: base, featureLedger: tailA, mainLedger: tailB });
  try {
    const git = makeRealGit(repos.runner);
    ensureTextMergeAttribute(git);
    const ops = createGitOps({ git });
    const mainOid = ops.fetchMain();
    assert.deepEqual(ops.mergeTree(repos.featureOid, mainOid).conflicts, [LEDGER_PATH]);
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), {
      gitOps: ops,
      ghOps: { pullRequestState: liveState, listComments: () => [], comment: () => ({ ok: true }), enableAutoMerge: () => assert.fail('予約しない') },
      now: NOW, log: () => {}, sleep: async () => {}, checkStructure: checkTaskListStructure,
    });
    assert.equal(result.outcome, 'skip-index-conflict', JSON.stringify(result));
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid);
  } finally {
    repos.cleanup();
  }
});

// ---------------------------------------------------------------------------
// workflow の静的検査
// ---------------------------------------------------------------------------

const repository = fileURLToPath(new URL('../', import.meta.url));
const readRepo = (p) => readFileSync(join(repository, p), 'utf8').replace(/\r\n/g, '\n');

test('統合: 台帳以外のファイルも衝突 → push しない', async () => {
  const repos = setupRepos({
    baseLedger: base, featureLedger: tailA, mainLedger: tailB,
    featureExtra: { 'README.md': 'feature\n' }, mainExtra: { 'README.md': 'main\n' },
  });
  try {
    const git = makeRealGit(repos.runner);
    ensureTextMergeAttribute(git);
    const ops = createGitOps({ git });
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), {
      gitOps: ops,
      ghOps: { pullRequestState: liveState, listComments: () => [], comment: () => assert.fail('コメントしない'), enableAutoMerge: () => assert.fail('予約しない') },
      now: NOW, log: () => {}, sleep: async () => {}, checkStructure: checkTaskListStructure,
    });
    assert.equal(result.outcome, 'skip-conflict-outside-ledger');
    assert.match(result.reason, /README\.md/);
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid);
  } finally {
    repos.cleanup();
  }
});

test('統合: 同じ行の両側編集（旧配置どうし）は三者マージで衝突し、union で旧行と新行を両方残さず、push しない', async () => {
  const repos = setupRepos({
    baseLedger: ledger(row('CMP-261124-0001', 'P3 未着手')),
    featureLedger: ledger(row('CMP-261124-0001', 'P2 実装中')),
    mainLedger: ledger(row('CMP-261124-0001', '完了')),
  });
  try {
    const git = makeRealGit(repos.runner);
    ensureTextMergeAttribute(git);
    const ops = createGitOps({ git });
    const mainOid = ops.fetchMain();
    const merged = ops.mergeTree(repos.featureOid, mainOid);
    assert.equal(merged.ok, false);
    assert.deepEqual(merged.conflicts, [LEDGER_PATH]);
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), {
      gitOps: ops,
      ghOps: { pullRequestState: liveState, listComments: () => [], comment: () => ({ ok: true }), enableAutoMerge: () => assert.fail('予約しない') },
      now: NOW, log: () => {}, sleep: async () => {}, checkStructure: checkTaskListStructure,
    });
    assert.notEqual(result.outcome, 'fixed');
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid);
  } finally {
    repos.cleanup();
  }
});


test('workflow: push(main)・schedule・workflow_dispatch(dry_run) で起動し、多重実行を打ち切らずに防ぐ', () => {
  const wf = readRepo('.github/workflows/task-list-conflict-autofix.yml');
  assert.match(wf, /\n  push:\n    branches:\s*\[\s*main\s*\]/);
  assert.match(wf, /\n  schedule:\n    - cron: '\*\/30 \* \* \* \*'/);
  assert.match(wf, /\n  workflow_dispatch:\n    inputs:\n      dry_run:/);
  assert.match(wf, /\nconcurrency:\n  group: task-list-conflict-autofix\n  cancel-in-progress: false/);
  assert.match(wf, /\npermissions:\n  contents: read\n\n/);
  assert.match(wf, /actions\/create-github-app-token@v\d/);
  assert.match(wf, /vars\.LEDGER_BOT_APP_ID/);
  assert.match(wf, /secrets\.LEDGER_BOT_PRIVATE_KEY/);
  assert.match(wf, /ref: main/);
  assert.ok(!/pull_request_target/.test(wf), 'pull_request_target を使わない');
});

test('workflow: 新試験が PR 軽量検査で走る', () => {
  const light = readRepo('.github/workflows/pr-light-checks.yml');
  assert.ok(light.includes('scripts/task-list-conflict-autofix.test.mjs'));
});

// ---------------------------------------------------------------------------
// CMP-261124-1222 段A AC-7: 台帳の新配置（索引＋docs/task-list/YYYY-MM.md・legacy.md）への対応
// ---------------------------------------------------------------------------

test('AC-7: 衝突を許容する台帳パスは docs/task-list.md と docs/task-list/*.md（直下のみ）', () => {
  assert.equal(isLedgerPath('docs/task-list.md'), true);
  assert.equal(isLedgerPath('docs/task-list/2026-11.md'), true);
  assert.equal(isLedgerPath('docs/task-list/legacy.md'), true);
  assert.equal(isLedgerPath('docs/task-list/sub/2026-11.md'), false);
  assert.equal(isLedgerPath('docs/task-list/2026-11.txt'), false);
  assert.equal(isLedgerPath('docs/task-list.mdx'), false);
  assert.equal(isLedgerPath('docs/evidence/CMP-261124-1222.json'), false);
});

test('AC-7: 月別ファイルだけの衝突が残っても「台帳以外の衝突」とは言わない', async () => {
  const env = mockEnv({ merge: { ok: false, tree: 'tree0001', conflicts: ['docs/task-list/2026-11.md'] } });
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'skip-conflict-outside-ledger');
  assert.match(result.reason, /台帳の衝突を自動で解消できない/);
  const env2 = mockEnv({ merge: { ok: false, tree: 'tree0001', conflicts: ['docs/task-list/2026-11.md', 'backend/A.java'] } });
  assert.match((await processPullRequest(pr(), env2.deps)).reason, /台帳以外にも衝突: backend\/A\.java$/);
});

function setupReposFiles({ base, feature, main }) {
  const root = mkdtempSync(join(tmpdir(), 'ledger-autofix-split-'));
  const origin = join(root, 'origin.git');
  const seed = join(root, 'seed');
  spawnSync('git', ['init', '--bare', '-b', 'main', origin]);
  spawnSync('git', ['clone', '-q', origin, seed]);
  // 利用者の git 設定（Windows の core.autocrlf=true 等）で checkout 時に改行が変わり、偽の衝突が出ないよう固定する
  spawnSync('git', ['config', 'core.autocrlf', 'false'], { cwd: seed });
  const cfg = ['-c', 'user.name=t', '-c', 'user.email=t@example.com', '-c', 'core.autocrlf=false'];
  const commit = (files, msg) => {
    for (const [p, c] of Object.entries(files)) {
      const full = join(seed, p);
      if (c === null) { rmSync(full, { force: true }); continue; } // null はそのファイルを消す
      spawnSync('node', ['-e', 'require("fs").mkdirSync(require("path").dirname(process.argv[1]),{recursive:true})', full]);
      writeFileSync(full, c);
    }
    sh(seed, ...cfg, 'add', '-A');
    sh(seed, ...cfg, 'commit', '-q', '-m', msg);
  };
  sh(seed, 'checkout', '-q', '-b', 'main');
  commit(base, 'base');
  sh(seed, 'push', '-q', 'origin', 'main');
  sh(seed, 'checkout', '-q', '-b', 'feature/1-x');
  commit(feature, 'feature');
  sh(seed, 'push', '-q', 'origin', 'feature/1-x');
  sh(seed, 'checkout', '-q', 'main');
  commit(main, 'main');
  sh(seed, 'push', '-q', 'origin', 'main');
  const featureOid = sh(seed, 'rev-parse', 'feature/1-x');
  const runner = join(root, 'runner');
  spawnSync('git', ['clone', '-q', origin, runner]);
  return { root, origin, runner, featureOid, cleanup: () => rmSync(root, { recursive: true, force: true }) };
}

const splitIndex = '# 台帳（索引）\n\n前置き\n';
const month = (...rows) => '# 2026-11\n\n' + header + '\n' + rows.join('\n') + '\n';
// 新しい月のファイルは雛形（newFileSkeleton）で作る（段3 の自動修復は雛形以外の前置きを持つ新規月別ファイルを変換しない）
const monthDec = (...rows) => newFileSkeleton('docs/task-list/2026-12.md') + rows.join('\n') + '\n';
const DEC_HEADING = newFileSkeleton('docs/task-list/2026-12.md').split('\n')[0];

async function readTreeLedger(ops, tree) {
  return readLedger({ listDir: (dir) => ops.listDir(tree, dir), readFile: (p) => ops.readFile(tree, p) }, { requireRows: false });
}

test('統合 AC-7 / 8回目の検分: 新配置で同じ月ファイルへの末尾追記どうしの衝突は union を使わず、申告へ変換して月別ファイルを main に戻し、全ファイル横断の構造検査に合格して push する', async () => {
  const repos = setupReposFiles({
    base: { [LEDGER_PATH]: splitIndex, 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了')) },
    feature: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-1001', 'P3 未着手')) },
    main: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-2002', 'P2 未着手')) },
  });
  try {
    const git = makeRealGit(repos.runner);
    const ops = createGitOps({ git });
    const mainOid = ops.fetchMain();
    ensureTextMergeAttribute(git);
    assert.deepEqual(ops.mergeTree(repos.featureOid, mainOid).conflicts, ['docs/task-list/2026-11.md'], 'union を使わないので月ファイルは三者マージで衝突する');
    const comments = [];
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), {
      gitOps: ops,
      ghOps: { pullRequestState: liveState, listComments: () => [], comment: (n, body) => { comments.push(body); return { ok: true }; }, enableAutoMerge: () => ({ ok: true }) },
      now: NOW, log: () => {}, sleep: async () => {}, checkStructure: checkTaskListStructure,
    });
    assert.equal(result.outcome, 'fixed', JSON.stringify(result));
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), result.mergeCommit);
    const ledgerAfter = await readTreeLedger(ops, result.mergeCommit);
    assert.deepEqual(ledgerAfter.rows.map((r) => r.id).sort(), ['CMP-261124-0001', 'CMP-261124-1001', 'CMP-261124-2002']);
    assert.equal(checkTaskListStructure(ledgerAfter).ok, true);
  } finally {
    repos.cleanup();
  }
});

test('統合 AC-7 / 8回目の検分: 同じ月ファイルを2つの PR が同時に新規作成（add/add）→ union を使わず、PR の行を申告へ変換して両方の行が実効台帳に残る', async () => {
  const repos = setupReposFiles({
    base: { [LEDGER_PATH]: splitIndex, 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了')) },
    feature: { 'docs/task-list/2026-12.md': monthDec(row('CMP-261201-1001', 'P3 未着手')) },
    main: { 'docs/task-list/2026-12.md': monthDec(row('CMP-261201-2002', 'P2 未着手')) },
  });
  try {
    const git = makeRealGit(repos.runner);
    ensureTextMergeAttribute(git);
    const ops = createGitOps({ git });
    const mainOid = ops.fetchMain();
    assert.deepEqual(ops.mergeTree(repos.featureOid, mainOid).conflicts, ['docs/task-list/2026-12.md'], 'add/add は三者マージで衝突する（union を使わない）');
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), {
      gitOps: ops,
      ghOps: { pullRequestState: liveState, listComments: () => [], comment: () => ({ ok: true }), enableAutoMerge: () => ({ ok: true }) },
      now: NOW, log: () => {}, sleep: async () => {}, checkStructure: checkTaskListStructure,
    });
    assert.equal(result.outcome, 'fixed', JSON.stringify(result));
    const ledgerAfter = await readTreeLedger(ops, result.mergeCommit);
    assert.ok(ledgerAfter.rows.some((r) => r.id === 'CMP-261201-1001') && ledgerAfter.rows.some((r) => r.id === 'CMP-261201-2002'));
    assert.equal(ops.readFile(result.mergeCommit, 'docs/task-list/2026-12.md').split('\n').filter((l) => l === DEC_HEADING).length, 1, '月別ファイルは main の内容（見出しは1つ）');
    assert.deepEqual(checkTaskListStructure(ledgerAfter).errors, []);
  } finally {
    repos.cleanup();
  }
});

test('統合 AC-7: add/add で同じ ID を両側が別内容で作った → 三者相違として push しない', async () => {
  const repos = setupReposFiles({
    base: { [LEDGER_PATH]: splitIndex, 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了')) },
    feature: { 'docs/task-list/2026-12.md': monthDec(row('CMP-261201-1001', 'P3 未着手')) },
    main: { 'docs/task-list/2026-12.md': monthDec(row('CMP-261201-1001', 'P2 実装中')) },
  });
  try {
    const git = makeRealGit(repos.runner);
    ensureTextMergeAttribute(git);
    const ops = createGitOps({ git });
    const comments = [];
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), {
      gitOps: ops,
      ghOps: { pullRequestState: liveState, listComments: () => [], comment: (n, body) => { comments.push(body); return { ok: true }; }, enableAutoMerge: () => assert.fail('予約しない') },
      now: NOW, log: () => {}, sleep: async () => {}, checkStructure: checkTaskListStructure,
    });
    // 段3: 月別ファイルの直接編集は申告へ変換する。main に同じ ID が別内容で既にある（三者相違）ので人手（AC-12c）
    assert.equal(result.outcome, 'skip-port-unportable', JSON.stringify(result));
    assert.match(result.reason, /競合: CMP-261201-1001/);
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid);
  } finally {
    repos.cleanup();
  }
});

test('統合 AC-7: 新配置で月ファイルの外（他の台帳でないファイル）も衝突すれば push しない', async () => {
  const repos = setupReposFiles({
    base: { [LEDGER_PATH]: splitIndex, 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了')), 'README.md': 'base\n' },
    feature: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-1001', 'P3 未着手')), 'README.md': 'feature\n' },
    main: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-2002', 'P2 未着手')), 'README.md': 'main\n' },
  });
  try {
    const git = makeRealGit(repos.runner);
    ensureTextMergeAttribute(git);
    const ops = createGitOps({ git });
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), {
      gitOps: ops,
      ghOps: { pullRequestState: liveState, listComments: () => [], comment: () => assert.fail('コメントしない'), enableAutoMerge: () => assert.fail('予約しない') },
      now: NOW, log: () => {}, sleep: async () => {}, checkStructure: checkTaskListStructure,
    });
    assert.equal(result.outcome, 'skip-conflict-outside-ledger');
    assert.match(result.reason, /台帳以外にも衝突: README\.md$/);
  } finally {
    repos.cleanup();
  }
});

test('8回目の検分 P2: リポジトリの .gitattributes は台帳に merge=union を付けない（月別は text eol=lf のみ）', () => {
  const attrs = readRepo('.gitattributes');
  assert.doesNotMatch(attrs, /^docs\/task-list\.md merge=union$/m);
  assert.doesNotMatch(attrs, /^docs\/task-list\/\*\.md .*merge=union/m);
  assert.match(attrs, /^docs\/task-list\/\*\.md text eol=lf$/m);
});


// ---------------------------------------------------------------------------
// 旧配置の PR の新配置への自動移植（CMP-261124-1222 段B）
// ---------------------------------------------------------------------------

const oldBase = ledger(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P3 未着手'));
const mainSplit = {
  [LEDGER_PATH]: splitIndex,
  'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P3 未着手'), row('CMP-261124-2002', 'P2 未着手')),
};

function portEnv(repos, comments = []) {
  const git = makeRealGit(repos.runner);
  const ops = createGitOps({ git });
  return {
    ops,
    comments,
    deps: {
      gitOps: ops,
      ghOps: { pullRequestState: liveState, listComments: () => comments.map((body) => ({ body })), comment: (n, body) => { comments.push(body); return { ok: true }; }, enableAutoMerge: () => ({ ok: true }) },
      now: NOW, log: () => {}, sleep: async () => {}, checkStructure: checkTaskListStructure,
    },
  };
}

test('統合 移植: 旧配置の PR の行追加が、新配置の main の月別ファイルへ移り、両方の行が残って push される', async () => {
  const repos = setupReposFiles({
    base: { [LEDGER_PATH]: oldBase, 'README.md': 'base\n' },
    feature: { [LEDGER_PATH]: ledger(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P3 未着手'), row('CMP-261124-1001', 'P3 未着手'), row('CMP-261201-0100', 'P4 未着手')) },
    main: mainSplit,
  });
  try {
    const env = portEnv(repos);
    ensureTextMergeAttribute(makeRealGit(repos.runner));
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), env.deps);
    assert.equal(result.outcome, 'fixed', JSON.stringify(result));
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), result.mergeCommit);
    const after = await readTreeLedger(env.ops, result.mergeCommit);
    assert.equal(after.layout, 'split');
    assert.deepEqual(after.rows.map((r) => [r.id, r.file]).sort(), [
      ['CMP-261124-0001', 'docs/task-list/2026-11.md'], ['CMP-261124-0002', 'docs/task-list/2026-11.md'],
      ['CMP-261124-1001', 'docs/task-list/2026-11.md'], ['CMP-261124-2002', 'docs/task-list/2026-11.md'],
      ['CMP-261201-0100', 'docs/task-list/2026-12.md'],
    ]);
    assert.equal(after.files[0].content, splitIndex, '索引は main のまま（CMP 行を足さない）');
    assert.equal(checkTaskListStructure(after).ok, true);
    assert.match(sh(repos.runner, 'log', '-1', '--format=%B', result.mergeCommit), /自動移植/);
    assert.ok(env.comments.some((b) => b.includes(FIX_MARKER) && b.includes('自動移植')));
  } finally { repos.cleanup(); }
});

test('統合 移植: 旧配置の PR の行更新が、新配置の該当行へ移る', async () => {
  const repos = setupReposFiles({
    base: { [LEDGER_PATH]: oldBase },
    feature: { [LEDGER_PATH]: ledger(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P2 実装中')) },
    main: mainSplit,
  });
  try {
    const env = portEnv(repos);
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), env.deps);
    assert.equal(result.outcome, 'fixed', JSON.stringify(result));
    const after = await readTreeLedger(env.ops, result.mergeCommit);
    assert.equal(after.rows.find((r) => r.id === 'CMP-261124-0002').line, row('CMP-261124-0002', 'P2 実装中'));
    assert.ok(after.rows.some((r) => r.id === 'CMP-261124-2002'), 'main 側の行も残る');
    assert.equal(after.rows.length, 3);
  } finally { repos.cleanup(); }
});

test('統合 移植: 行削除は変換できない → push せず port-diff を促すコメントを同じ head に1回だけ', async () => {
  const repos = setupReposFiles({
    base: { [LEDGER_PATH]: oldBase },
    feature: { [LEDGER_PATH]: ledger(row('CMP-261124-0001', '完了')) },
    main: mainSplit,
  });
  try {
    const env = portEnv(repos);
    const before = sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x');
    const p = pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid });
    const result = await processPullRequest(p, env.deps);
    assert.equal(result.outcome, 'skip-port-unportable');
    assert.match(result.reason, /削除/);
    assert.equal(env.comments.length, 1);
    assert.match(env.comments[0], /task-list-ledger\.mjs add/);
    await processPullRequest(p, env.deps);
    assert.equal(env.comments.length, 1, '同じ head には2回コメントしない');
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), before);
  } finally { repos.cleanup(); }
});

test('統合 移植: 前置きの変更は変換できない（判別不能としてコメント）', async () => {
  const repos = setupReposFiles({
    base: { [LEDGER_PATH]: oldBase },
    feature: { [LEDGER_PATH]: oldBase.replace('# 台帳', '# 台帳（改）') + row('CMP-261124-1001') + '\n' },
    main: mainSplit,
  });
  try {
    const env = portEnv(repos);
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), env.deps);
    assert.equal(result.outcome, 'skip-port-unportable');
    assert.match(result.reason, /前置き/);
  } finally { repos.cleanup(); }
});

test('統合 移植: 台帳以外のファイルも衝突していれば移植せずスキップ（コメントもしない）', async () => {
  const repos = setupReposFiles({
    base: { [LEDGER_PATH]: oldBase, 'README.md': 'base\n' },
    feature: { [LEDGER_PATH]: ledger(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P3 未着手'), row('CMP-261124-1001')), 'README.md': 'feature\n' },
    main: { ...mainSplit, 'README.md': 'main\n' },
  });
  try {
    const env = portEnv(repos);
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), env.deps);
    assert.equal(result.outcome, 'skip-conflict-outside-ledger');
    assert.match(result.reason, /README\.md/);
    assert.equal(env.comments.length, 0);
  } finally { repos.cleanup(); }
});

test('移植: mock の gitOps（listDir 等なし）では移植を試みず、索引（docs/task-list.md）の衝突は union で直さず人手（push しない）', async () => {
  const env = mockEnv({ merge: { ok: false, tree: 'tree0001', conflicts: [LEDGER_PATH] } });
  const result = await processPullRequest(pr(), env.deps);
  assert.equal(result.outcome, 'skip-index-conflict');
  assert.ok(!env.calls.includes('push'));
  assert.equal(env.comments.length, 1);
});

test('統合 移植: 行更新で main 側も更新済み（3者が異なる）なら自動移植せず、コメントして push しない（P1）', async () => {
  const repos = setupReposFiles({
    base: { [LEDGER_PATH]: oldBase },
    feature: { [LEDGER_PATH]: ledger(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P2 実装中')) },
    main: { ...mainSplit, 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', '完了（main で更新）')) },
  });
  try {
    const env = portEnv(repos);
    const before = sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x');
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), env.deps);
    assert.equal(result.outcome, 'skip-port-unportable');
    assert.match(result.reason, /競合/);
    assert.equal(env.comments.length, 1);
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), before);
  } finally { repos.cleanup(); }
});

test('統合 移植: 旧配置に重複 ID があれば自動移植せずコメントする（P2）', async () => {
  const repos = setupReposFiles({
    base: { [LEDGER_PATH]: oldBase },
    feature: { [LEDGER_PATH]: oldBase + row('CMP-261124-0002', 'P2 実装中') + '\n' },
    main: mainSplit,
  });
  try {
    const env = portEnv(repos);
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), env.deps);
    assert.equal(result.outcome, 'skip-port-unportable');
    assert.match(result.reason, /重複 ID/);
    assert.equal(env.comments.length, 1);
  } finally { repos.cleanup(); }
});


// ---------------------------------------------------------------------------
// 段3 planChangePort: 旧手順の PR（月別ファイル・索引を直接編集）を変更申告へ変換する（CMP-261124-1222 ④ AC-12）
// ---------------------------------------------------------------------------

const CHG = 'docs/task-list/changes/';
const sha256Row = (line) => 'sha256:' + createHash('sha256').update(line.replace(/\r/g, ''), 'utf8').digest('hex');
const chAddT = (line, id) => '<!-- ledger-change v1 op=add id=' + id + ' base=none -->\n' + line + '\n';
const chUpdT = (from, to, id) => '<!-- ledger-change v1 op=update id=' + id + ' base=' + sha256Row(from) + ' -->\n' + to + '\n';
const splitBase = { [LEDGER_PATH]: splitIndex, 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P3 未着手')) };

async function rawTreeLedger(ops, tree) {
  return readLedger({ listDir: (dir) => ops.listDir(tree, dir), readFile: (p) => ops.readFile(tree, p) }, { requireRows: false, raw: true });
}
function changeFilesAt(ops, tree) {
  return (ops.listDir(tree, 'docs/task-list/changes') ?? []).map((name) => [CHG + name, ops.readFile(tree, CHG + name)]);
}
function portEnv2(repos) {
  const env = portEnv(repos);
  env.autoMergeCalls = [];
  env.deps.ghOps.enableAutoMerge = (p, oid) => { env.autoMergeCalls.push(oid); return { ok: true }; };
  return env;
}
const ledgerEditPr = (repos, overrides = {}) => pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid, mergeable: 'MERGEABLE', timelineItems: { nodes: [] }, author: { login: 'someone' }, files: { totalCount: 1, nodes: [{ path: 'docs/task-list/2026-11.md' }] }, ...overrides });

test('選定 段3: 月別ファイル・索引を変える bot でない PR は mergeable・予約に関係なく対象（trigger=ledger-edit）。bot の PR と台帳を触らない PR は対象外', () => {
  const human = pr({ number: 1, mergeable: 'MERGEABLE', timelineItems: { nodes: [] }, author: { login: 'someone' }, files: { totalCount: 2, nodes: [{ path: 'docs/task-list/2026-11.md' }, { path: 'scripts/x.mjs' }] } });
  const index = pr({ number: 2, mergeable: 'UNKNOWN', timelineItems: { nodes: [] }, author: { login: 'someone' }, files: { totalCount: 1, nodes: [{ path: 'docs/task-list.md' }] } });
  const bot = pr({ number: 3, mergeable: 'CONFLICTING', autoMergeRequest: { enabledAt: 'x' }, author: { login: 'mannschaft-ledger-bot' }, files: { totalCount: 1, nodes: [{ path: 'docs/task-list/2026-11.md' }] } });
  const untouched = pr({ number: 4, mergeable: 'MERGEABLE', timelineItems: { nodes: [] }, author: { login: 'someone' }, files: { totalCount: 1, nodes: [{ path: 'scripts/x.mjs' }] } });
  const changesOnly = pr({ number: 5, mergeable: 'MERGEABLE', timelineItems: { nodes: [] }, author: { login: 'someone' }, files: { totalCount: 1, nodes: [{ path: 'docs/task-list/changes/CMP-261124-0001--20261124T000000Z--000001.md' }] } });
  const tooMany = pr({ number: 6, mergeable: 'MERGEABLE', timelineItems: { nodes: [] }, author: { login: 'someone' }, files: { totalCount: 150, nodes: [{ path: 'scripts/x.mjs' }] } });
  const conflict = pr({ number: 7, author: { login: 'someone' }, files: { totalCount: 1, nodes: [{ path: 'README.md' }] } });
  const { candidates, skipped } = selectCandidates([human, index, bot, untouched, changesOnly, tooMany, conflict]);
  assert.deepEqual(candidates.map((p) => [p.number, p.autofixTrigger]), [[1, 'ledger-edit'], [2, 'ledger-edit'], [6, 'ledger-edit'], [7, 'conflict']]);
  assert.match(skipped.find((s) => s.number === 3).reason, /台帳 bot/);
});

test('統合 AC-12a: main が該当行を変えていない旧手順 PR（月別の行更新＋行追加）は申告へ変換し、月別ファイルは main に戻して push する。予約の意思が無ければ予約しない', async () => {
  const repos = setupReposFiles({
    base: splitBase,
    feature: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P2 実装中'), row('CMP-261124-1001', 'P3 未着手')) },
    main: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P3 未着手'), row('CMP-261124-2002', 'P2 未着手')) },
  });
  try {
    const env = portEnv2(repos);
    ensureTextMergeAttribute(makeRealGit(repos.runner));
    const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'fixed', JSON.stringify(result));
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), result.mergeCommit);
    const mainOid = sh(repos.origin, 'rev-parse', 'refs/heads/main');
    const rawAfter = await rawTreeLedger(env.ops, result.mergeCommit);
    const rawMain = await rawTreeLedger(env.ops, mainOid);
    assert.deepEqual(rawAfter.rawFiles, rawMain.rawFiles, '月別ファイル・索引は main の内容に戻る');
    const changes = changeFilesAt(env.ops, result.mergeCommit).map(([, c]) => c).sort();
    assert.deepEqual(changes, [
      chAddT(row('CMP-261124-1001', 'P3 未着手'), 'CMP-261124-1001'),
      chUpdT(row('CMP-261124-0002', 'P3 未着手'), row('CMP-261124-0002', 'P2 実装中'), 'CMP-261124-0002'),
    ].sort(), 'base は分岐点の実効行から計算する');
    const after = await readTreeLedger(env.ops, result.mergeCommit);
    assert.deepEqual(after.changes.problems, []);
    assert.equal(after.rows.find((r) => r.id === 'CMP-261124-0002').line, row('CMP-261124-0002', 'P2 実装中'));
    assert.ok(after.rows.some((r) => r.id === 'CMP-261124-1001') && after.rows.some((r) => r.id === 'CMP-261124-2002'));
    // 変換後の head は施行後の PR ゲートの等式（分岐点 = 取り込んだ main）を満たす
    const mainLedger = await readTreeLedger(env.ops, mainOid);
    assert.deepEqual(checkVirtualHead({ mergeBase: mainLedger, base: mainLedger, head: after }).violations, []);
    assert.deepEqual(env.autoMergeCalls, [], 'マージ待ちの意思が無い PR は予約しない');
    const comment = env.comments.find((b) => b.includes(FIX_MARKER));
    assert.ok(comment && /申告/.test(comment) && comment.includes('CMP-261124-1001') && comment.includes('CMP-261124-0002'), comment);
    assert.match(sh(repos.runner, 'log', '-1', '--format=%B', result.mergeCommit), /申告/);
  } finally { repos.cleanup(); }
});

test('統合 AC-12b: main が既に同じ結果（同じ行更新）なら申告を作らず、月別ファイルを main に戻すだけ', async () => {
  const edited = month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P2 実装中'));
  const repos = setupReposFiles({ base: splitBase, feature: { 'docs/task-list/2026-11.md': edited }, main: { 'docs/task-list/2026-11.md': edited, 'README.md': 'main\n' } });
  try {
    const env = portEnv2(repos);
    const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'fixed', JSON.stringify(result));
    assert.deepEqual(changeFilesAt(env.ops, result.mergeCommit), [], '申告不要');
    const mainOid = sh(repos.origin, 'rev-parse', 'refs/heads/main');
    assert.deepEqual((await rawTreeLedger(env.ops, result.mergeCommit)).rawFiles, (await rawTreeLedger(env.ops, mainOid)).rawFiles);
  } finally { repos.cleanup(); }
});

test('統合 AC-12c: 分岐点・main・PR の三者が異なる行更新はコメントのみで push しない（同じ head に1回だけ）', async () => {
  const repos = setupReposFiles({
    base: splitBase,
    feature: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P2 実装中')) },
    main: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', '完了（main で更新）')) },
  });
  try {
    const env = portEnv2(repos);
    const before = sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x');
    const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'skip-port-unportable', JSON.stringify(result));
    assert.match(result.reason, /競合.*CMP-261124-0002/);
    assert.equal(env.comments.length, 1);
    assert.match(env.comments[0], /task-list-ledger\.mjs (add|update)/);
    await processPullRequest(candidate, env.deps);
    assert.equal(env.comments.length, 1, '同じ head には2回コメントしない');
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), before);
  } finally { repos.cleanup(); }
});

test('統合 AC-12c: main が既に同じ ID を別内容で追加していれば（三者相違）コメントのみ', async () => {
  const repos = setupReposFiles({
    base: splitBase,
    feature: { 'docs/task-list/2026-12.md': monthDec(row('CMP-261201-1001', 'P3 未着手')) },
    main: { [CHG + 'CMP-261201-1001--20261201T000000Z--000001.md']: chAddT(row('CMP-261201-1001', 'P2 実装中'), 'CMP-261201-1001') },
  });
  try {
    const env = portEnv2(repos);
    const [candidate] = selectCandidates([ledgerEditPr(repos, { files: { totalCount: 1, nodes: [{ path: 'docs/task-list/2026-12.md' }] } })]).candidates;
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'skip-port-unportable', JSON.stringify(result));
    assert.match(result.reason, /競合.*CMP-261201-1001/);
  } finally { repos.cleanup(); }
});

test('統合 AC-12: 行削除・月別ファイルの行以外（見出し）の変更は人手扱いでコメントのみ', async () => {
  for (const [label, feature, pattern] of [
    ['行削除', { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了')) }, /削除/],
    ['見出しの変更', { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P3 未着手')).replace('# 2026-11', '# 2026-11 改') }, /行以外/],
  ]) {
    const repos = setupReposFiles({ base: splitBase, feature, main: { 'README.md': 'main\n' } });
    try {
      const env = portEnv2(repos);
      const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
      const result = await processPullRequest(candidate, env.deps);
      assert.equal(result.outcome, 'skip-port-unportable', label + ': ' + JSON.stringify(result));
      assert.match(result.reason, pattern, label);
      assert.equal(env.comments.length, 1, label);
      assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid, label);
    } finally { repos.cleanup(); }
  }
});

test('統合 AC-12: 分岐点で未畳み込みの申告がある行を月別で直接編集した PR は人手扱い（base を決められない）', async () => {
  const pending = CHG + 'CMP-261124-0002--20261124T000000Z--000001.md';
  const repos = setupReposFiles({
    base: { ...splitBase, [pending]: chUpdT(row('CMP-261124-0002', 'P3 未着手'), row('CMP-261124-0002', 'P2 実装中'), 'CMP-261124-0002') },
    feature: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P1 実装中')) },
    main: { 'README.md': 'main\n' },
  });
  try {
    const env = portEnv2(repos);
    const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'skip-port-unportable', JSON.stringify(result));
    assert.match(result.reason, /未畳み込み/);
  } finally { repos.cleanup(); }
});

test('統合 段3: 索引の前置きだけを変えた（月別ファイルを変えない）衝突なしの PR は何もしない（push もコメントもしない）', async () => {
  const repos = setupReposFiles({ base: splitBase, feature: { [LEDGER_PATH]: splitIndex + '\n追記した規約。\n' }, main: { 'README.md': 'main\n' } });
  try {
    const env = portEnv2(repos);
    const [candidate] = selectCandidates([ledgerEditPr(repos, { files: { totalCount: 1, nodes: [{ path: LEDGER_PATH }] } })]).candidates;
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'skip-nothing-to-port', JSON.stringify(result));
    assert.equal(env.comments.length, 0);
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid);
  } finally { repos.cleanup(); }
});

test('統合 段3（再検分 P2-3）: 衝突で脱落した旧手順 PR（予約の意思あり）でも、申告へ変換したら auto-merge は予約しない（作者が変換結果を確かめてから予約する）', async () => {
  const repos = setupReposFiles({
    base: splitBase,
    feature: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P3 未着手'), row('CMP-261124-1001', 'P3 未着手')) },
    main: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P3 未着手'), row('CMP-261124-2002', 'P2 未着手')) },
  });
  try {
    const env = portEnv2(repos);
    ensureTextMergeAttribute(makeRealGit(repos.runner));
    const [candidate] = selectCandidates([pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid, author: { login: 'someone' } })]).candidates;
    assert.equal(candidate.autofixTrigger, 'conflict');
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'fixed', JSON.stringify(result));
    assert.deepEqual(env.autoMergeCalls, [], '申告へ変換したときは予約の呼び出しが0回');
    assert.ok(env.comments.some((b) => /予約していません/.test(b) && /gh pr merge 101 --squash/.test(b)), env.comments.join('\n'));
    assert.equal(changeFilesAt(env.ops, result.mergeCommit).length, 1);
  } finally { repos.cleanup(); }
});


test('検分 P2: 新しい月のファイルを独自の前置き（雛形でない見出し・メモ）＋正しい行で作った PR は変換せず人手（前置きを黙って消す push をしない）', async () => {
  const custom = '# 独自の見出し\n\n大事なメモ（消えてはいけない）\n\n' + header + '\n' + row('CMP-261201-1001', 'P3 未着手') + '\n';
  const repos = setupReposFiles({ base: splitBase, feature: { 'docs/task-list/2026-12.md': custom }, main: { 'README.md': 'main\n' } });
  try {
    const env = portEnv2(repos);
    const [candidate] = selectCandidates([ledgerEditPr(repos, { files: { totalCount: 1, nodes: [{ path: 'docs/task-list/2026-12.md' }] } })]).candidates;
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'skip-port-unportable', JSON.stringify(result));
    assert.match(result.reason, /2026-12\.md.*雛形/);
    assert.equal(env.comments.length, 1);
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid, 'push しない');
  } finally { repos.cleanup(); }
});

test('検分 P2: 新しい月のファイルが雛形（現行・段3 以前の旧雛形）どおりなら変換する', async () => {
  const oldSkeleton = newFileSkeleton('docs/task-list/2026-12.md').replace(/\n\n[^\n]*規約は \[索引\]\(\.\.\/task-list\.md\) を参照。\n/, '\n\n新しい行は本ファイルの末尾に追加する。規約は [索引](../task-list.md) を参照。\n');
  assert.notEqual(oldSkeleton, newFileSkeleton('docs/task-list/2026-12.md'));
  for (const skeleton of [newFileSkeleton('docs/task-list/2026-12.md'), oldSkeleton]) {
    const repos = setupReposFiles({ base: splitBase, feature: { 'docs/task-list/2026-12.md': skeleton + row('CMP-261201-1001', 'P3 未着手') + '\n' }, main: { 'README.md': 'main\n' } });
    try {
      const env = portEnv2(repos);
      const [candidate] = selectCandidates([ledgerEditPr(repos, { files: { totalCount: 1, nodes: [{ path: 'docs/task-list/2026-12.md' }] } })]).candidates;
      const result = await processPullRequest(candidate, env.deps);
      assert.equal(result.outcome, 'fixed', JSON.stringify(result));
      assert.equal(changeFilesAt(env.ops, result.mergeCommit).length, 1);
      assert.equal(env.ops.readFile(result.mergeCommit, 'docs/task-list/2026-12.md'), null, 'main に無い月別ファイルは消して申告にする');
    } finally { repos.cleanup(); }
  }
});


test('再検分 P2-3: 旧単一ファイル配置の PR を申告へ変換したときも（衝突で脱落・予約の意思あり）予約しない。申告への変換を伴わない台帳衝突の解消は従来どおり予約し直す', async () => {
  const repos = setupReposFiles({
    base: { [LEDGER_PATH]: oldBase },
    feature: { [LEDGER_PATH]: ledger(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P2 実装中')) },
    main: mainSplit,
  });
  try {
    const env = portEnv2(repos);
    const result = await processPullRequest(pr({ headRefName: 'feature/1-x', headRefOid: repos.featureOid }), env.deps);
    assert.equal(result.outcome, 'fixed', JSON.stringify(result));
    assert.deepEqual(env.autoMergeCalls, []);
  } finally { repos.cleanup(); }
  // 対照: 申告への変換を伴わない台帳衝突の解消は予約し直す
  const env2 = mockEnv();
  const plain = await processPullRequest(pr(), env2.deps);
  assert.equal(plain.outcome, 'fixed');
  assert.ok(env2.calls.includes('enableAutoMerge'));
});

test('再検分 P3-1: 分岐点に対象 ID の申告（A→B→A の巻き戻し）があり main が畳み込んだ後に、旧 PR が月別で A→C に直したら人手', async () => {
  const A = row('CMP-261124-0002', 'P3 未着手');
  const B = row('CMP-261124-0002', 'P2 実装中');
  const C = row('CMP-261124-0002', 'P1 実装中');
  const c1 = CHG + 'CMP-261124-0002--20261124T000000Z--000001.md';
  const c2 = CHG + 'CMP-261124-0002--20261124T000001Z--000002.md';
  const repos = setupReposFiles({
    base: { ...splitBase, [c1]: chUpdT(A, B, 'CMP-261124-0002'), [c2]: chUpdT(B, A, 'CMP-261124-0002') },
    feature: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), C) },
    main: { [c1]: null, [c2]: null, 'README.md': 'main\n' },
  });
  try {
    const env = portEnv2(repos);
    const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'skip-port-unportable', JSON.stringify(result));
    assert.match(result.reason, /CMP-261124-0002.*申告/);
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid);
  } finally { repos.cleanup(); }
});

for (const [label, interfere] of [
  ['作者がブランチを祖先へ巻き戻した', (seed, base) => sh(seed, 'push', '-q', '-f', 'origin', base + ':refs/heads/feature/1-x')],
  ['ブランチが削除された', (seed) => sh(seed, 'push', '-q', 'origin', ':refs/heads/feature/1-x')],
  ['作者が先に別の commit を push した', (seed) => {
    sh(seed, 'checkout', '-q', 'feature/1-x');
    writeFileSync(join(seed, 'NOTE.md'), 'author\n');
    sh(seed, '-c', 'user.name=t', '-c', 'user.email=t@example.com', 'add', '-A');
    sh(seed, '-c', 'user.name=t', '-c', 'user.email=t@example.com', 'commit', '-q', '-m', 'author');
    sh(seed, 'push', '-q', 'origin', 'feature/1-x');
  }],
]) {
  test('再検分 P2-2: 取得時の head を lease にした push なので、' + label + 'ときは push を拒否して次回に回す', async () => {
    const repos = setupReposFiles({
      base: splitBase,
      feature: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P2 実装中')) },
      main: { 'README.md': 'main\n' },
    });
    try {
      const env = portEnv2(repos);
      const seed = join(repos.root, 'seed');
      const baseCommit = sh(seed, 'rev-parse', 'main~1');
      const realPush = env.ops.push;
      const pushes = [];
      env.deps.gitOps = { ...env.ops, push: (...args) => { pushes.push(args); interfere(seed, baseCommit); return realPush(...args); } };
      const before = () => spawnSync('git', ['rev-parse', '--verify', '-q', 'refs/heads/feature/1-x'], { cwd: repos.origin, encoding: 'utf8' }).stdout.trim();
      const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
      const result = await processPullRequest(candidate, env.deps);
      assert.equal(pushes.length, 1);
      assert.equal(pushes[0][2], repos.featureOid, 'lease は取得時の head');
      assert.equal(result.outcome, 'skip-push-rejected', JSON.stringify(result));
      const now = before();
      if (now) assert.doesNotMatch(sh(repos.origin, 'log', '-1', '--format=%B', now), new RegExp(FIX_COMMIT_TRAILER), 'bot の commit は入っていない');
      assert.deepEqual(env.autoMergeCalls, []);
    } finally { repos.cleanup(); }
  });
}


// ---------------------------------------------------------------------------
// 3回目の検分 B: 変換前から auto-merge 予約済みの旧手順 PR は、push の前に予約を解除し、解除を確かめられなければ push しない。queue 中は触らない
// ---------------------------------------------------------------------------

function reservedEnv(repos, { disable = { ok: true }, stillEnabled = false } = {}) {
  const env = portEnv2(repos);
  env.order = [];
  env.deps.ghOps.disableAutoMerge = (p) => { env.order.push('disable'); return disable; };
  env.deps.ghOps.autoMergeEnabled = (p) => { env.order.push('state'); return stillEnabled; };
  // push 直前の取り直しも、解除の後は解除の結果（stillEnabled）を返す
  env.deps.ghOps.pullRequestState = (p) => ({ ...liveState(p), autoMergeEnabled: env.order.includes('disable') ? stillEnabled === true : p.autoMergeRequest != null });
  const realPush = env.ops.push;
  env.deps.gitOps = { ...env.ops, push: (...args) => { env.order.push('push'); return realPush(...args); } };
  return env;
}
const reservedSetup = () => setupReposFiles({
  base: splitBase,
  feature: { 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P2 実装中')) },
  main: { 'README.md': 'main\n' },
});

test('3回目の検分 B: 予約済みの旧手順 PR は push の前に予約を解除して確かめ、push 後に予約し直さない', async () => {
  const repos = reservedSetup();
  try {
    const env = reservedEnv(repos);
    const [candidate] = selectCandidates([ledgerEditPr(repos, { autoMergeRequest: { enabledAt: '2026-11-24T00:00:00Z' } })]).candidates;
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'fixed', JSON.stringify(result));
    assert.deepEqual(env.order, ['disable', 'state', 'push']);
    assert.deepEqual(env.autoMergeCalls, [], '予約は0回');
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), result.mergeCommit);
    const comment = env.comments.find((b) => b.includes(FIX_MARKER));
    assert.match(comment, /予約を解除しました/);
    assert.doesNotMatch(comment, /予約済みのまま/);
  } finally { repos.cleanup(); }
});

for (const [label, opts] of [['解除が失敗した', { disable: { ok: false, error: 'boom' } }], ['解除後も予約が残っている（確かめられない）', { stillEnabled: true }], ['予約の状態を取得できない', { stillEnabled: null }]]) {
  test('3回目の検分 B: ' + label + 'ときは push しない', async () => {
    const repos = reservedSetup();
    try {
      const env = reservedEnv(repos, opts);
      const [candidate] = selectCandidates([ledgerEditPr(repos, { autoMergeRequest: { enabledAt: '2026-11-24T00:00:00Z' } })]).candidates;
      const result = await processPullRequest(candidate, env.deps);
      assert.equal(result.outcome, 'skip-automerge-disable-failed', JSON.stringify(result));
      assert.ok(!env.order.includes('push'));
      assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid);
    } finally { repos.cleanup(); }
  });
}

test('3回目の検分 B: merge queue に入っている PR は選ばず、渡されても触らない（git も gh も呼ばない）', async () => {
  const queued = pr({ number: 9, mergeable: 'MERGEABLE', isInMergeQueue: true, autoMergeRequest: { enabledAt: 'x' }, author: { login: 'someone' }, files: { totalCount: 1, nodes: [{ path: 'docs/task-list/2026-11.md' }] } });
  const { candidates, skipped } = selectCandidates([queued]);
  assert.equal(candidates.length, 0);
  assert.match(skipped[0].reason, /merge queue/);
  const env = mockEnv();
  const result = await processPullRequest({ ...queued, autofixTrigger: 'ledger-edit' }, env.deps);
  assert.equal(result.outcome, 'skip-in-merge-queue');
  assert.deepEqual(env.calls, []);
});


// ---------------------------------------------------------------------------
// 4回目の検分 P2-B: 一覧の取得後に予約・queue 投入・head の移動が起きても、push の直前に PR の状態を取り直して判断する
// ---------------------------------------------------------------------------

function lateEnv(repos, state) {
  const env = reservedEnv(repos);
  env.deps.ghOps.pullRequestState = (p) => { env.order.push('state-refresh'); return typeof state === 'function' ? state(p) : state; };
  return env;
}

test('4回目の検分 P2-B: 一覧の取得後に auto-merge が予約されたら、push の直前に気づいて解除→再確認してから push する', async () => {
  const repos = reservedSetup();
  try {
    const env = lateEnv(repos, (p) => ({ ...liveState(p), autoMergeEnabled: !env.order.includes('disable') }));
    const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates; // 一覧では予約なし
    assert.equal(candidate.autoMergeRequest, null);
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'fixed', JSON.stringify(result));
    assert.deepEqual(env.order, ['state-refresh', 'disable', 'state', 'state-refresh', 'push'], '解除後にも対象条件を取り直す');
    assert.deepEqual(env.autoMergeCalls, []);
  } finally { repos.cleanup(); }
});

for (const [label, state, outcome] of [
  ['一覧の取得後に merge queue へ投入された', (p) => ({ ...liveState(p), isInMergeQueue: true, autoMergeEnabled: true }), 'skip-in-merge-queue'],
  ['PR の状態を取り直せない', () => null, 'skip-state-unavailable'],
  ['一覧の取得後に head が動いた', (p) => ({ ...liveState(p), headRefOid: 'f'.repeat(40) }), 'skip-head-moved'],
  ['一覧の取得後に向き先（base）を main 以外へ変えた', (p) => ({ ...liveState(p), baseRefName: 'develop' }), 'skip-target-changed'],
  ['一覧の取得後に no-ledger-autofix ラベルが付いた', (p) => ({ ...liveState(p), labels: ['no-ledger-autofix'] }), 'skip-target-changed'],
  ['head のブランチ名が変わった', (p) => ({ ...liveState(p), headRefName: 'feature/other' }), 'skip-target-changed'],
  ['head が別リポジトリ（fork）になった', (p) => ({ ...liveState(p), isCrossRepository: true }), 'skip-target-changed'],
]) {
  test('4回目の検分 P2-B: ' + label + 'ときは push の直前で中止する', async () => {
    const repos = reservedSetup();
    try {
      const env = lateEnv(repos, state);
      const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
      const result = await processPullRequest(candidate, env.deps);
      assert.equal(result.outcome, outcome, JSON.stringify(result));
      assert.ok(!env.order.includes('push'));
      assert.ok(!env.order.includes('disable'));
      assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid);
    } finally { repos.cleanup(); }
  });
}


test('5回目の検分 P2: 予約を解除したあと、push の前に対象条件（base=main・同一 repo・ラベル無し・ブランチ名・head・queue）をもう一度確かめ、外れたら push しない', async () => {
  const repos = reservedSetup();
  try {
    let calls = 0;
    const env = lateEnv(repos, (p) => (++calls === 1 ? { ...liveState(p), autoMergeEnabled: true } : { ...liveState(p), autoMergeEnabled: false, baseRefName: 'develop' }));
    const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'skip-target-changed', JSON.stringify(result));
    assert.deepEqual(env.order, ['state-refresh', 'disable', 'state', 'state-refresh']);
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid);
  } finally { repos.cleanup(); }
});


// 6回目の検分 P2: 予約を解除したあとの最後の取り直しで「予約が無効」を push の必須条件にし、解除後に中止したら PR に通知する
for (const [label, second, outcome, reasonPattern] of [
  ['解除後に作者が予約し直した', (p) => ({ ...liveState(p), autoMergeEnabled: true }), 'skip-reserved-again', /予約し直/],
  ['解除後に head が動いた', (p) => ({ ...liveState(p), autoMergeEnabled: false, headRefOid: 'f'.repeat(40) }), 'skip-head-moved', /head が動いた/],
]) {
  test('6回目の検分 P2: ' + label + 'ときは push せず、予約を解除したこと・中止の理由・予約し直す方法を PR に通知する', async () => {
    const repos = reservedSetup();
    try {
      let calls = 0;
      const env = lateEnv(repos, (p) => (++calls === 1 ? { ...liveState(p), autoMergeEnabled: true } : second(p)));
      const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
      const result = await processPullRequest(candidate, env.deps);
      assert.equal(result.outcome, outcome, JSON.stringify(result));
      assert.ok(!env.order.includes('push'));
      assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid);
      const notice = env.comments.find((b) => /予約を解除/.test(b));
      assert.ok(notice, env.comments.join('\n'));
      assert.match(notice, reasonPattern);
      assert.match(notice, /gh pr merge 101 --squash/);
    } finally { repos.cleanup(); }
  });
}


// 7回目の検分 P2: 予約解除 API の成功以降のすべての中止経路で、状態別の中止通知を1つの共通関数から出す
for (const [label, setup, outcome, statePattern] of [
  ['解除後の取り直しで PR の状態を取得できない（状態不明）', (env) => { let n = 0; env.deps.ghOps.pullRequestState = (p) => (++n === 1 ? { ...liveState(p), autoMergeEnabled: true } : null); }, 'skip-state-unavailable', /予約の状態を確認できません/],
  ['解除後の push が workflow 権限不足で拒否された（解除済み）', (env) => {
    env.deps.ghOps.pullRequestState = (p) => ({ ...liveState(p), autoMergeEnabled: !env.order.includes('disable') });
    env.deps.gitOps = { ...env.deps.gitOps, push: () => { env.order.push('push'); return { ok: false, reason: 'refusing to allow a GitHub App to create or update workflow .github/workflows/x.yml without `workflows` permission' }; } };
  }, 'skip-workflow-permission', /予約は解除されたまま/],
  ['解除後に作者が予約し直した（再予約済み）', (env) => { let n = 0; env.deps.ghOps.pullRequestState = (p) => ({ ...liveState(p), autoMergeEnabled: ++n !== 0 }); }, 'skip-reserved-again', /予約は作者により入っています/],
  ['解除 API は成功したが、予約の状態を確かめられない（状態不明）', (env) => { env.deps.ghOps.pullRequestState = (p) => ({ ...liveState(p), autoMergeEnabled: true }); env.deps.ghOps.autoMergeEnabled = () => { env.order.push('state'); return null; }; }, 'skip-automerge-disable-failed', /予約の状態を確認できません/],
]) {
  test('7回目の検分 P2: ' + label + 'ときも、共通の中止通知を状態別の文面で出す', async () => {
    const repos = reservedSetup();
    try {
      const env = reservedEnv(repos);
      setup(env);
      const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
      const result = await processPullRequest(candidate, env.deps);
      assert.equal(result.outcome, outcome, JSON.stringify(result));
      assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid);
      const notices = env.comments.filter((b) => b.includes(ABORT_AFTER_DISABLE_MARKER));
      assert.equal(notices.length, 1, env.comments.join('\n'));
      assert.match(notices[0], statePattern);
      assert.match(notices[0], /gh pr merge 101 --squash/);
      assert.equal(result.reservationDisabled, true);
    } finally { repos.cleanup(); }
  });
}

test('7回目の検分 P2: 予約解除 API 自体が失敗したときは解除していないので、中止通知は出さない', async () => {
  const repos = reservedSetup();
  try {
    const env = reservedEnv(repos, { disable: { ok: false, error: 'boom' } });
    env.deps.ghOps.pullRequestState = (p) => ({ ...liveState(p), autoMergeEnabled: true });
    const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'skip-automerge-disable-failed');
    assert.equal(env.comments.filter((b) => b.includes(ABORT_AFTER_DISABLE_MARKER)).length, 0);
  } finally { repos.cleanup(); }
});


// 8回目の検分 P2: 新配置では union を使わない。索引の同じ規約行を両側で別内容に変えた PR は、月別の直接編集があっても push せずコメント
test('8回目の検分 P2: main と PR が索引の同じ規約行を別内容に置き換え、PR が月別行も直接編集した → union で両方を残して push しない（コメントのみ）', async () => {
  const rule = (s) => '# 台帳（索引）\n\n規約: ' + s + '\n';
  const repos = setupReposFiles({
    base: { ...splitBase, [LEDGER_PATH]: rule('元の規約') },
    feature: { [LEDGER_PATH]: rule('PR 側の規約'), 'docs/task-list/2026-11.md': month(row('CMP-261124-0001', '完了'), row('CMP-261124-0002', 'P2 実装中')) },
    main: { [LEDGER_PATH]: rule('main 側の規約') },
  });
  try {
    const env = portEnv2(repos);
    ensureTextMergeAttribute(makeRealGit(repos.runner));
    const [candidate] = selectCandidates([ledgerEditPr(repos)]).candidates;
    const result = await processPullRequest(candidate, env.deps);
    assert.equal(result.outcome, 'skip-index-conflict', JSON.stringify(result));
    assert.equal(sh(repos.origin, 'rev-parse', 'refs/heads/feature/1-x'), repos.featureOid, 'push しない');
    assert.equal(env.comments.length, 1);
    assert.match(env.comments[0], /docs\/task-list\.md/);
    assert.match(env.comments[0], /手で/);
    await processPullRequest(candidate, env.deps);
    assert.equal(env.comments.length, 1, '同じ head には1回だけ');
  } finally { repos.cleanup(); }
});

test('8回目の検分 P2: 自動修復は台帳に merge=union を使わない（.git/info/attributes は merge=text で、リポジトリ側の union も上書きする）', () => {
  const root = mkdtempSync(join(tmpdir(), 'ledger-attr-'));
  try {
    spawnSync('git', ['init', '-q', root]);
    const git = makeRealGit(root);
    ensureTextMergeAttribute(git);
    ensureTextMergeAttribute(git);
    const attrs = readFileSync(join(root, '.git', 'info', 'attributes'), 'utf8');
    assert.doesNotMatch(attrs, /merge=union/);
    assert.equal(attrs.split('\n').filter((l) => l === 'docs/task-list.md merge=text').length, 1);
    assert.equal(attrs.split('\n').filter((l) => l === 'docs/task-list/*.md merge=text').length, 1);
  } finally { rmSync(root, { recursive: true, force: true }); }
});
