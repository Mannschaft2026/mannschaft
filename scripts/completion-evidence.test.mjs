import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { spawnSync } from 'node:child_process';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';
import * as validator from './completion-evidence.mjs';
import {
  parseTaskList,
  selectEvidencePaths,
  validateCompletionChanges,
  validateEvidence,
} from './completion-evidence.mjs';

const headers = '| ID | 戦役 | 状態 | 依存 | 完了条件 | 証拠(PR/テスト) | 台帳 |\n|---|---|---|---|---|---|---|';
const row = (state, evidence = '説明') => `| CMP-260101-0101 | 戦役 | ${state} | — | 条件 | ${evidence} | ledger |`;
const base = `${headers}\n${row('実装中')}\n`;
const proofLink = '[証拠](evidence/CMP-260101-0101.json)';
const passed = { status: 'passed', evidence: 'scripts/check.mjs' };
const n_a = { status: 'not-applicable', reason: '対象外', scope: 'tooling' };
const evidence = {
  schemaVersion: 1,
  cmpId: 'CMP-260101-0101',
  scope: 'tooling',
  implementation: { pr: 42, sha: 'a'.repeat(40) },
  acceptanceCriteria: [{ id: 'AC-1', description: '検査する', tests: [{ name: 'unit', evidence: 'scripts/check.mjs' }] }],
  ci: [{ runId: 100 }],
  stages: { review: passed, real: n_a, exploratory: n_a },
  regressions: [],
};
const validationOptions = {
  repository: 'owner/repo',
  fileExists: (path) => path === 'scripts/check.mjs',
  implementation: { repository: 'owner/repo', merged: true, sha: 'a'.repeat(40), checks: ['success'], files: ['scripts/check.mjs'] },
  runs: new Map([[100, { repository: 'owner/repo', sha: 'a'.repeat(40), conclusion: 'success' }]]),
};

const completed = `${headers}\n${row('完了', proofLink)}\n`;
const oldCompleted = `${headers}\n${row('完了')}\n`;
const proofPath = 'docs/evidence/CMP-260101-0101.json';
const ancestry = ancestorTaskList => ({ ...validationOptions, ancestorTaskList });

test('1957 AC2: mainだけの完了行・完了化・リンク追加はPRの削除にしない', () => {
  for (const ancestor of [headers, base, oldCompleted]) {
    assert.deepEqual(selectEvidencePaths(completed, ancestor, [], ancestry(ancestor)), []);
    assert.doesNotThrow(() => validateCompletionChanges(completed, ancestor, {}, ancestry(ancestor)));
  }
});

test('1957 AC3: PR自身の行・リンク・JSON削除とmain-onlyへの競合変更は拒否', () => {
  for (const head of [headers, oldCompleted, `${headers}\n${row('完了', '説明変更')}\n`]) {
    assert.throws(() => selectEvidencePaths(completed, head, [], ancestry(completed)), /削除/);
    assert.throws(() => validateCompletionChanges(completed, head, {}, ancestry(completed)), /削除/);
  }
  const conflictingHead = `${headers}\n${row('実装中', 'PR側の注記変更')}\n`;
  assert.throws(() => selectEvidencePaths(completed, conflictingHead, [], ancestry(base)), /削除/);
  assert.throws(() => validateCompletionChanges(completed, conflictingHead, {}, ancestry(base)), /削除/);
  for (const change of ['modified', 'removed', 'renamed']) {
    // 行はancestorから無変更でも、PRのJSON操作があればmain-only免除を使わない。
    assert.throws(() => selectEvidencePaths(completed, oldCompleted, [proofPath], ancestry(oldCompleted)), /削除/, change);
    assert.throws(() => validateCompletionChanges(completed, oldCompleted, {}, {
      ...ancestry(oldCompleted), evidenceChanged: new Set([proofPath]),
      evidenceDeleted: new Set(change === 'modified' ? [] : [proofPath]),
    }), /削除/, change);
  }
});

test('1957 AC4: mainも完了済でもPR自身の新完了は祖先から検出して検査', () => {
  for (const ancestor of [base, oldCompleted]) {
    assert.deepEqual(selectEvidencePaths(completed, completed, [], ancestry(ancestor)), [proofPath]);
    assert.throws(() => validateCompletionChanges(completed, completed, {}, ancestry(ancestor)), /JSON/);
    assert.doesNotThrow(() => validateCompletionChanges(completed, completed, { [proofPath]: evidence }, ancestry(ancestor)));
  }
});

// 実workflow scriptを実行する。GitHub APIだけをスタブし、trusted validatorは実物をimportする。
async function runCompletionWorkflow(action, { ancestor = oldCompleted, head = oldCompleted, files = [], changedFiles = files.length, compareError, invalidAncestor, missingAncestor = false } = {}) {
  const workflow = readFileSync(new URL('../.github/workflows/task-list-pr-gate.yml', import.meta.url), 'utf8');
  // 先頭に最新 PR 取得ステップがあるため、対象ステップ名で抽出する（CMP-261124-1222）。
  const stepBlock = workflow.replaceAll('\r\n', '\n').split(/\n(?=      - name: )/).find(block => block.startsWith('      - name: Validate registration and completion evidence'));
  // script ブロックは字下げ12桁の行が続く範囲だけ（後続ステップの前のコメント行を含めない。CMP-261203-1110 で報告ステップが後ろに付いた）。
  const scriptLines = [];
  for (const line of stepBlock.split('          script: |\n')[1].split('\n')) {
    if (line.trim() !== '' && !line.startsWith('            ')) break;
    scriptLines.push(line.replace(/^            /, ''));
  }
  const script = scriptLines.join('\n');
  const refs = { ['a'.repeat(40)]: completed, ['b'.repeat(40)]: head, ['c'.repeat(40)]: ancestor };
  const calls = [];
  const github = {
    paginate: async (fn, args) => fn(args),
    rest: {
      pulls: { listFiles: async () => files },
      repos: {
        compareCommitsWithBasehead: async ({ basehead }) => {
          calls.push(basehead);
          if (compareError) throw new Error('compare unavailable');
          return { data: { merge_base_commit: { sha: invalidAncestor ? 'not-a-sha' : 'c'.repeat(40) } } };
        },
        getContent: async ({ path, ref }) => {
          // 台帳は GraphQL（Tree entries 一括）で読む（CMP-261124-1222 ④）。Contents API で台帳を読んだら失敗にする。
          throw new Error(`Unexpected data read: ${path}@${ref}`);
        },
      },
    },
    // 台帳の取得（1参照1回）。旧配置なので docs/task-list/ は無い（dir: null）。共通祖先の索引が無い場合は index: null。
    graphql: async (query, { commit }) => {
      if (!(commit in refs)) throw new Error(`Unexpected ledger read: ${commit}`);
      const index = missingAncestor && commit === 'c'.repeat(40) ? null
        : { __typename: 'Blob', oid: 'oid-' + commit, text: refs[commit], isTruncated: false, isBinary: false, byteSize: Buffer.byteLength(refs[commit]) };
      return { repository: { commit: { __typename: 'Commit', oid: commit }, index, dir: null } };
    },
  };
  // CMP-261203-1110: ゲートは受付 workflow（pull_request の action）の完了を workflow_run で受け、取得ステップが API から取り直した PR を LATEST_PULL で渡す。
  const context = { eventName: 'workflow_run', repo: { owner: 'owner', repo: 'repo' }, payload: {
    workflow_run: { event: 'pull_request', action, head_sha: 'b'.repeat(40) },
  } };
  const latestPull = { number: 1957, changed_files: changedFiles, created_at: '2026-11-15T00:00:00Z', base: { sha: 'a'.repeat(40), ref: 'main' }, head: { sha: 'b'.repeat(40) } };
  const core = { info() {}, notice() {}, warning() {}, error() {}, setOutput() {}, setFailed(message) { throw new Error(message); } };
  const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
  process.env.LATEST_PULL = JSON.stringify(latestPull);
  try {
    await new AsyncFunction('require', 'github', 'context', 'core', script)(createRequire(import.meta.url), github, context, core);
  } finally {
    delete process.env.LATEST_PULL;
  }
  assert.deepEqual(calls, [`${'a'.repeat(40)}...${'b'.repeat(40)}`]);
}

for (const action of ['ready_for_review', 'edited', 'synchronize']) {
  test(`1957 AC1/5: ${action}で実workflowがmain-onlyを許し真削除を拒否`, async () => {
    await runCompletionWorkflow(action);
    await assert.rejects(runCompletionWorkflow(action, { ancestor: completed, head: oldCompleted }), /削除/);
    await assert.rejects(runCompletionWorkflow(action, { compareError: true }), /compare unavailable/);
    await assert.rejects(runCompletionWorkflow(action, { missingAncestor: true }), /ancestor|共通祖先/);
    await assert.rejects(runCompletionWorkflow(action, { invalidAncestor: true }), /ancestor/);
    for (const changedFiles of [null, -1, 1.5, '0', 1]) {
      await assert.rejects(runCompletionWorkflow(action, { changedFiles }), /incomplete/);
    }
    for (const status of ['modified', 'removed', 'renamed']) {
      await assert.rejects(runCompletionWorkflow(action, { files: [{
        filename: status === 'renamed' ? 'docs/evidence/moved.json' : proofPath,
        previous_filename: status === 'renamed' ? proofPath : undefined, status,
      }] }), /削除/, status);
    }
  });
}

test('台帳をエスケープ済み縦棒込みで7列に分解しCMP重複を検出する', () => {
  const parsed = parseTaskList(`${headers}\n${row('実装中', '文字列 a\\|b')}\n`);
  assert.equal(parsed.rows[0].cells.length, 7);
  assert.equal(parsed.rows[0].cells[5], '文字列 a|b');
  assert.throws(() => parseTaskList(`${headers}\n${row('実装中')}\n${row('完了')}\n`), /重複/);
  assert.throws(() => parseTaskList(`${headers}\n| CMP-260101-0101 | x | 完了 | only | 5 |\n`), /7列/);
});

test('状態先頭の優先度 P1〜P5 を state から除き priority へ分離する（CMP-261106-0049）', () => {
  const parse = (state) => parseTaskList(`${headers}
${row(state)}
`).rows[0];
  assert.equal(parse('P4 実装中').state, '実装中');
  assert.equal(parse('P4 実装中').priority, 'P4');
  assert.equal(parse('**P1 保留**').state, '保留');
  assert.equal(parse('**P1 保留**').priority, 'P1');
  assert.equal(parse('実装中').priority, null);
  assert.equal(parse('P2 完了（PR #1）').state, '完了（PR #1）');
  assert.equal(validator.isComplete(parse('P2 完了（PR #1）').state), true);
  assert.equal(validator.isComplete(parse('P3 未着手').state), false);
});

test('証拠列のMarkdown destinationを相対pathとして解決し、外部URL内の文字列を誤認しない', () => {
  const taskListRelativeLink = `${headers}\n${row('完了', '[証拠](evidence/CMP-260101-0101.json)')}\n`;
  assert.deepEqual(selectEvidencePaths(base, taskListRelativeLink), ['docs/evidence/CMP-260101-0101.json']);
  const external = `${headers}\n${row('実装中', '[外部](https://example.com/docs/evidence/CMP-260101-0101.json)')}\n`;
  assert.deepEqual(selectEvidencePaths(external, external), []);
});

test('未完了から完了への遷移に証拠が必要', () => {
  assert.throws(() => validateCompletionChanges(base, `${headers}\n${row('完了')}\n`, {}, validationOptions), /証拠JSON/);
  assert.throws(() => validateCompletionChanges(base, `${headers}\n${row('完了', proofLink)}\n`, { 'docs/evidence/CMP-260101-0101.json': { ...evidence, acceptanceCriteria: [] } }, validationOptions), /acceptanceCriteria/);
});

test('既存完了行の移動・注記変更は免責だが証拠JSON改変は再検査する', () => {
  const old = `${headers}\n${row('完了', proofLink)}\n`;
  const moved = `${headers}\n\n${row('完了', `${proofLink} 注記`)}\n`;
  assert.doesNotThrow(() => validateCompletionChanges(old, moved, {}, validationOptions));
  assert.throws(() => validateCompletionChanges(old, moved, { 'docs/evidence/CMP-260101-0101.json': { ...evidence, schemaVersion: 2 } }, { ...validationOptions, evidenceChanged: new Set(['docs/evidence/CMP-260101-0101.json']) }), /schemaVersion/);
});

test('JSONの空・null・AC重複・実装SHA差・CI失敗を拒否する', () => {
  assert.throws(() => validateEvidence(null, 'CMP-260101-0101', validationOptions), /JSON/);
  assert.throws(() => validateEvidence({ ...evidence, acceptanceCriteria: [] }, 'CMP-260101-0101', validationOptions), /acceptanceCriteria/);
  assert.throws(() => validateEvidence({ ...evidence, acceptanceCriteria: [evidence.acceptanceCriteria[0], evidence.acceptanceCriteria[0]] }, 'CMP-260101-0101', validationOptions), /重複/);
  assert.throws(() => validateEvidence({ ...evidence, implementation: { ...evidence.implementation, sha: 'b'.repeat(40) } }, 'CMP-260101-0101', validationOptions), /SHA/);
  const failedRuns = { ...validationOptions, runs: new Map([[100, { repository: 'owner/repo', sha: 'a'.repeat(40), conclusion: 'failure' }]]) };
  assert.throws(() => validateEvidence(evidence, 'CMP-260101-0101', failedRuns), /CI/);
  assert.throws(() => validateEvidence({ ...evidence, acceptanceCriteria: [{ ...evidence.acceptanceCriteria[0], tests: [{ name: 'escape', evidence: '../secret.txt' }] }] }, 'CMP-260101-0101', validationOptions), /パストラバーサル/);
  const skippedChecks = { ...validationOptions, implementation: { ...validationOptions.implementation, checks: ['success', 'skipped', 'neutral'] } };
  assert.doesNotThrow(() => validateEvidence(evidence, 'CMP-260101-0101', skippedChecks));
  const failedChecks = { ...validationOptions, implementation: { ...validationOptions.implementation, checks: ['success', 'failure'] } };
  assert.throws(() => validateEvidence(evidence, 'CMP-260101-0101', failedChecks), /check/);
});

test('review必須passed、実機UIでは実機と探索passed、成功stageは証拠必須', () => {
  assert.throws(() => validateEvidence({ ...evidence, stages: { ...evidence.stages, review: n_a } }, 'CMP-260101-0101', validationOptions), /review/);
  assert.throws(() => validateEvidence({ ...evidence, scope: 'app' }, 'CMP-260101-0101', validationOptions), /実機/);
  assert.throws(() => validateEvidence({ ...evidence, stages: { ...evidence.stages, real: { status: 'pending' } } }, 'CMP-260101-0101', validationOptions), /passedまたはnot-applicable/);
  assert.throws(() => validateEvidence({ ...evidence, stages: { ...evidence.stages, review: { status: 'passed', evidence: '' } } }, 'CMP-260101-0101', validationOptions), /参照/);
});

test('過去完了の証拠link削除・差替えを拒否する', () => {
  const old = `${headers}\n${row('完了', proofLink)}\n`;
  assert.throws(() => validateCompletionChanges(old, `${headers}\n${row('完了', '説明のみ')}\n`, {}, validationOptions), /削除/);
  assert.throws(() => validateCompletionChanges(old, `${headers}\n${row('完了', '[証拠](docs/evidence/CMP-260101-0101-alt.json)')}\n`, {}, validationOptions), /一致/);
  assert.throws(() => validateCompletionChanges(old, old, {}, { ...validationOptions, evidenceDeleted: new Set(['docs/evidence/CMP-260101-0101.json']) }), /JSONを削除/);
});

test('実装PRのアプリ変更はapp必須、既知の基盤変更だけtoolingにできる', () => {
  assert.throws(() => validateEvidence({ ...evidence, scope: 'tooling' }, 'CMP-260101-0101', {
    ...validationOptions,
    implementation: { ...validationOptions.implementation, files: ['backend/src/Main.java'] },
  }), /scope/);
  assert.doesNotThrow(() => validateEvidence(evidence, 'CMP-260101-0101', validationOptions));
  assert.throws(() => validateEvidence({ ...evidence, scope: 'tooling' }, 'CMP-260101-0101', {
    ...validationOptions,
    implementation: { ...validationOptions.implementation, files: ['unknown/custom.yml'] },
  }), /scope/);
});

test('検証対象の証拠だけを選び、数百件の無関係な完了証拠をAPI対象にしない', () => {
  const historicalRows = Array.from({ length: 300 }, (_, index) => {
    const id = `CMP-${String(index).padStart(3, '0')}`;
    return `| ${id} | 過去 | **完了**（注記） | — | 条件 | 旧証拠 | ledger |`;
  }).join('\n');
  const historical = `${headers}\n${historicalRows}\n`;
  assert.deepEqual(selectEvidencePaths(historical, historical, ['docs/evidence/CMP-260101-0101.json']), []);
  assert.deepEqual(selectEvidencePaths(base, `${headers}\n${row('完了', proofLink)}\n`), ['docs/evidence/CMP-260101-0101.json']);
  const linked = `${headers}\n${row('完了', proofLink)}\n`;
  assert.deepEqual(selectEvidencePaths(linked, linked, ['docs/evidence/CMP-260101-0101.json']), ['docs/evidence/CMP-260101-0101.json']);
});

test('workflow_run のゲートは main の trusted validatorだけを実行しPR headを実行しない', () => {
  const workflow = readFileSync(new URL('../.github/workflows/task-list-pr-gate.yml', import.meta.url), 'utf8');
  // CMP-261203-1110: pull_request_target は public リポジトリで既定停止されたため、workflow_run（既定ブランチの定義で動く）へ移した。
  assert.match(workflow, /^  workflow_run:$/m);
  assert.doesNotMatch(workflow, /^  pull_request_target:$/m);
  assert.match(workflow, /actions: read/);
  assert.match(workflow, /ref: \$\{\{ github\.sha \}\}/);
  assert.doesNotMatch(workflow, /ref: \$\{\{ github\.event\.pull_request\.base\.sha/);
  assert.match(workflow, /latest\.base\.ref !== 'main'/);
  assert.match(workflow, /persist-credentials: false/);
  assert.match(workflow, /await import\(pathToFileURL\(validatorPath\)\.href\)/);
  assert.match(workflow, /selectEvidencePaths\(baseTaskList, headTaskList, changedEvidencePaths, \{ ancestorTaskList \}\)/);
  assert.match(workflow, /github\.rest\.git\.getTree/);
  assert.match(workflow, /github\.rest\.git\.getBlob/);
  assert.doesNotMatch(workflow, /github\.rest\.repos\.getContent\(\{ owner, repo, path: ref/);
  assert.match(workflow, /file\.status === 'removed'/);
  assert.match(workflow, /file\.previous_filename === validatorPathInBase/);
  assert.doesNotMatch(workflow, /execFileSync|execSync|pull\.head\.sha\s*\}\}/);
  assert.match(workflow, /github\.rest\.actions\.getWorkflowRun/);
});

test('AC-9: workflowはfilter all・paginate・世代判定・previous_filename・changed_files照合で実装PRを集める', () => {
  const workflow = readFileSync(new URL('../.github/workflows/task-list-pr-gate.yml', import.meta.url), 'utf8');
  assert.match(workflow, /github\.paginate\(github\.rest\.checks\.listForRef, \{ owner, repo, ref: implementationPr\.head\.sha, filter: 'all', per_page: 100 \}\)/);
  assert.match(workflow, /github\.paginate\(github\.rest\.repos\.listCommitStatusesForRef/);
  assert.match(workflow, /trustedValidator\.summarizeImplementationChecks\(\{ checkRuns, statuses, mergedAt: implementationPr\.merged_at, waivedFailures, supersededTaskListGateChecks, waivedTaskListGateFailure, masterApprovedCheckWaivers \}\)/);
  assert.match(workflow, /previous_filename: file\.previous_filename/);
  assert.match(workflow, /implementationFiles\.length !== implementationPr\.changed_files/);
  assert.doesNotMatch(workflow, /latestChecks/);
  // 既存の信頼境界（validator名・legacy backfill の制約）を維持する
  assert.match(workflow, /validatorPathInBase = 'scripts\/completion-evidence\.mjs'/);
  assert.match(workflow, /context\.ref !== 'refs\/heads\/main'/);
  assert.match(workflow, /Date\.parse\(pr\.created_at\) < rolloutAt/);
});

test('CLIはgit show経由の正例を通し、過去完了JSON削除を拒否する', async (t) => {
  const repo = await mkdtemp(join(tmpdir(), 'completion-evidence-cli-'));
  t.after(() => rm(repo, { recursive: true, force: true }));
  const git = (...args) => {
    const result = spawnSync('git', args, { cwd: repo, encoding: 'utf8' });
    assert.equal(result.status, 0, result.stderr);
    return result.stdout.trim();
  };
  git('init', '-q');
  await mkdir(join(repo, 'scripts'), { recursive: true });
  await mkdir(join(repo, 'docs', 'evidence'), { recursive: true });
  await writeFile(join(repo, 'scripts', 'acceptance.mjs'), 'export const checked = true;\n');
  await writeFile(join(repo, 'docs', 'evidence', 'review.md'), 'review record\n');
  await writeFile(join(repo, 'docs', 'task-list.md'), `${headers}\n${row('実装中')}\n`);
  git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', 'add', '.');
  git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', 'commit', '-qm', 'fixture implementation');
  const implementationSha = git('rev-parse', 'HEAD');
  const baseRef = implementationSha;
  await writeFile(join(repo, 'docs', 'task-list.md'), `${headers}\n${row('完了', '[証拠](evidence/CMP-260101-0101.json)')}\n`);
  await writeFile(join(repo, 'docs', 'evidence', 'CMP-260101-0101.json'), `${JSON.stringify({
    schemaVersion: 1,
    cmpId: 'CMP-260101-0101',
    scope: 'tooling',
    implementation: { pr: 42, sha: implementationSha },
    acceptanceCriteria: [{ id: 'AC-1', description: 'CLI fixture', tests: [{ name: 'positive', evidence: 'scripts/acceptance.mjs' }] }],
    ci: [{ runId: 123 }],
    stages: { review: { status: 'passed', evidence: 'docs/evidence/review.md' }, real: n_a, exploratory: n_a },
    regressions: [],
  }, null, 2)}\n`);
  git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', 'add', '.');
  git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', 'commit', '-qm', 'complete with evidence');
  const goodRef = git('rev-parse', 'HEAD');
  const cli = fileURLToPath(new URL('./completion-evidence.mjs', import.meta.url));
  const positive = spawnSync(process.execPath, [cli, '--base', baseRef, '--head', goodRef], { cwd: repo, encoding: 'utf8' });
  assert.equal(positive.status, 0, positive.stderr);
  assert.match(positive.stdout, /GitHub API上のPR\/CI状態を検証していません/);
  git('rm', 'docs/evidence/CMP-260101-0101.json');
  git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', 'commit', '-qm', 'remove old proof');
  const badRef = git('rev-parse', 'HEAD');
  const negative = spawnSync(process.execPath, [cli, '--base', goodRef, '--head', badRef], { cwd: repo, encoding: 'utf8' });
  assert.notEqual(negative.status, 0);
  assert.match(negative.stderr, /証拠JSONを削除/);
});

const TEST_ONLY_3841 = [
  'backend/src/test/java/com/mannschaft/app/matching/MatchProposalCancelScopeContractIT.java',
  'backend/src/test/java/com/mannschaft/app/matching/MatchTemplateScopeContractIT.java',
  'backend/src/test/java/com/mannschaft/app/role/controller/MeControllerMembershipIntegrationTest.java',
  'backend/src/test/java/com/mannschaft/app/succession/controller/SuccessionCovenantScopeContractIT.java',
];
const naTestOnly = { status: 'not-applicable', reason: 'UIを持たないテストのみの変更', scope: 'test-only' };
const testOnlyEvidence = { ...evidence, scope: 'test-only', stages: { review: passed, real: naTestOnly, exploratory: naTestOnly } };
const withFiles = (files, extra = {}) => ({ ...validationOptions, implementation: { ...validationOptions.implementation, files, ...extra } });
const infer = (files) => validator.inferImplementationScope(files);
const summarizeChecks = (input) => validator.summarizeImplementationChecks(input);

test('AC-1: #3841の4ファイルはtest-onlyで、real/exploratoryをtest-onlyのn/aにすれば通る', () => {
  assert.equal(infer(TEST_ONLY_3841), 'test-only');
  assert.equal(infer(TEST_ONLY_3841.map(filename => ({ filename, status: 'added' }))), 'test-only');
  assert.doesNotThrow(() => validateEvidence(testOnlyEvidence, 'CMP-260101-0101', withFiles(TEST_ONLY_3841)));
});

test('AC-2: 同居spec・frontend/testsだけはtest-only、scriptsとテストの混在もtest-only、scriptsだけはtooling', () => {
  assert.equal(infer(['frontend/app/composables/useX.spec.ts', 'frontend/server/api/y.test.mjs', 'frontend/scripts/z.spec.ts', 'frontend/eslint-rules/r.test.mjs']), 'test-only');
  assert.equal(infer(['frontend/tests/unit/a.spec.ts', 'frontend/tests/e2e/b.spec.ts']), 'test-only');
  assert.equal(infer(['scripts/check.mjs', 'backend/src/test/java/A.java']), 'test-only');
  assert.equal(infer(['scripts/check.mjs', '.github/workflows/x.yml']), 'tooling');
});

test('AC-2b: backend/scripts/ のCI用スクリプトはtooling、テストとの混在はtest-only、backend/src や似た名前のディレクトリはapp（CMP-261125-0323）', () => {
  assert.equal(infer(['backend/scripts/run-ci-tests-with-observability.sh', 'backend/scripts/test_run_ci_observability_patterns.py']), 'tooling');
  assert.equal(infer(['backend/scripts/gradle-turnstile.sh', 'backend/src/test/java/A.java']), 'test-only');
  assert.equal(infer(['backend/scripts/x.sh', 'backend/src/main/java/A.java']), 'app');
  assert.equal(infer(['backend/scripts-extra/x.sh']), 'app');
  assert.equal(infer(['backend/scripts']), 'app');
  assert.equal(infer([{ filename: 'backend/scripts/new.sh', previous_filename: 'backend/src/main/old.sh', status: 'renamed' }]), 'app');
});

const gaPatch = (...lines) => `@@ -1,3 +1,3 @@\n context\n${lines.join('\n')}\n`;
const LEDGER_GA = gaPatch('-docs/task-list.md merge=union', '+docs/task-list/*.md text eol=lf', '+docs/task-list/changes/*.md text eol=lf', '+# コメント行は無視', '+');
const countPatch = (patch, mark) => patch.split('\n').filter(line => line.startsWith(mark)).length;
const gaFile = (patch, extra = {}) => ({ filename: '.gitattributes', status: 'modified', patch, additions: countPatch(patch, '+'), deletions: countPatch(patch, '-'), ...extra });

test('AC-2c: .gitattributes は、変更した属性行のパターンがすべて台帳パス（docs/task-list.md・docs/task-list/ 配下）なら tooling、それ以外は app（CMP-261124-1222）', () => {
  assert.equal(infer([gaFile(LEDGER_GA)]), 'tooling');
  assert.equal(infer([gaFile(gaPatch('+/docs/task-list.md text eol=lf'))]), 'tooling');
  // アプリ素材に作用する属性変更は app
  assert.equal(infer([gaFile(gaPatch('+backend/src/main/resources/ranch/approved/** -text'))]), 'app');
  assert.equal(infer([gaFile(gaPatch('+*.png binary'))]), 'app');
  assert.equal(infer([{ filename: 'backend/.gitattributes', status: 'modified', patch: gaPatch('+*.png text eol=lf') }]), 'app');
  // 台帳パスと他が混在すれば app
  assert.equal(infer([gaFile(LEDGER_GA.replace('+# コメント', '+*.png -text\n+# コメント'))]), 'app');
  assert.equal(infer([gaFile(gaPatch('+docs/task-list/../../x text eol=lf'))]), 'app');
  assert.equal(infer([gaFile(gaPatch('+docs/task-listx/a.md text'))]), 'app');
  // 差分を読めない（patch 無し・文字列だけ・空 patch・改名・属性行の変更が無い）場合は安全側の app
  assert.equal(infer(['.gitattributes']), 'app');
  assert.equal(infer([{ filename: '.gitattributes', status: 'modified' }]), 'app');
  assert.equal(infer([gaFile('')]), 'app');
  assert.equal(infer([gaFile(gaPatch('+# コメントだけ'))]), 'app');
  assert.equal(infer([gaFile(LEDGER_GA, { status: 'renamed', previous_filename: '.gitattributes.old' })]), 'app');
});

test('AC-2e: 切り詰められた patch（additions・deletions とハンクの行数が不一致、または欠落）は app', () => {
  assert.equal(infer([gaFile(LEDGER_GA)]), 'tooling');
  assert.equal(infer([gaFile(LEDGER_GA, { additions: 2 })]), 'app');
  assert.equal(infer([gaFile(LEDGER_GA, { deletions: 5 })]), 'app');
  const { additions, ...noAdditions } = gaFile(LEDGER_GA);
  assert.equal(infer([noAdditions]), 'app');
  const { deletions, ...noDeletions } = gaFile(LEDGER_GA);
  assert.equal(infer([noDeletions]), 'app');
  assert.equal(infer([gaFile(LEDGER_GA, { additions: '3' })]), 'app');
});

test('AC-2f: ルート以外の .gitattributes は docs/ 等の一般規則に関わらず app（任意階層・改名前パス含む）。ルートの台帳限定だけが例外 tooling', () => {
  for (const filename of ['docs/.gitattributes', 'scripts/.gitattributes', '.github/.gitattributes', 'docs/task-list/.gitattributes', 'backend/.gitattributes']) {
    assert.equal(infer([filename]), 'app', filename);
    assert.equal(infer([{ filename, status: 'modified', patch: LEDGER_GA, additions: 3, deletions: 1 }]), 'app', filename);
  }
  assert.equal(infer([{ filename: 'docs/old.md', previous_filename: 'docs/.gitattributes', status: 'renamed' }]), 'app');
  assert.equal(infer([{ filename: 'docs/new.md', previous_filename: '.gitattributes', status: 'renamed' }]), 'app');
  assert.equal(infer(['docs/task-list.md', 'docs/guide.md']), 'tooling');
});

test('AC-2d: #5003 と同じ種類の変更（台帳パスだけの .gitattributes・docs・scripts・規約文書・同居テスト）は tooling、テストを含めば test-only、.gitignore は従来どおり app', () => {
  const files = [gaFile(LEDGER_GA), 'docs/task-list.md', 'scripts/task-list-ledger.mjs', 'CLAUDE.md', 'README.md', '.agents/skills/inventory-update/SKILL.md'];
  assert.equal(infer(files), 'tooling');
  assert.equal(infer([...files, 'backend/src/test/java/com/mannschaft/app/common/architecture/TaskListCmpIdDuplicateGuardTest.java']), 'test-only');
  assert.equal(infer(['.gitignore']), 'app');
});

// 現行のリポジトリ名と、移管前（2026-11-21 に kenta-0420/mannschaft から移管）に記録された旧名。
const REPOSITORY_NAMES = ['Mannschaft2026/mannschaft', 'kenta-0420/mannschaft'];

// HEAD の tree のファイル一覧。-z で NUL 区切りにし、core.quotepath による日本語パスの "\346..." 引用化を避ける（改行入りパスにも堅い）。
function listHeadFiles(repoRoot) {
  const tree = spawnSync('git', ['ls-tree', '-r', '--name-only', '-z', 'HEAD'], { cwd: repoRoot, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  assert.equal(tree.status, 0, tree.stderr);
  return new Set(tree.stdout.split('\0').filter(Boolean));
}

function fixtureGitEnv() {
  const env = { ...process.env };
  for (const key of ['GIT_DIR', 'GIT_WORK_TREE', 'GIT_INDEX_FILE', 'GIT_PREFIX', 'GIT_COMMON_DIR']) delete env[key];
  return env;
}

const fixtureCommitOptions = ['-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', '-c', 'commit.gpgsign=false'];

for (const ref of ['scripts/check.mjs', 'scripts/missing.mjs']) test(`CLI は重複参照 ${ref} を一度だけ読む`, async () => {
  const dir = await mkdtemp(join(tmpdir(), 'completion-evidence-'));
  const env = fixtureGitEnv();
  const git = (...args) => {
    const result = spawnSync('git', args, { cwd: dir, encoding: 'utf8', env });
    assert.equal(result.status, 0, result.stderr);
  };
  try {
    git('init', '-q');
    await mkdir(join(dir, 'docs', 'evidence'), { recursive: true });
    await mkdir(join(dir, 'scripts'), { recursive: true });
    await writeFile(join(dir, 'docs', 'task-list.md'), base);
    await writeFile(join(dir, 'scripts', 'check.mjs'), 'ok');
    git('add', '.');
    git(...fixtureCommitOptions, 'commit', '-qm', 'base');
    await writeFile(join(dir, 'docs', 'task-list.md'), completed);
    const trace = join(dir, 'trace.json');
    const item = {
      ...evidence,
      acceptanceCriteria: [{ id: 'AC-1', description: '検査する', tests: [{ name: 'unit', evidence: ref }] }],
      stages: { ...evidence.stages, review: { status: 'passed', evidence: ref } },
    };
    await writeFile(join(dir, proofPath), JSON.stringify(item));
    git('add', '.');
    git(...fixtureCommitOptions, 'commit', '-qm', 'head');
    const cli = fileURLToPath(new URL('./completion-evidence.mjs', import.meta.url));
    const result = spawnSync(process.execPath, [cli, '--base', 'HEAD^', '--head', 'HEAD'], {
      cwd: dir, encoding: 'utf8', env: { ...env, GIT_TRACE2_EVENT: trace },
    });
    assert.equal(result.status, ref === 'scripts/check.mjs' ? 0 : 1, result.stderr);
    if (result.status) assert.match(result.stderr, /存在/);
    const calls = readFileSync(trace, 'utf8').trim().split('\n').map(line => JSON.parse(line))
      .filter(event => event.event === 'start' && event.argv?.[1] === 'show' && event.argv?.[2] === `HEAD:${ref}`);
    assert.equal(calls.length, 1, `${ref} の git show 回数`);
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
});

test('AC-3c: 日本語パスを参照する証拠が head の存在確認を通る（core.quotepath に依存しない）', () => {
  const repoRoot = fileURLToPath(new URL('..', import.meta.url));
  const headFiles = listHeadFiles(repoRoot);
  const japanese = '.claude/commands/出陣.md';
  assert.ok(headFiles.has(japanese), `${japanese} が ls-tree に素のパスで現れること`);
  assert.ok(![...headFiles].some(p => p.startsWith('"')), '引用符付きパスが混ざらないこと');
  const withRef = { ...evidence, acceptanceCriteria: [{ id: 'AC-1', description: '検査する', tests: [{ name: 'unit', evidence: japanese }] }] };
  assert.doesNotThrow(() => validateEvidence(withRef, 'CMP-260101-0101', { fileExists: ref => headFiles.has(ref) || ref === 'scripts/check.mjs' }));
});

test('AC-3: test-onlyのPRはapp申告なら通り、tooling申告は拒否、既存docs/evidence全件は新validatorを通る', () => {
  const appPassed = { ...evidence, scope: 'app', stages: { review: passed, real: passed, exploratory: passed } };
  assert.doesNotThrow(() => validateEvidence(appPassed, 'CMP-260101-0101', withFiles(TEST_ONLY_3841)));
  assert.throws(() => validateEvidence({ ...evidence, scope: 'tooling' }, 'CMP-260101-0101', withFiles(TEST_ONLY_3841)), /scope/);
  // 回帰: 既存の証拠JSONの構造検証。GitHub API照合（merge状態・check・CI run）はオフラインで再現できないため対象外とし、
  // 参照ファイルの存在は git HEAD の tree で確認する（sparse checkout でも判定できるように作業木ではなく tree を見る）。
  const evidenceDir = new URL('../docs/evidence/', import.meta.url);
  const jsonFiles = readdirSync(evidenceDir).filter(name => /^CMP-.*\.json$/.test(name));
  assert.ok(jsonFiles.length > 0);
  const repoRoot = fileURLToPath(new URL('..', import.meta.url));
  const headFiles = listHeadFiles(repoRoot);
  for (const name of jsonFiles) {
    const item = JSON.parse(readFileSync(new URL(name, evidenceDir), 'utf8'));
    const cmpId = name.replace(/\.json$/, '');
    // 移管前に記録された証拠は旧リポジトリ名の URL を持つため、どちらかの名前で通れば合格とする。
    let lastError;
    const passed = REPOSITORY_NAMES.some(repository => {
      try {
        validateEvidence(item, cmpId, { repository, fileExists: ref => headFiles.has(ref) });
        return true;
      } catch (error) {
        lastError = error;
        return false;
      }
    });
    if (!passed) throw lastError;
  }
});


test('AC-3b: リポジトリ移管後も現在名基準で旧名URL・大文字小文字違いが通り、無関係リポジトリは拒否される', () => {
  const withUrl = url => ({ ...evidence, acceptanceCriteria: [{ id: 'AC-1', description: '検査する', tests: [{ name: 'unit', evidence: url }] }] });
  const options = { repository: 'Mannschaft2026/mannschaft' };
  const check = url => validateEvidence(withUrl(url), 'CMP-260101-0101', options);
  assert.doesNotThrow(() => check('https://github.com/Mannschaft2026/mannschaft/pull/1'));
  assert.doesNotThrow(() => check('https://github.com/kenta-0420/mannschaft/pull/1'));
  assert.doesNotThrow(() => check('https://github.com/KENTA-0420/Mannschaft/pull/1'));
  assert.doesNotThrow(() => check('https://github.com/mannschaft2026/MANNSCHAFT/pull/1'));
  assert.throws(() => check('https://github.com/someone-else/mannschaft/pull/1'), /同一GitHubリポジトリ/);
  assert.throws(() => check('https://github.com/kenta-0420/other/pull/1'), /同一GitHubリポジトリ/);
  assert.throws(() => validateEvidence(withUrl('https://github.com/kenta-0420/mannschaft/pull/1'), 'CMP-260101-0101', { repository: 'someone-else/mannschaft' }), /同一GitHubリポジトリ/);
});

test('AC-4: files空はthrow、null・数値・filename欠落はapp、check0件とmergedAt欠落は拒否', () => {
  assert.throws(() => infer([]), /変更ファイル/);
  assert.equal(infer([...TEST_ONLY_3841, null]), 'app');
  assert.equal(infer([...TEST_ONLY_3841, 42]), 'app');
  assert.equal(infer([...TEST_ONLY_3841, { status: 'added' }]), 'app');
  const mergedAt = '2026-10-13T04:12:10Z';
  const late = { id: 1, name: 'ci', status: 'completed', conclusion: 'success', started_at: '2026-10-13T05:00:00Z', completed_at: '2026-10-13T05:01:00Z' };
  assert.throws(() => summarizeChecks({ checkRuns: [late], statuses: [], mergedAt }), /check/);
  assert.throws(() => summarizeChecks({ checkRuns: [], statuses: [], mergedAt }), /check/);
  assert.throws(() => summarizeChecks({ checkRuns: [], statuses: [], mergedAt: null }), /mergedAt/);
  assert.throws(() => summarizeChecks({ checkRuns: [], statuses: [], mergedAt: 'not-a-date' }), /mergedAt/);
});

test('AC-5: completed_atがmergedAtと同時刻なら含め+1秒なら除外し、境界外のパスはapp', () => {
  const mergedAt = '2026-10-13T04:12:10Z';
  const at = { id: 1, name: 'ci', status: 'completed', conclusion: 'success', started_at: '2026-10-13T04:00:00Z', completed_at: mergedAt };
  assert.deepEqual(summarizeChecks({ checkRuns: [at], statuses: [], mergedAt }), ['success']);
  const plusOne = { ...at, started_at: '2026-10-13T04:12:11Z', completed_at: '2026-10-13T04:12:11Z' };
  assert.throws(() => summarizeChecks({ checkRuns: [plusOne], statuses: [], mergedAt }), /check/);
  const status = (state, created_at, id) => ({ id, context: 'ext', state, created_at });
  assert.deepEqual(summarizeChecks({ checkRuns: [at], statuses: [status('success', mergedAt, 1), status('failure', '2026-10-13T04:12:11Z', 2)], mergedAt }), ['success', 'success']);
  for (const file of ['backend/src/testdata/x', 'backend/src/test', 'frontend/tests-old/x', 'frontend/app/x.spec.ts.bak', 'frontend/app/x.spec.tsx']) {
    assert.equal(infer([file]), 'app', file);
  }
});

test('AC-6: 混在・大文字・正規化差・絶対パス・バックスラッシュ・main→testリネーム・main削除・テスト設定はapp、stage.scope不一致とreason空は拒否', () => {
  assert.equal(infer([...TEST_ONLY_3841, 'backend/src/main/java/A.java']), 'app');
  for (const file of ['Backend/src/Test/X.java', 'backend/src/test/../main/X.java', '/backend/src/test/x', 'backend\\src\\test\\x', 'backend/src/test//x.java', 'frontend/vitest.config.ts']) {
    assert.equal(infer([file]), 'app', file);
  }
  assert.equal(infer([{ filename: 'backend/src/test/java/A.java', previous_filename: 'backend/src/main/java/A.java', status: 'renamed' }]), 'app');
  assert.equal(infer([{ filename: 'backend/src/main/java/A.java', status: 'removed' }, ...TEST_ONLY_3841]), 'app');
  const wrongStageScope = { ...testOnlyEvidence, stages: { review: passed, real: n_a, exploratory: n_a } };
  assert.throws(() => validateEvidence(wrongStageScope, 'CMP-260101-0101', withFiles(TEST_ONLY_3841)), /not-applicable/);
  const emptyReason = { ...testOnlyEvidence, stages: { ...testOnlyEvidence.stages, real: { ...naTestOnly, reason: '  ' } } };
  assert.throws(() => validateEvidence(emptyReason, 'CMP-260101-0101', withFiles(TEST_ONLY_3841)), /reason/);
});

test('AC-7: マージ時点の世代でcheckを判定し、#3847の重複PRによるマージ後failureを採らない', () => {
  const mergedAt = '2026-10-13T04:12:10Z';
  const summarize = (checkRuns) => summarizeChecks({ checkRuns, statuses: [], mergedAt });
  const run = (id, conclusion, started_at, completed_at, suite = 1) => ({ id, name: 'ci', status: completed_at ? 'completed' : 'in_progress', conclusion, started_at, completed_at, check_suite: { id: suite } });
  // マージ時点で実行中（マージ前に開始）で、まだ未完了なら拒否する。マージ後にsuccessで完了したものは AC-9（CMP-261204-1619）で認める
  assert.throws(() => summarize([run(1, null, '2026-10-13T04:00:00Z', null)]), /実行中/);
  assert.deepEqual(summarize([run(1, 'success', '2026-10-13T04:00:00Z', '2026-10-13T04:20:00Z')]), ['success']);
  // マージ前failure → マージ前の再実行success
  assert.deepEqual(summarize([run(1, 'failure', '2026-10-13T03:00:00Z', '2026-10-13T03:10:00Z'), run(2, 'success', '2026-10-13T03:20:00Z', '2026-10-13T03:30:00Z')]), ['success']);
  // マージ前failure → マージ後success（同一suite・別suite）はfailureを採って拒否
  for (const suite of [1, 2]) {
    const checks = summarize([run(1, 'failure', '2026-10-13T03:00:00Z', '2026-10-13T03:10:00Z', 1), run(2, 'success', '2026-10-13T05:00:00Z', '2026-10-13T05:10:00Z', suite)]);
    assert.deepEqual(checks, ['failure']);
    assert.throws(() => validateEvidence(evidence, 'CMP-260101-0101', { ...validationOptions, implementation: { ...validationOptions.implementation, checks } }), /check/);
  }
  // マージ前success → マージ後failure
  assert.deepEqual(summarize([run(1, 'success', '2026-10-13T03:00:00Z', '2026-10-13T03:10:00Z'), run(2, 'failure', '2026-10-13T05:00:00Z', '2026-10-13T05:10:00Z')]), ['success']);
  // completed_at 同時刻は id 降順
  assert.deepEqual(summarize([run(2, 'success', '2026-10-13T03:00:00Z', '2026-10-13T03:10:00Z'), run(1, 'failure', '2026-10-13T03:00:00Z', '2026-10-13T03:10:00Z')]), ['success']);
  // #3847 再現: 02:36 success 完了、08:22 開始の failure、mergedAt 04:12:10Z
  const gate = (id, conclusion, started_at, completed_at) => ({ id, name: 'Task-List PR Gate', status: 'completed', conclusion, started_at, completed_at });
  const fixture = [gate(10, 'success', '2026-10-13T02:35:30Z', '2026-10-13T02:36:00Z'), gate(11, 'failure', '2026-10-13T08:22:00Z', '2026-10-13T08:22:40Z')];
  assert.deepEqual(summarize(fixture), ['success']);
});

test('AC-9: マージ時点で実行中だったcheckは最終結果で判定する（#5255 merge queue 型。CMP-261204-1619）', () => {
  const mergedAt = '2026-12-04T01:44:42Z';
  const summarize = (checkRuns) => summarizeChecks({ checkRuns, statuses: [], mergedAt });
  const run = (id, name, conclusion, started_at, completed_at) => ({ id, name, status: completed_at ? 'completed' : 'in_progress', conclusion, started_at, completed_at });
  const withChecks = (checks) => ({ ...validationOptions, implementation: { ...validationOptions.implementation, checks } });
  // #5255 の実データ（head 6f74744c…）: 01:42 に開始し、マージ（01:44:42Z）後の 01:46〜02:20 に success で完了した
  const fixture5255 = [
    run(144748770460, 'Non-JST timezone contract', 'skipped', '2026-12-04T01:43:10Z', '2026-12-04T01:43:10Z'),
    run(144748768126, 'Compile & Test', 'success', '2026-12-04T01:43:13Z', '2026-12-04T01:43:17Z'),
    run(144748572428, 'Task-List PR Gate', 'success', '2026-12-04T01:42:45Z', '2026-12-04T01:43:06Z'),
    run(144748455300, 'generate:types 差分チェック', 'success', '2026-12-04T01:42:34Z', '2026-12-04T01:44:04Z'),
    run(144748454534, 'PR 軽量検査', 'success', '2026-12-04T01:42:34Z', '2026-12-04T01:46:39Z'),
    run(144748454379, 'Smoke E2E (F15.4 + F22.1 + 拡大予定)', 'success', '2026-12-04T01:42:34Z', '2026-12-04T01:56:58Z'),
    run(144748454269, 'Lighthouse パフォーマンスチェック', 'success', '2026-12-04T01:42:34Z', '2026-12-04T01:48:08Z'),
    run(144748454038, 'Install', 'success', '2026-12-04T01:42:33Z', '2026-12-04T02:20:26Z'),
  ];
  const checks5255 = summarize(fixture5255);
  assert.ok(checks5255.includes('success'));
  assert.ok(checks5255.every(conclusion => ['success', 'skipped'].includes(conclusion)), checks5255.join(','));
  assert.doesNotThrow(() => validateEvidence(evidence, 'CMP-260101-0101', withChecks(checks5255)));
  // マージ前に開始し、マージ後に failure・cancelled・timed_out などで完了したものは拒否する
  for (const conclusion of ['failure', 'cancelled', 'timed_out', 'action_required', 'stale', 'startup_failure']) {
    const checks = summarize([...fixture5255, run(1, 'late', conclusion, '2026-12-04T01:42:34Z', '2026-12-04T01:50:00Z')]);
    assert.ok(checks.includes(conclusion), conclusion);
    assert.throws(() => validateEvidence(evidence, 'CMP-260101-0101', withChecks(checks)), /check/, conclusion);
  }
  // マージ前に開始し、まだ実行中なら拒否し、完了後に再実行すれば判定できる旨を出す
  assert.throws(() => summarize([...fixture5255, run(1, 'pending', null, '2026-12-04T01:42:34Z', null)]), /実行中.*再実行/s);
  // started_at が無く、マージ後に完了したものは世代を判定できないので拒否する
  assert.throws(() => summarize([...fixture5255, run(1, 'unknown', 'success', null, '2026-12-04T01:50:00Z')]), /check unknown/);
  // 同名で、マージ前に完了したもの（最新を採る）と、マージ時点で実行中だったものの最終結果を合わせて評価する
  const sameName = (before, inFlight) => summarize([
    run(1, 'ci', before, '2026-12-04T01:30:00Z', '2026-12-04T01:35:00Z'),
    run(2, 'ci', inFlight, '2026-12-04T01:40:00Z', '2026-12-04T01:50:00Z'),
  ]);
  assert.deepEqual(sameName('success', 'success'), ['success', 'success']);
  for (const [before, inFlight] of [['success', 'failure'], ['failure', 'success']]) {
    const checks = sameName(before, inFlight);
    assert.ok(checks.includes('failure'), `${before}/${inFlight}`);
    assert.throws(() => validateEvidence(evidence, 'CMP-260101-0101', withChecks(checks)), /check/);
  }
  // マージ前に failure で完了し、マージ後に開始した再実行の success は従来どおり無視して failure を採る
  const rerun = summarize([run(1, 'ci', 'failure', '2026-12-04T01:30:00Z', '2026-12-04T01:35:00Z'), run(2, 'ci', 'success', '2026-12-04T01:50:00Z', '2026-12-04T02:00:00Z')]);
  assert.deepEqual(rerun, ['failure']);
  assert.throws(() => validateEvidence(evidence, 'CMP-260101-0101', withChecks(rerun)), /check/);
  // マージ後に開始した別PRのcheck（failure・実行中）は従来どおり無視する
  assert.deepEqual(summarize([...fixture5255, run(1, 'Task-List PR Gate', 'failure', '2026-12-04T03:00:00Z', '2026-12-04T03:01:00Z'), run(2, 'other', null, '2026-12-04T03:00:00Z', null)]), checks5255);
});

test('CMP-261215-0523: マージの最中に置き換えられて cancelled になった Task-List PR Gate は、マージ前に同じ check の success があれば判定から除く（#3838 型）', () => {
  // #3838 の実データ（head 77358f79b3…、mergedAt 04:22:19Z）: 02:16:50Z に success で完了、04:22:13Z 開始の起動がマージ中に cancelled（04:22:28Z）、
  // 04:22:31Z 開始の起動（マージ後）は success。締めPR #5713 はこの cancelled で拒否されていた（run 49466852279）。
  const mergedAt = '2026-10-21T04:22:19Z';
  const summarize = (checkRuns) => summarizeChecks({ checkRuns, statuses: [], mergedAt });
  const GA = { id: 15368, slug: 'github-actions' };
  const run = (id, name, conclusion, started_at, completed_at, app = GA) => ({ id, name, app, status: 'completed', conclusion, started_at, completed_at });
  const GATE = 'Task-List PR Gate';
  const success = (extra = {}) => run(1, GATE, 'success', '2026-10-21T02:16:37Z', '2026-10-21T02:16:50Z', 'app' in extra ? extra.app : GA);
  const cancelled = (conclusion = 'cancelled', name = GATE) => run(2, name, conclusion, '2026-10-21T04:22:13Z', '2026-10-21T04:22:28Z');
  const afterMerge = run(3, GATE, 'success', '2026-10-21T04:22:31Z', '2026-10-21T04:22:45Z');
  const withChecks = (checks) => ({ ...validationOptions, implementation: { ...validationOptions.implementation, checks } });
  const checks3838 = summarize([success(), cancelled(), afterMerge]);
  assert.deepEqual(checks3838, ['success']);
  assert.doesNotThrow(() => validateEvidence(evidence, 'CMP-260101-0101', withChecks(checks3838)));
  // 境界1: cancelled だけ（マージ前の success が無い）なら拒否
  assert.ok(summarize([cancelled()]).includes('cancelled'));
  assert.ok(summarize([cancelled(), afterMerge]).includes('cancelled'));
  // 境界2: success がマージ後だけなら拒否（マージ後に開始した check は根拠にしない）
  assert.ok(summarize([cancelled(), run(4, GATE, 'success', '2026-10-21T04:00:00Z', '2026-10-21T04:22:40Z')]).includes('cancelled'));
  // 境界3: 別名の success は根拠にならない
  assert.ok(summarize([run(5, 'PR 軽量検査', 'success', '2026-10-21T02:00:00Z', '2026-10-21T02:10:00Z'), cancelled()]).includes('cancelled'));
  // 境界4: failure・timed_out は success があっても従来どおり拒否
  for (const conclusion of ['failure', 'timed_out']) {
    const checks = summarize([success(), cancelled(conclusion)]);
    assert.ok(checks.includes(conclusion), conclusion);
    assert.throws(() => validateEvidence(evidence, 'CMP-260101-0101', withChecks(checks)), /check/, conclusion);
  }
  // 境界4b: マージ前の最新が failure（success → failure → cancelled）なら、それより前の success は根拠にならず、両方で拒否
  assert.deepEqual(summarize([success(), run(6, GATE, 'failure', '2026-10-21T03:00:00Z', '2026-10-21T03:10:00Z'), cancelled(), afterMerge]).sort(), ['cancelled', 'failure']);
  // 境界5: 別 app の success は根拠にならない（同名の check を別の app が作っても代わりにしない）
  assert.ok(summarize([success({ app: { id: 999, slug: 'other-app' } }), cancelled()]).includes('cancelled'));
  // 境界5b: 別 app の同名 check が間に完了していても、同じ app のマージ前最新（success）を根拠に選ぶ（A success → B success → A cancelled）
  assert.deepEqual(summarize([success(), run(8, GATE, 'success', '2026-10-21T03:00:00Z', '2026-10-21T03:16:50Z', { id: 999, slug: 'other-app' }), cancelled(), afterMerge]), ['success']);
  // 境界6: app 情報が欠けた check は照合できないので除かない（success 側・cancelled 側・後続側のどれが欠けても）
  assert.ok(summarize([success({ app: null }), cancelled(), afterMerge]).includes('cancelled'));
  assert.ok(summarize([success(), { ...cancelled(), app: null }, afterMerge]).includes('cancelled'));
  assert.ok(summarize([success(), cancelled(), { ...afterMerge, app: null }]).includes('cancelled'));
  // 境界8: 取り消しの後に開始した後続の起動が success で完了していなければ拒否（後続が無い・failure・実行中・cancelled より前に開始）
  assert.ok(summarize([success(), cancelled()]).includes('cancelled'));
  assert.ok(summarize([success(), cancelled(), { ...afterMerge, conclusion: 'failure' }]).includes('cancelled'));
  assert.ok(summarize([success(), cancelled(), { ...afterMerge, status: 'in_progress', conclusion: null, completed_at: null }]).includes('cancelled'));
  assert.ok(summarize([success(), cancelled(), run(9, GATE, 'success', '2026-10-21T04:22:00Z', '2026-10-21T04:22:05Z')]).includes('cancelled'));
  assert.ok(summarize([success(), cancelled(), { ...afterMerge, app: { id: 999, slug: 'other-app' } }]).includes('cancelled'));
  // 境界9: 直後の起動が failure なら、その後に開始した（同じ head SHA から開かれた別PRなどの）success では除かない
  assert.ok(summarize([success(), cancelled(), { ...afterMerge, conclusion: 'failure' }, run(10, GATE, 'success', '2026-10-21T04:23:00Z', '2026-10-21T04:23:20Z')]).includes('cancelled'));
  // 境界9b: 直後の起動が実行中なら、その後の success では除かない
  assert.ok(summarize([success(), cancelled(), { ...afterMerge, status: 'in_progress', conclusion: null, completed_at: null }, run(10, GATE, 'success', '2026-10-21T04:23:00Z', '2026-10-21T04:23:20Z')]).includes('cancelled'));
  // 境界7: Task-List PR Gate 以外の check の cancelled は、マージ前の success があっても従来どおり拒否（対象を限定する）
  assert.ok(summarize([run(7, 'PR 軽量検査', 'success', '2026-10-21T02:00:00Z', '2026-10-21T02:10:00Z'), cancelled('cancelled', 'PR 軽量検査')]).includes('cancelled'));
});

// CMP-261226-0135: PR 側の Task-List PR Gate は commit status（pending → success / failure / error）で報告する。
// status は1件ごとに新しい行が積まれるので、マージ時点の最新が pending なら、同じ run（target_url）の後の終了 status で判定する。
const GATE_MERGED_AT = '2026-12-26T00:10:00Z';
const GATE_BOT = { login: 'github-actions[bot]', type: 'Bot' };
const gateStatus = (id, state, time, run = 1, extra = {}) => ({
  id, state, context: 'Task-List PR Gate', creator: GATE_BOT, created_at: `2026-12-26T00:${time}Z`,
  target_url: `https://github.com/o/r/actions/runs/${run}`, ...extra,
});
const gateCheck = (id, conclusion, start, end, extra = {}) => ({
  id, name: 'Task-List PR Gate', app: { id: 15368, slug: 'github-actions' }, status: 'completed', conclusion,
  started_at: `2026-12-26T00:${start}Z`, completed_at: `2026-12-26T00:${end}Z`, ...extra,
});
const OTHER_CHECK = { id: 900, name: 'ci', status: 'completed', conclusion: 'success', started_at: '2026-12-26T00:00:00Z', completed_at: '2026-12-26T00:01:00Z' };
// API は新しい順に返す。判定が並び順に依らないことも併せて確かめる。
const summarizeGate = (statuses, checkRuns = []) => {
  const run = (list) => summarizeChecks({ checkRuns: [OTHER_CHECK, ...checkRuns], statuses: list, mergedAt: GATE_MERGED_AT });
  const result = run(statuses);
  assert.deepEqual(run([...statuses].reverse()), result, '並び順に依らない');
  return result;
};
const acceptsGate = (checks) => {
  try {
    validateEvidence(evidence, 'CMP-260101-0101', { ...validationOptions, implementation: { ...validationOptions.implementation, checks } });
    return true;
  } catch (error) {
    assert.match(error.message, /check/);
    return false;
  }
};
const NOT_FINISHED = /Task-List PR Gate はマージ時点で実行中で、まだ完了していません/;

test('CMP-261226-0135: マージ前に終わっている最新の status は従来どおり（success は通し、failure / error は拒否）', () => {
  assert.ok(acceptsGate(summarizeGate([gateStatus(1, 'pending', '05:00'), gateStatus(2, 'success', '05:30')])));
  assert.ok(acceptsGate(summarizeGate([gateStatus(1, 'pending', '05:00'), gateStatus(2, 'failure', '05:30'), gateStatus(3, 'pending', '06:00', 2), gateStatus(4, 'success', '06:30', 2)])));
  for (const state of ['failure', 'error']) {
    const checks = summarizeGate([gateStatus(1, 'pending', '05:00'), gateStatus(2, state, '05:30'), gateStatus(3, 'pending', '11:00', 2), gateStatus(4, 'success', '11:30', 2)]);
    assert.ok(checks.includes(state) && !acceptsGate(checks), state + ' はマージ後の success で代えない');
  }
});

test('CMP-261226-0135: マージ時点で pending なら同じ target_url の後の終了 status で判定し、無ければ実行中の例外にする', () => {
  const pending = gateStatus(1, 'pending', '09:50');
  assert.ok(acceptsGate(summarizeGate([pending, gateStatus(2, 'success', '10:20')])));
  const failed = summarizeGate([pending, gateStatus(2, 'failure', '10:20')]);
  assert.ok(failed.includes('failure') && !acceptsGate(failed));
  // 最初の終了を採る。同じ run の後の success（再実行）で失敗を代えない。
  assert.ok(summarizeGate([pending, gateStatus(2, 'failure', '10:20'), gateStatus(3, 'pending', '12:00'), gateStatus(4, 'success', '12:30')]).includes('failure'));
  assert.throws(() => summarizeGate([pending]), NOT_FINISHED);
  assert.throws(() => summarizeGate([pending, gateStatus(2, 'pending', '10:20', 2), gateStatus(3, 'success', '10:40', 2)]), NOT_FINISHED, '別の run の success では代えない');
  // pending より前の、同じ run の終了（再実行の前の回）は採らない。
  assert.throws(() => summarizeGate([gateStatus(1, 'success', '09:00'), gateStatus(2, 'pending', '09:50')]), NOT_FINISHED);
  // target_url が空なら、同じ run と確かめられない。
  for (const target_url of ['', null, undefined]) {
    assert.throws(() => summarizeGate([{ ...pending, target_url }, gateStatus(2, 'success', '10:20', 1, { target_url })]), NOT_FINISHED, String(target_url));
  }
});

test('CMP-261226-0135: 同じ時刻の status は id で順序を決める', () => {
  assert.ok(acceptsGate(summarizeGate([gateStatus(1, 'pending', '09:50'), gateStatus(2, 'success', '09:50')])), 'マージ前: 最新は id の大きい success');
  assert.throws(() => summarizeGate([gateStatus(1, 'success', '09:50'), gateStatus(2, 'pending', '09:50')]), NOT_FINISHED, 'id の小さい success は pending の後ではない');
  assert.ok(summarizeGate([gateStatus(1, 'pending', '09:50'), gateStatus(2, 'failure', '10:20'), gateStatus(3, 'success', '10:20')]).includes('failure'), '最初の終了は id の小さい方');
});

test('CMP-261226-0135: 別 context・別の作者の pending は従来どおり pending のまま拒否し、別の作者の終了は使わない', () => {
  for (const extra of [
    { context: 'other' },
    { creator: { login: 'someone', type: 'User' } },
    { creator: { login: 'github-actions[bot]', type: 'User' } },
    { creator: { login: 'other-app[bot]', type: 'Bot' } },
    { creator: null },
  ]) {
    const checks = summarizeGate([gateStatus(1, 'pending', '09:50', 1, extra), gateStatus(2, 'success', '10:20', 1, extra)]);
    assert.ok(checks.includes('pending') && !acceptsGate(checks), JSON.stringify(extra));
    assert.throws(() => summarizeGate([gateStatus(1, 'pending', '09:50'), gateStatus(2, 'success', '10:20', 1, extra)]), NOT_FINISHED, JSON.stringify(extra));
  }
});

test('CMP-261226-0135: 取り消し（error）は、直前の終了が success かつ直後の別 run が success のときだけ判定から除く', () => {
  const before = [gateStatus(1, 'pending', '05:00', 1), gateStatus(2, 'success', '05:30', 1)];
  const cancelled = [gateStatus(3, 'pending', '09:50', 2), gateStatus(4, 'error', '10:05', 2)];
  const next = [gateStatus(5, 'pending', '10:10', 3), gateStatus(6, 'success', '10:40', 3)];
  const rejects = (statuses, message, checkRuns) => {
    const checks = summarizeGate(statuses, checkRuns);
    assert.ok(checks.includes('error') && !acceptsGate(checks), message);
  };
  const both = summarizeGate([...before, ...cancelled, ...next]);
  assert.ok(!both.includes('error') && acceptsGate(both));

  rejects(cancelled, '両方とも無い');
  rejects([...before, ...cancelled], '直後の run が無い');
  rejects([...cancelled, ...next], '直前の終了が無い');
  rejects([...before, gateStatus(20, 'failure', '08:00', 9), ...cancelled.map((s) => ({ ...s, id: s.id + 20 })), ...next.map((s) => ({ ...s, id: s.id + 20 }))], '直前の終了が failure');
  rejects([...before, ...cancelled, next[0]], '直後の run が未完了');
  for (const state of ['failure', 'error']) {
    const later = [gateStatus(7, 'pending', '11:00', 4), gateStatus(8, 'success', '11:30', 4)];
    rejects([...before, ...cancelled, next[0], gateStatus(6, state, '10:40', 3), ...later], '直後の run が ' + state + ' なら、さらに後の success で代えない');
  }
  rejects([...before, ...cancelled, next[0], gateStatus(7, 'pending', '11:00', 4), gateStatus(8, 'success', '11:30', 4)], '直後の run が未完了なら、さらに後の success で代えない');
  // 取り消された run 自身の再実行（同じ target_url）は「別 run」ではない。
  rejects([...before, ...cancelled, gateStatus(5, 'pending', '10:10', 2), gateStatus(6, 'success', '10:40', 2)], '同じ run の再実行');
  // 別の作者の status は、直前の success にも直後の run にもならない。
  const someone = { creator: { login: 'someone', type: 'User' } };
  rejects([...before.map((s) => ({ ...s, ...someone })), ...cancelled, ...next], '直前の success が別の作者');
  rejects([...before, ...cancelled, ...next.map((s) => ({ ...s, ...someone }))], '直後の run が別の作者');
});

test('CMP-261226-0135: 旧方式の同名 check run の最新の完了も、取り消しの直前の success になれる（切り替えの前後が混ざった head）', () => {
  const cancelled = [gateStatus(3, 'pending', '09:50', 2), gateStatus(4, 'error', '10:05', 2)];
  const next = [gateStatus(5, 'pending', '10:10', 3), gateStatus(6, 'success', '10:40', 3)];
  const old = gateCheck(1, 'success', '04:00', '04:30');
  const mixed = summarizeGate([...cancelled, ...next], [old]);
  assert.ok(!mixed.includes('error') && acceptsGate(mixed));
  assert.ok(summarizeGate(cancelled, [old]).includes('error'), '直後の run が無い');
  assert.ok(summarizeGate([...cancelled, ...next], [{ ...old, app: { id: 999, slug: 'other-app' } }]).includes('error'), '別 app の check run は根拠にしない');
  assert.ok(summarizeGate([...cancelled, ...next], [{ ...old, app: null }]).includes('error'), 'app が無い check run は根拠にしない');
  assert.ok(summarizeGate([...cancelled, ...next], [gateCheck(1, 'success', '09:00', '09:55')]).includes('error'), 'pending の後に完了した check run は直前の終了ではない');
  // 最新の完了が failure なら、それより前の success を根拠にしない。
  assert.ok(summarizeGate([...cancelled, ...next], [old, gateCheck(2, 'failure', '05:00', '05:30')]).includes('error'));
  // status と check run の両方があれば、新しい方で決める。
  assert.ok(summarizeGate([gateStatus(1, 'failure', '06:00', 1), ...cancelled, ...next], [old]).includes('error'), '新しい status の failure を古い check run の success で隠さない');
  assert.ok(summarizeGate([gateStatus(1, 'failure', '04:30', 1), ...cancelled, ...next], [old]).includes('error'), '同時刻で結果が割れたら除かない');
  // 旧方式の失敗・未完了は、status が success でも従来どおり拒否する。
  const success = [gateStatus(7, 'pending', '08:00', 5), gateStatus(8, 'success', '08:30', 5)];
  assert.ok(!acceptsGate(summarizeGate(success, [gateCheck(2, 'failure', '05:00', '05:30')])));
  assert.throws(() => summarizeGate(success, [gateCheck(2, null, '05:00', '05:30', { status: 'in_progress', completed_at: null })]), NOT_FINISHED);
});

test('AC-8: files 3000件の分類が100ms未満', () => {
  const files = Array.from({ length: 3000 }, (_, index) => ({ filename: `backend/src/test/java/com/mannschaft/app/T${index}Test.java`, status: 'modified' }));
  infer(files);
  const started = process.hrtime.bigint();
  assert.equal(infer(files), 'test-only');
  const elapsedMs = Number(process.hrtime.bigint() - started) / 1e6;
  assert.ok(elapsedMs < 100, `${elapsedMs}ms`);
});

test('開発規約backend/.claudecode.mdだけはtooling、テストとの混在はtest-only、類似pathや本番変更はapp', () => {
  const convention = 'backend/.claudecode.md';
  const testJava = 'backend/src/test/java/com/mannschaft/app/common/architecture/ArchUnitFreezeStoreIntegrityTest.java';
  assert.equal(infer([convention]), 'tooling');
  assert.equal(infer([convention, testJava]), 'test-only');
  for (const appPath of [
    'backend/.claudecode.md.js',
    'backend/src/main/A.java',
    'backend/build.gradle',
    'backend/src/main/README.md',
  ]) {
    assert.equal(infer([appPath]), 'app', appPath);
    assert.equal(infer([convention, testJava, appPath]), 'app', appPath);
  }
});

async function createLargeCliFixture(t, { size = 1024 * 1024, completed = null } = {}) {
  const env = fixtureGitEnv();
  const repo = await mkdtemp(join(tmpdir(), 'completion-large-transition-'));
  t.diagnostic(`fixture: ${repo}`);
  t.after(() => rm(repo, { recursive: true, force: true }));
  const git = (...args) => {
    const result = spawnSync('git', args, { cwd: repo, encoding: 'utf8', env });
    assert.equal(result.status, 0, result.stderr);
    return result.stdout.trim();
  };
  const commit = () => {
    git('add', '.');
    git(...fixtureCommitOptions, 'commit', '-qm', 'fixture');
    return git('rev-parse', 'HEAD');
  };
  git('init', '-q');
  await mkdir(join(repo, 'docs', 'evidence'), { recursive: true });
  await mkdir(join(repo, 'scripts'));
  const padding = `\n<!-- ${'x'.repeat(size)} -->\n`;
  const writeList = (state, proof) => writeFile(join(repo, 'docs', 'task-list.md'), `${headers}\n${row(state, proof)}${padding}`);
  await writeFile(join(repo, 'scripts', 'acceptance.mjs'), 'export const checked = true;\n');
  await writeFile(join(repo, 'docs', 'evidence', 'review.md'), 'review\n');
  await writeList('実装中', '説明');
  const baseRef = commit();
  let headRef = baseRef;
  if (completed) {
    if (completed === 'valid') {
      const fixtureEvidence = {
        schemaVersion: 1,
        cmpId: 'CMP-260101-0101',
        scope: 'tooling',
        implementation: { pr: 42, sha: baseRef },
        acceptanceCriteria: [{ id: 'AC-1', description: 'fixture', tests: [{ name: 'positive', evidence: 'scripts/acceptance.mjs' }] }],
        ci: [{ runId: 123 }],
        stages: { review: { status: 'passed', evidence: 'docs/evidence/review.md' }, real: n_a, exploratory: n_a },
        regressions: [],
      };
      await writeFile(join(repo, 'docs', 'evidence', 'CMP-260101-0101.json'), JSON.stringify(fixtureEvidence));
    }
    await writeList('完了', completed === 'valid' ? '[証拠](evidence/CMP-260101-0101.json)' : '説明');
    headRef = commit();
  }
  const cli = fileURLToPath(new URL('./completion-evidence.mjs', import.meta.url));
  return spawnSync(process.execPath, [cli, '--base', baseRef, '--head', headRef], { cwd: repo, encoding: 'utf8', env });
}

test('1MiB超の台帳で有効な完了遷移を通常CLIが受理する', async (t) => {
  const result = await createLargeCliFixture(t, { completed: 'valid' });
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /完了証拠の構造を確認/);
});

test('1MiB超の台帳で証拠なし完了を通常CLIが拒否する', async (t) => {
  const result = await createLargeCliFixture(t, { completed: 'invalid' });
  assert.notEqual(result.status, 0);
  assert.match(result.stderr, /証拠JSON/);
});

test('16MiBを超える台帳を通常CLIが容量上限で拒否する', async (t) => {
  const result = await createLargeCliFixture(t, { size: 17 * 1024 * 1024 });
  assert.notEqual(result.status, 0);
  assert.match(result.stderr, /ENOBUFS/);
});

// ---------------------------------------------------------------------------
// CMP-261207-0917: main 側の故障に巻き込まれた失敗の条件付き許容（implementation.baseFailureWaivers）
// 実データ: 実装PR #5392（head 080a9702…）の PR 軽量検査 run 47699815180 が、main の FE ページ棚卸し不整合
// （#5407 と #5176 の合成）で failure。同じ時間帯の ledger-bot/fold の run 47698510189 も同じステップで failure。
// #5440 が 2026-12-06T21:52:31Z にマージされて main を直した。
// ---------------------------------------------------------------------------

const WAIVER_SHA = '080a9702aeb461ad818338548bc0197aae940d77';
const WAIVER_CHECK = 'PR 軽量検査';
const WAIVER_STEP = '[Harness] 先行リリースのページ棚卸しの整合';
const WAIVER_MERGED_AT = '2026-12-06T23:30:58Z';
const waiverJob = (conclusion = 'failure', failedSteps = [WAIVER_STEP], name = WAIVER_CHECK) => ({
  name,
  conclusion,
  steps: [
    { name: 'Checkout PR merge result（履歴を含めて取得）', conclusion: 'success' },
    ...failedSteps.map(stepName => ({ name: stepName, conclusion: 'failure' })),
  ],
});
const waiverRun = (overrides = {}) => ({
  id: 47699815180,
  repository: 'Mannschaft2026/mannschaft',
  workflowId: 425452928,
  headSha: WAIVER_SHA,
  headBranch: 'fix/CMP-261206-0222-circulation-visibility',
  event: 'pull_request',
  status: 'completed',
  conclusion: 'failure',
  createdAt: '2026-12-06T20:47:31Z',
  startedAt: '2026-12-06T20:47:31Z',
  checkSuiteId: 128969085242,
  pullRequests: [],
  jobs: [waiverJob()],
  ...overrides,
});
const waiverBaseRun = (overrides = {}) => waiverRun({
  id: 47698510189,
  headSha: '8e1fc7d8542657f26c8927cf46b32fa3de81514a',
  headBranch: 'ledger-bot/fold',
  createdAt: '2026-12-06T20:34:48Z',
  startedAt: '2026-12-06T20:34:48Z',
  checkSuiteId: 128968000001,
  ...overrides,
});
// 第1試行の run（作成と開始が同時刻）。再実行の run は createdAt と startedAt が離れる（CMP-261210-0003）。
const attempt1 = (at) => ({ createdAt: at, startedAt: at });
const waiverDeclaration = (overrides = {}) => ({
  check: WAIVER_CHECK,
  failedRunId: 47699815180,
  baseEvidenceRunIds: [47698510189],
  fixPr: 5440,
  reason: 'main の FE ページ棚卸し不整合（#5407 と #5176 の合成）に巻き込まれた。#5440 で修正済み',
  ...overrides,
});
const waiverInput = ({ waivers = [waiverDeclaration()], failed = waiverRun(), baseRuns = [waiverBaseRun()], fix = {}, implementation = {} } = {}) => ({
  waivers,
  repository: 'Mannschaft2026/mannschaft',
  implementation: { pr: 5392, sha: WAIVER_SHA, headBranch: 'fix/CMP-261206-0222-circulation-visibility', mergedAt: WAIVER_MERGED_AT, ...implementation },
  runs: Object.fromEntries([failed, ...baseRuns].map(run => [run.id, run])),
  pulls: { 5440: { number: 5440, repository: 'Mannschaft2026/mannschaft', merged: true, mergedAt: '2026-12-06T21:52:31Z', ...fix } },
});
const verifyWaivers = (input) => validator.verifyBaseFailureWaivers(input);
const checkRun5392 = (id, name, conclusion, started_at, completed_at, suite) => ({ id, name, status: 'completed', conclusion, started_at, completed_at, check_suite: { id: suite } });
// 実装PR #5392 の head に付いた check run（実データの抜粋）
const CHECK_RUNS_5392 = [
  checkRun5392(146267140161, 'Compile & Test', 'success', '2026-12-06T22:07:11Z', '2026-12-06T22:07:27Z', 128969085008),
  checkRun5392(146241306057, 'Task-List PR Gate', 'success', '2026-12-06T20:48:19Z', '2026-12-06T20:48:36Z', 128969085008),
  checkRun5392(146241051604, 'Docker ビルド検証（main push のみ）', 'skipped', '2026-12-06T20:47:32Z', '2026-12-06T20:47:31Z', 128969085170),
  checkRun5392(146241050886, WAIVER_CHECK, 'failure', '2026-12-06T20:47:34Z', '2026-12-06T20:49:26Z', 128969085242),
  checkRun5392(146241050746, 'Smoke E2E (F15.4 + F22.1 + 拡大予定)', 'success', '2026-12-06T20:47:40Z', '2026-12-06T21:01:03Z', 128969085342),
  checkRun5392(146241050378, 'Install', 'success', '2026-12-06T20:47:34Z', '2026-12-06T21:26:02Z', 128969085170),
];
const waivedEvidence = { ...evidence, implementation: { ...evidence.implementation, baseFailureWaivers: [waiverDeclaration()] } };
const withWaivedChecks = (checks) => ({ ...validationOptions, implementation: { ...validationOptions.implementation, checks } });

test('CMP-261207-0917 W-1: #5392 の実データで、照合が揃えば PR 軽量検査の failure だけを waived にして完了を認める', () => {
  const waived = verifyWaivers(waiverInput());
  assert.deepEqual(waived, [{ check: WAIVER_CHECK, failedRunId: 47699815180, checkSuiteId: 128969085242 }]);
  // 許容なしでは従来どおり failure を含んで拒否される（現行の永久拒否の再現）
  const plain = summarizeChecks({ checkRuns: CHECK_RUNS_5392, statuses: [], mergedAt: WAIVER_MERGED_AT });
  assert.ok(plain.includes('failure'));
  assert.throws(() => validateEvidence(waivedEvidence, 'CMP-260101-0101', withWaivedChecks(plain)), /check/);
  // 許容ありでは failure が waived に置き換わり、成功checkも残るので通る
  const checks = summarizeChecks({ checkRuns: CHECK_RUNS_5392, statuses: [], mergedAt: WAIVER_MERGED_AT, waivedFailures: waived });
  assert.ok(!checks.includes('failure'), checks.join(','));
  assert.ok(checks.includes('waived'));
  assert.doesNotThrow(() => validateEvidence(waivedEvidence, 'CMP-260101-0101', withWaivedChecks(checks)));
  // 証拠JSONが例外を宣言していなければ waived は受け付けない
  assert.throws(() => validateEvidence(evidence, 'CMP-260101-0101', withWaivedChecks(checks)), /check/);
});

test('CMP-261207-0917 W-2: 許容は宣言した check 名・その run の check suite の failure だけ。他の失敗は従来どおり拒否する', () => {
  const waived = verifyWaivers(waiverInput());
  const extra = [...CHECK_RUNS_5392, checkRun5392(1, 'Install (other)', 'failure', '2026-12-06T20:47:34Z', '2026-12-06T20:50:00Z', 128969085170)];
  const checks = summarizeChecks({ checkRuns: extra, statuses: [], mergedAt: WAIVER_MERGED_AT, waivedFailures: waived });
  assert.ok(checks.includes('failure'));
  assert.throws(() => validateEvidence(waivedEvidence, 'CMP-260101-0101', withWaivedChecks(checks)), /check/);
  // 同名でも別の check suite（別 run）の failure は許容しない
  const otherSuite = CHECK_RUNS_5392.map(run => run.name === WAIVER_CHECK ? { ...run, check_suite: { id: 999 } } : run);
  assert.ok(summarizeChecks({ checkRuns: otherSuite, statuses: [], mergedAt: WAIVER_MERGED_AT, waivedFailures: waived }).includes('failure'));
  // cancelled・timed_out は許容しない（failure だけ）
  const cancelled = CHECK_RUNS_5392.map(run => run.name === WAIVER_CHECK ? { ...run, conclusion: 'cancelled' } : run);
  assert.ok(summarizeChecks({ checkRuns: cancelled, statuses: [], mergedAt: WAIVER_MERGED_AT, waivedFailures: waived }).includes('cancelled'));
  // 例外を使っても成功checkは別に1つ以上必要
  assert.throws(() => validateEvidence(waivedEvidence, 'CMP-260101-0101', withWaivedChecks(['waived', 'skipped'])), /check/);
});

test('CMP-261207-0917 W-3: (1) failedRunId が同一repo・実装head SHA・当該check名のジョブの failure でなければ拒否', () => {
  assert.throws(() => verifyWaivers(waiverInput({ failed: waiverRun({ repository: 'other/repo' }) })), /failedRunId/);
  assert.throws(() => verifyWaivers(waiverInput({ failed: waiverRun({ headSha: 'b'.repeat(40) }) })), /failedRunId/);
  assert.throws(() => verifyWaivers(waiverInput({ failed: waiverRun({ conclusion: 'success' }) })), /failedRunId/);
  assert.throws(() => verifyWaivers(waiverInput({ failed: waiverRun({ jobs: [waiverJob('failure', [WAIVER_STEP], 'Install')] }) })), /failedRunId/);
  assert.throws(() => verifyWaivers(waiverInput({ failed: waiverRun({ jobs: [waiverJob('success', [])] }) })), /failedRunId/);
  // 失敗ステップが1つも無い（ジョブ全体の失敗理由が照合できない）なら拒否
  assert.throws(() => verifyWaivers(waiverInput({ failed: waiverRun({ jobs: [waiverJob('failure', [])] }), baseRuns: [waiverBaseRun({ jobs: [waiverJob('failure', [])] })] })), /ステップ/);
  // マージ後に作成された run は実装PRの世代ではない（作成が基準。開始時刻はマージ前に固定して作成だけをずらす）
  assert.throws(() => verifyWaivers(waiverInput({ failed: waiverRun({ createdAt: '2026-12-06T23:40:00Z', startedAt: '2026-12-06T20:47:31Z' }), fix: { mergedAt: '2026-12-06T23:50:00Z' } })), /failedRunId/);
  // マージ前に作成されても、最新試行がマージ後に開始した（マージ後に再実行された）run は、照合する試行がマージ時点の世代でないため拒否
  assert.throws(() => verifyWaivers(waiverInput({ failed: waiverRun({ createdAt: '2026-12-06T20:47:31Z', startedAt: '2026-12-06T23:40:00Z' }) })), /failedRunId/);
  // API で取れなかった run（未取得）は成功扱いにしない
  const missing = waiverInput();
  delete missing.runs[47699815180];
  assert.throws(() => verifyWaivers(missing), /47699815180/);
});

test('CMP-261207-0917 W-4: (2) baseEvidenceRunIds に同一workflow・別ブランチ・±6h以内・修正前の failure が1件も無ければ拒否', () => {
  assert.throws(() => verifyWaivers(waiverInput({ baseRuns: [waiverBaseRun({ workflowId: 1 })] })), /baseEvidenceRunIds/);
  assert.throws(() => verifyWaivers(waiverInput({ baseRuns: [waiverBaseRun({ repository: 'other/repo' })] })), /baseEvidenceRunIds/);
  assert.throws(() => verifyWaivers(waiverInput({ baseRuns: [waiverBaseRun({ conclusion: 'success' })] })), /baseEvidenceRunIds/);
  // 実装PR自身の run（同じブランチ・同じ SHA・PR番号付き）は main 側の故障の証拠にならない
  assert.throws(() => verifyWaivers(waiverInput({ baseRuns: [waiverBaseRun({ headBranch: 'fix/CMP-261206-0222-circulation-visibility' })] })), /baseEvidenceRunIds/);
  assert.throws(() => verifyWaivers(waiverInput({ baseRuns: [waiverBaseRun({ headSha: WAIVER_SHA })] })), /baseEvidenceRunIds/);
  assert.throws(() => verifyWaivers(waiverInput({ baseRuns: [waiverBaseRun({ pullRequests: [5392] })] })), /baseEvidenceRunIds/);
  // 時間窓: ±6h ちょうどは可、それを超えると拒否
  assert.doesNotThrow(() => verifyWaivers(waiverInput({ baseRuns: [waiverBaseRun(attempt1('2026-12-06T14:47:31Z'))] })));
  assert.throws(() => verifyWaivers(waiverInput({ baseRuns: [waiverBaseRun(attempt1('2026-12-06T14:47:30Z'))] })), /baseEvidenceRunIds/);
  // 修正PRのマージ後に開始した run は「main が壊れていた」証拠にならない
  assert.throws(() => verifyWaivers(waiverInput({ baseRuns: [waiverBaseRun(attempt1('2026-12-06T22:00:00Z'))] })), /baseEvidenceRunIds/);
  // 1件でも条件を満たせば足りる（他の宣言は照合不一致でも可）
  assert.doesNotThrow(() => verifyWaivers(waiverInput({
    waivers: [waiverDeclaration({ baseEvidenceRunIds: [1, 47698510189] })],
    baseRuns: [waiverBaseRun({ id: 1, workflowId: 1 }), waiverBaseRun()],
  })));
  // 宣言した run が取得できない（404 等で未取得）なら拒否
  assert.throws(() => verifyWaivers(waiverInput({ baseRuns: [] })), /47698510189/);
});

test('CMP-261207-0917 W-5: (3) fixPr が同一repoで merged、merge 時刻が failedRun 開始より後でなければ拒否', () => {
  assert.throws(() => verifyWaivers(waiverInput({ fix: { merged: false, mergedAt: null } })), /fixPr/);
  assert.throws(() => verifyWaivers(waiverInput({ fix: { repository: 'other/repo' } })), /fixPr/);
  assert.throws(() => verifyWaivers(waiverInput({ fix: { mergedAt: '2026-12-06T20:47:30Z' } })), /fixPr/);
  assert.throws(() => verifyWaivers(waiverInput({ waivers: [waiverDeclaration({ fixPr: 5392 })] })), /fixPr/);
  const missing = waiverInput();
  delete missing.pulls[5440];
  assert.throws(() => verifyWaivers(missing), /fixPr/);
});

test('CMP-261207-0917 W-6: (4) 失敗したジョブ・ステップ名が両 run で一致しなければ拒否', () => {
  assert.throws(() => verifyWaivers(waiverInput({ baseRuns: [waiverBaseRun({ jobs: [waiverJob('failure', ['[gitleaks] 実行（差分スキャン・ログに秘密を出力しない）'])] })] })), /baseEvidenceRunIds/);
  assert.throws(() => verifyWaivers(waiverInput({ failed: waiverRun({ jobs: [waiverJob('failure', [WAIVER_STEP, '[Harness] harness と guard coverage の試験'])] }) })), /baseEvidenceRunIds/);
  assert.throws(() => verifyWaivers(waiverInput({ baseRuns: [waiverBaseRun({ jobs: [waiverJob('failure', [WAIVER_STEP], 'Install')] })] })), /baseEvidenceRunIds/);
});

test('CMP-261207-0917 W-7: 宣言欄の形が不正なら validateEvidence が拒否する', () => {
  const declare = (waivers) => ({ ...evidence, implementation: { ...evidence.implementation, baseFailureWaivers: waivers } });
  const ok = withWaivedChecks(['success']);
  assert.doesNotThrow(() => validateEvidence(declare([waiverDeclaration()]), 'CMP-260101-0101', ok));
  for (const bad of [
    'x',
    [],
    [null],
    [waiverDeclaration({ check: '' })],
    [waiverDeclaration({ failedRunId: 0 })],
    [waiverDeclaration({ baseEvidenceRunIds: [] })],
    [waiverDeclaration({ baseEvidenceRunIds: [47699815180] })],
    [waiverDeclaration({ baseEvidenceRunIds: [1, 1] })],
    [waiverDeclaration({ fixPr: 'x' })],
    [waiverDeclaration({ reason: ' ' })],
    [waiverDeclaration(), waiverDeclaration()],
  ]) {
    assert.throws(() => validateEvidence(declare(bad), 'CMP-260101-0101', ok), /baseFailureWaivers/, JSON.stringify(bad));
  }
  assert.throws(() => verifyWaivers(waiverInput({ waivers: [] })), /baseFailureWaivers/);
});

test('CMP-261207-0917 W-8: ゲートの workflow は宣言があるときだけ run・jobs・修正PRを API から取得して照合し、要約に渡す', () => {
  const workflow = readFileSync(new URL('../.github/workflows/task-list-pr-gate.yml', import.meta.url), 'utf8');
  assert.match(workflow, /trustedValidator\.verifyBaseFailureWaivers\(/);
  assert.match(workflow, /github\.paginate\(github\.rest\.actions\.listJobsForWorkflowRun, \{ owner, repo, run_id: runId, filter: 'latest', per_page: 100 \}\)/);
  assert.match(workflow, /workflowId: run\.workflow_id/);
  assert.match(workflow, /headBranch: run\.head_branch/);
  assert.match(workflow, /startedAt: run\.run_started_at/);
  assert.match(workflow, /createdAt: run\.created_at/);
  assert.match(workflow, /checkSuiteId: run\.check_suite_id/);
  assert.match(workflow, /mergedAt: fixPull\.merged_at/);
  assert.match(workflow, /trustedValidator\.summarizeImplementationChecks\(\{ checkRuns, statuses, mergedAt: implementationPr\.merged_at, waivedFailures, supersededTaskListGateChecks, waivedTaskListGateFailure, masterApprovedCheckWaivers \}\)/);
});

// ---------------------------------------------------------------------------
// CMP-261210-0003: 再実行（re-run）された run の基準時刻
// pull_request の再実行は元のマージ ref（作成時の main）をそのまま使うため、最新試行の開始（run_started_at）が
// 修正PRのマージ後でも、チェックアウトするコミットは修正を含まない。照合の基準時刻は run の作成時刻（created_at＝第1試行の開始）。
// 唯一の例外: 失敗 run は最新試行の開始も実装PRのマージ以前であること（照合する最新試行と免除する check run の世代を揃える。R-6）。
// 実例: Frontend — CI の run 47941423360（Install の npm audit が tar で failure）は created_at 2026-12-07T23:08:53Z、
// 第3試行の開始 2026-12-08T08:44:49Z。修正 #5508 は 2026-12-08T08:39:50Z にマージ。実装PR #5502 は 2026-12-09T11:41:14Z にマージ。
// ---------------------------------------------------------------------------
const RERUN_SHA = 'daa5726ee03e62ac8bd68ec9668df862bb929d3e';
const RERUN_CHECK = 'Install';
const RERUN_STEP = 'npm audit (依存脆弱性スキャン)';
const rerunRun = (overrides = {}) => ({
  id: 47941423360,
  repository: 'Mannschaft2026/mannschaft',
  workflowId: 266561308,
  headSha: RERUN_SHA,
  headBranch: 'feature/CMP-261208-0559-blog-body-mediumtext',
  event: 'pull_request',
  status: 'completed',
  conclusion: 'failure',
  createdAt: '2026-12-07T23:08:53Z',
  startedAt: '2026-12-08T08:44:49Z',
  checkSuiteId: 129612878091,
  pullRequests: [],
  jobs: [{ name: RERUN_CHECK, conclusion: 'failure', steps: [{ name: 'Checkout', conclusion: 'success' }, { name: RERUN_STEP, conclusion: 'failure' }] }],
  ...overrides,
});
// 別ブランチの第1試行（23:37:57Z、修正前）
const rerunBaseRun = (overrides = {}) => rerunRun({
  id: 47946241079,
  headSha: '76cacf9ea6c1417d81855d8f303e01f3d900b8c2',
  headBranch: 'feature/cmp-261124-0159-pr-f2d',
  createdAt: '2026-12-07T23:37:57Z',
  startedAt: '2026-12-07T23:37:57Z',
  checkSuiteId: 129625329961,
  ...overrides,
});
// 別ブランチの再実行（作成 22:08:07Z、第3試行の開始 08:44:46Z は修正のマージ後）
const rerunBaseRerun = (overrides = {}) => rerunRun({
  id: 47930703361,
  headSha: '6b34447c4b7cbe55dc30258bf9846600e38545d5',
  headBranch: 'feature/CMP-261207-0832-blog-admin-only-direct-write',
  createdAt: '2026-12-07T22:08:07Z',
  startedAt: '2026-12-08T08:44:46Z',
  checkSuiteId: 129584638076,
  ...overrides,
});
const rerunInput = ({ failed = rerunRun(), baseRuns = [rerunBaseRun()], fix = {} } = {}) => ({
  waivers: [{
    check: RERUN_CHECK,
    failedRunId: failed.id,
    baseEvidenceRunIds: baseRuns.map(run => run.id),
    fixPr: 5508,
    reason: 'main の npm audit が tar の新規 high に巻き込まれた。#5508 で監査除外を追加して修正済み',
  }],
  repository: 'Mannschaft2026/mannschaft',
  implementation: { pr: 5502, sha: RERUN_SHA, headBranch: 'feature/CMP-261208-0559-blog-body-mediumtext', mergedAt: '2026-12-09T11:41:14Z' },
  runs: Object.fromEntries([failed, ...baseRuns].map(run => [run.id, run])),
  pulls: { 5508: { number: 5508, repository: 'Mannschaft2026/mannschaft', merged: true, mergedAt: '2026-12-08T08:39:50Z', ...fix } },
});

test('CMP-261210-0003 R-1: 失敗 run が修正PRのマージ後に再実行されていても、作成時刻が修正前なら免除を認める（run 47941423360 の実データ）', () => {
  assert.deepEqual(verifyWaivers(rerunInput()), [{ check: RERUN_CHECK, failedRunId: 47941423360, checkSuiteId: 129612878091 }]);
});

test('CMP-261210-0003 R-2: 比較 run が修正PRのマージ後に再実行されていても、作成時刻が修正前かつ窓内なら証拠になる（run 47930703361 の実データ）', () => {
  assert.doesNotThrow(() => verifyWaivers(rerunInput({ baseRuns: [rerunBaseRerun()] })));
});

test('CMP-261210-0003 R-3: ±6時間窓も作成時刻で比べる。窓の外で作られた run は、再実行の開始が窓内でも証拠にならない', () => {
  // 失敗 run の作成（23:08:53Z）の6時間ちょうど前に作られた run は可、それより前は不可
  assert.doesNotThrow(() => verifyWaivers(rerunInput({ baseRuns: [rerunBaseRun({ createdAt: '2026-12-07T17:08:53Z', startedAt: '2026-12-07T23:30:00Z' })] })));
  assert.throws(() => verifyWaivers(rerunInput({ baseRuns: [rerunBaseRun({ createdAt: '2026-12-07T17:08:52Z', startedAt: '2026-12-07T23:30:00Z' })] })), /baseEvidenceRunIds/);
  // 失敗 run の最新試行の開始（08:44:49Z）の近くで再実行されただけの古い run も証拠にならない
  assert.throws(() => verifyWaivers(rerunInput({ baseRuns: [rerunBaseRun({ createdAt: '2026-12-07T14:00:00Z', startedAt: '2026-12-08T08:30:00Z' })] })), /baseEvidenceRunIds/);
});

test('CMP-261210-0003 R-4: 修正PRのマージ後に作られた run は、失敗 run でも比較 run でも免除の根拠にならない', () => {
  assert.throws(() => verifyWaivers(rerunInput({ failed: rerunRun({ createdAt: '2026-12-08T08:39:50Z', startedAt: '2026-12-08T08:39:50Z' }) })), /fixPr/);
  assert.throws(() => verifyWaivers(rerunInput({ baseRuns: [rerunBaseRun({ createdAt: '2026-12-08T08:39:50Z', startedAt: '2026-12-08T08:39:50Z' })] })), /baseEvidenceRunIds/);
  // 実装PRのマージ後に作られた run は実装PRの世代ではない
  assert.throws(() => verifyWaivers(rerunInput({ failed: rerunRun({ createdAt: '2026-12-09T11:41:15Z', startedAt: '2026-12-09T11:41:15Z' }), fix: { mergedAt: '2026-12-09T12:00:00Z' } })), /failedRunId/);
});

test('CMP-261210-0003 R-5: 作成時刻が欠落・不正な run は照合しない（開始時刻があっても成功扱いにしない）', () => {
  assert.throws(() => verifyWaivers(rerunInput({ failed: rerunRun({ createdAt: undefined, startedAt: '2026-12-07T23:08:53Z' }) })), /failedRunId/);
  assert.throws(() => verifyWaivers(rerunInput({ failed: rerunRun({ createdAt: 'not-a-date' }) })), /failedRunId/);
  assert.throws(() => verifyWaivers(rerunInput({ baseRuns: [rerunBaseRun({ createdAt: undefined })] })), /baseEvidenceRunIds/);
});

test('CMP-261210-0003 R-6: 失敗 run の最新試行が実装PRのマージ後に開始していれば拒否（照合するジョブと免除する check run の世代を揃える）', () => {
  // ゲートはジョブ・ステップを最新試行（filter: latest）で照合し、免除はマージ前に完了した check run に効く。
  // マージ後の再実行で最新試行が入れ替わると、照合した試行と免除される試行が食い違うため拒否する
  assert.throws(() => verifyWaivers(rerunInput({ failed: rerunRun({ startedAt: '2026-12-09T12:00:00Z' }) })), /failedRunId/);
  // 最新試行の開始が欠落・不正なら照合しない
  assert.throws(() => verifyWaivers(rerunInput({ failed: rerunRun({ startedAt: undefined }) })), /failedRunId/);
  assert.throws(() => verifyWaivers(rerunInput({ failed: rerunRun({ startedAt: 'not-a-date' }) })), /failedRunId/);
  // マージ時刻ちょうどに開始した最新試行は可（境界）
  assert.doesNotThrow(() => verifyWaivers(rerunInput({ failed: rerunRun({ startedAt: '2026-12-09T11:41:14Z' }) })));
  // 比較 run は最新試行の開始を問わない（窓・修正前は作成時刻で判定済み）
  assert.doesNotThrow(() => verifyWaivers(rerunInput({ baseRuns: [rerunBaseRun({ startedAt: '2026-12-09T12:00:00Z' })] })));
});

test('同一PR・head・suiteの後続の正式な台帳チェック成功だけが古い未完了チェックを置き換える', async () => {
  const repository = 'Mannschaft2026/mannschaft';
  const headSha = 'a'.repeat(40);
  const mergedAt = '2026-12-13T05:00:00Z';
  const start = '2026-12-13T04:00:07Z';
  const finish = '2026-12-13T04:00:27Z';
  const pending = {
    id: 10, name: 'Task-List PR Gate', status: 'in_progress', conclusion: null,
    head_sha: headSha, app: { id: 3, slug: 'github-actions' }, check_suite: { id: 4 },
    started_at: '2026-12-13T04:00:01Z', completed_at: null,
    output: { summary: 'PR #56 の台帳登録・完了証拠を検査している。' },
  };
  const success = {
    ...pending, id: 11, status: 'completed', conclusion: 'success', started_at: start, completed_at: finish,
    details_url: 'https://github.com/Mannschaft2026/mannschaft/runs/11',
    output: { summary: 'PR #56 の台帳登録・完了証拠の検査に合格した。\n\n詳細: https://github.com/Mannschaft2026/mannschaft/actions/runs/12' },
  };
  const run = {
    id: 12, html_url: 'https://github.com/Mannschaft2026/mannschaft/actions/runs/12',
    run_attempt: 1, repository: { full_name: repository }, head_repository: { full_name: repository },
    path: '.github/workflows/task-list-pr-gate.yml', head_branch: 'main', event: 'workflow_run', head_sha: 'b'.repeat(40),
    status: 'completed', conclusion: 'success', run_started_at: start, updated_at: finish,
  };
  const job = {
    run_id: 12, run_attempt: 1, head_sha: run.head_sha, name: 'Task-List PR Gate (evaluate)', conclusion: 'success',
    steps: [
      { name: 'Start check run', conclusion: 'success', started_at: start, completed_at: start },
      { name: 'Validate registration and completion evidence', conclusion: 'success' },
      { name: 'Report check run', conclusion: 'success', started_at: finish, completed_at: finish },
    ],
  };
  const verify = (checkRuns, officialRun = run, jobs = [job]) => validator.verifySupersededTaskListGateChecks({
    checkRuns, repository, prNumber: 56, headSha, mergedAt,
    getRun: async id => {
      assert.equal(id, 12);
      return officialRun;
    },
    listJobs: async id => {
      assert.equal(id, 12);
      return jobs;
    },
  });
  const summarize = (checkRuns, supersededTaskListGateChecks) =>
    summarizeChecks({ checkRuns, statuses: [], mergedAt, supersededTaskListGateChecks });
  const checks = [pending, success];
  const superseded = await verify(checks);
  assert.deepEqual(superseded, new Set([10]));
  assert.deepEqual(summarize(checks, superseded), ['success']);
  for (const rejected of [
    { ...success, head_sha: 'b'.repeat(40) },
    { ...success, app: { ...success.app, id: 99 } },
    { ...success, check_suite: { id: 99 } },
    { ...success, output: { summary: success.output.summary.replace('#56', '#57') } },
    { ...success, started_at: mergedAt, completed_at: '2026-12-13T05:01:00Z' },
    { ...success, started_at: pending.started_at },
    { ...success, details_url: 'https://github.com/Mannschaft2026/mannschaft/actions/runs/99' },
    { ...success, conclusion: 'failure' },
  ]) {
    const inputs = [pending, rejected];
    const result = await verify(inputs);
    assert.equal(result.size, 0);
    assert.throws(() => summarize(inputs, result), /実行中/);
  }
  for (const rejected of [
    { ...run, path: '.github/workflows/other.yml' },
    { ...run, head_branch: 'other' },
    { ...run, conclusion: 'cancelled' },
    { ...run, updated_at: start },
  ]) {
    assert.equal((await verify(checks, rejected)).size, 0);
  }
  assert.equal((await verify(checks, run, [{ ...job, steps: job.steps.slice(0, 2) }])).size, 0);
  for (const later of [
    { ...pending, id: 12, started_at: finish },
    { ...pending, id: 13, name: '別の必須チェック' },
  ]) {
    const inputs = [...checks, later];
    assert.throws(() => summarize(inputs, superseded), /実行中/);
  }
  const failure = { ...success, id: 12, completed_at: mergedAt, conclusion: 'failure' };
  assert.deepEqual(summarize([...checks, failure], superseded), ['failure']);
  const misleading = { ...success, id: 13, completed_at: mergedAt, check_suite: { id: 99 } };
  const conflictingChecks = [...checks, failure, misleading];
  const conflict = await verify(conflictingChecks);
  assert.equal(conflict.size, 0);
  assert.throws(() => summarize(conflictingChecks, conflict), /実行中/);
  const overlaps = [{ ...failure, started_at: '2026-12-13T04:00:08Z', completed_at: '2026-12-13T04:00:09Z' }, ...checks];
  const overlap = await verify(overlaps);
  assert.equal(overlap.size, 0);
  assert.throws(() => summarize(overlaps, overlap), /実行中/);
  assert.deepEqual(await verify(checks, { ...run, updated_at: '2026-12-13T05:00:01Z' }), superseded);
});


// ---- CMP-261218-1101: DB だけの変更の区分 scope=db-only（2026-12-18 マスター裁可「案1で」） ----
const MIGRATION = 'backend/src/main/resources/db/migration/V262.20261201000000__add_archive_columns.sql';
const naDbOnly = { status: 'not-applicable', reason: '画面・API に触れない DB だけの変更', scope: 'db-only' };
const realDb = { status: 'passed', evidence: 'scripts/check.mjs' };
const dbOnlyEvidence = { ...evidence, scope: 'db-only', stages: { review: passed, real: realDb, exploratory: naDbOnly } };

test('db-only AC1: migration SQL と backend/src/test・docs だけなら db-only', () => {
  assert.equal(infer([MIGRATION]), 'db-only');
  assert.equal(infer([MIGRATION, 'backend/src/test/java/com/mannschaft/app/ArchiveColumnsTest.java']), 'db-only');
  assert.equal(infer([MIGRATION, 'docs/architecture/er/moderation.md', 'docs/features/x.md']), 'db-only');
  assert.equal(infer([MIGRATION, 'backend/src/test/java/A.java', 'docs/architecture/er/README.md']), 'db-only');
  assert.equal(infer([{ filename: MIGRATION, status: 'added' }]), 'db-only');
  assert.equal(infer(['backend/src/main/resources/db/migration/rollback/R262__x.sql']), 'db-only');
});

test('db-only AC1: Java main・FE・設定・openapi.json・その他の tooling が1件でも混じれば app', () => {
  assert.equal(infer([MIGRATION, 'backend/src/main/java/com/mannschaft/app/A.java']), 'app');
  assert.equal(infer([MIGRATION, 'frontend/app/pages/index.vue']), 'app');
  assert.equal(infer([MIGRATION, 'backend/src/main/resources/application.yml']), 'app');
  assert.equal(infer([MIGRATION, 'backend/src/main/resources/application-local.yml']), 'app');
  assert.equal(infer([MIGRATION, 'docs/openapi.json']), 'app');
  assert.equal(infer([MIGRATION, 'frontend/tests/unit/a.spec.ts']), 'app');
  assert.equal(infer([MIGRATION, 'scripts/check.mjs']), 'app');
  assert.equal(infer([MIGRATION, '.github/workflows/x.yml']), 'app');
  assert.equal(infer([MIGRATION, 'backend/build.gradle']), 'app');
});

test('db-only AC1: migration が無ければ db-only にならず、migration に見えて違うものは app', () => {
  assert.equal(infer(['backend/src/test/java/A.java', 'docs/a.md']), 'test-only');
  assert.equal(infer(['docs/architecture/er/README.md']), 'tooling');
  assert.equal(infer(['backend/src/main/resources/db/migration/README.md']), 'app');
  assert.equal(infer(['backend/src/main/resources/db/seed/x.sql']), 'app');
  assert.equal(infer(['backend/src/main/resources/db/migrationx/V1__a.sql']), 'app');
  assert.equal(infer(['backend/src/main/resources/db/migration/../application.sql']), 'app');
  assert.equal(infer([{ filename: MIGRATION, previous_filename: 'backend/src/main/resources/application.yml', status: 'renamed' }]), 'app');
});

test('db-only AC6 空: 変更ファイル0件は scope を推定せず拒否', () => {
  assert.throws(() => infer([]), /変更ファイル/);
  assert.throws(() => validateEvidence(dbOnlyEvidence, 'CMP-260101-0101', withFiles([])), /変更ファイル/);
});

test('db-only AC2/AC3: real passed・exploratory 理由付き n/a で通り、exploratory passed も通る', () => {
  assert.doesNotThrow(() => validateEvidence(dbOnlyEvidence, 'CMP-260101-0101', withFiles([MIGRATION, 'backend/src/test/java/A.java'])));
  assert.doesNotThrow(() => validateEvidence(dbOnlyEvidence, 'CMP-260101-0101', withFiles([MIGRATION, 'docs/a.md'])));
  const allPassed = { ...dbOnlyEvidence, stages: { review: passed, real: realDb, exploratory: passed } };
  assert.doesNotThrow(() => validateEvidence(allPassed, 'CMP-260101-0101', withFiles([MIGRATION])));
});

test('db-only AC2 不正: real を not-applicable にすると拒否', () => {
  const bad = { ...dbOnlyEvidence, stages: { review: passed, real: naDbOnly, exploratory: naDbOnly } };
  assert.throws(() => validateEvidence(bad, 'CMP-260101-0101', withFiles([MIGRATION])), /real/);
  const badScope = { ...dbOnlyEvidence, stages: { review: passed, real: { ...naDbOnly, scope: 'tooling' }, exploratory: naDbOnly } };
  assert.throws(() => validateEvidence(badScope, 'CMP-260101-0101', withFiles([MIGRATION])), /real|not-applicable/);
});

test('db-only AC3 不正: exploratory の not-applicable で理由が空・stage.scope 不一致なら拒否', () => {
  for (const reason of ['', '   ', undefined]) {
    const bad = { ...dbOnlyEvidence, stages: { review: passed, real: realDb, exploratory: { ...naDbOnly, reason } } };
    assert.throws(() => validateEvidence(bad, 'CMP-260101-0101', withFiles([MIGRATION])), /reason/);
  }
  const mismatch = { ...dbOnlyEvidence, stages: { review: passed, real: realDb, exploratory: { ...naDbOnly, scope: 'tooling' } } };
  assert.throws(() => validateEvidence(mismatch, 'CMP-260101-0101', withFiles([MIGRATION])), /not-applicable/);
});

test('db-only AC4: review は app と同じく passed 必須', () => {
  const bad = { ...dbOnlyEvidence, stages: { review: naDbOnly, real: realDb, exploratory: naDbOnly } };
  assert.throws(() => validateEvidence(bad, 'CMP-260101-0101', withFiles([MIGRATION])), /review/);
});

test('db-only: 申告 scope は推定と一致するか app のみ。app の PR を db-only と申告すれば拒否', () => {
  assert.throws(() => validateEvidence(dbOnlyEvidence, 'CMP-260101-0101', withFiles([MIGRATION, 'backend/src/main/java/A.java'])), /scope/);
  assert.throws(() => validateEvidence({ ...evidence, scope: 'tooling' }, 'CMP-260101-0101', withFiles([MIGRATION])), /scope/);
  const testOnlyDeclared = { ...testOnlyEvidence };
  assert.throws(() => validateEvidence(testOnlyDeclared, 'CMP-260101-0101', withFiles([MIGRATION, 'backend/src/test/java/A.java'])), /scope/);
  // tooling / test-only では db-only の n/a を使えない
  const crossNa = { ...evidence, scope: 'tooling', stages: { review: passed, real: n_a, exploratory: naDbOnly } };
  assert.throws(() => validateEvidence(crossNa, 'CMP-260101-0101', validationOptions), /not-applicable/);
});

test('db-only AC5: 既存の app 申告（migration だけの PR を app で締めた記録）は従来どおり通り、app で n/a は従来どおり拒否', () => {
  const appPassed = { ...evidence, scope: 'app', stages: { review: passed, real: passed, exploratory: passed } };
  assert.doesNotThrow(() => validateEvidence(appPassed, 'CMP-260101-0101', withFiles([MIGRATION])));
  const appNa = { ...appPassed, stages: { review: passed, real: passed, exploratory: { ...naDbOnly, scope: 'app' } } };
  assert.throws(() => validateEvidence(appNa, 'CMP-260101-0101', withFiles([MIGRATION])));
});

test('db-only AC2 不正: real の証跡が GitHub URL だけ（適用記録ファイルが無い）なら拒否、存在しないファイルも拒否', () => {
  const withUrl = { ...dbOnlyEvidence, stages: { review: passed, real: { status: 'passed', evidence: 'https://github.com/owner/repo/pull/1' }, exploratory: naDbOnly } };
  assert.throws(() => validateEvidence(withUrl, 'CMP-260101-0101', withFiles([MIGRATION])), /db-onlyのrealの証跡/);
  const missing = { ...dbOnlyEvidence, stages: { review: passed, real: { status: 'passed', evidence: 'docs/evidence/CMP-260101-0101/none.md' }, exploratory: naDbOnly } };
  assert.throws(() => validateEvidence(missing, 'CMP-260101-0101', withFiles([MIGRATION])), /存在しません/);
});

// ---- CMP-261229-2235: 理由が「PR の題・本文の CMP-ID の数」だけの Task-List PR Gate の failure（2026-12-29 マスター裁可「よい」） ----
// #6161 の実データを模す（head e26f9350…、mergedAt 2026-12-22T23:34:52Z）。19:07Z に success、本文の編集で 22:18:53Z に cancelled、
// 22:19:28Z に「found 2」の failure で完了し、そのままマージされた（公式 run 51184671279）。
const BODY_REPO = 'Mannschaft2026/mannschaft';
const BODY_HEAD = 'e26f93509ecc5d92a18baec50241ea017f52149f';
const BODY_MERGED_AT = '2026-12-22T23:34:52Z';
const BODY_RUN_URL = `https://github.com/${BODY_REPO}/actions/runs/51184671279`;
const BODY_REASON = 'Code PR must contain exactly one CMP-ID in its title or body; found 2.';
const bodyGa = { id: 15368, slug: 'github-actions' };
const bodyGateCheck = (overrides = {}) => ({
  id: 158088064421, name: 'Task-List PR Gate', status: 'completed', conclusion: 'failure',
  head_sha: BODY_HEAD, app: bodyGa, check_suite: { id: 7001 },
  started_at: '2026-12-22T22:19:06Z', completed_at: '2026-12-22T22:19:28Z',
  details_url: BODY_RUN_URL,
  output: { title: 'Task-List PR Gate: 不合格', summary: `PR #6161 の検査に失敗した。\n\n${BODY_REASON}\n\n詳細: ${BODY_RUN_URL}`, text: null },
  ...overrides,
});
const bodyOtherChecks = () => [
  { id: 157949049782, name: 'Task-List PR Gate', status: 'completed', conclusion: 'success', head_sha: BODY_HEAD, app: bodyGa, check_suite: { id: 7000 },
    started_at: '2026-12-22T19:07:20Z', completed_at: '2026-12-22T19:07:36Z',
    output: { summary: `PR #6161 の台帳登録・完了証拠の検査に合格した。\n\n詳細: https://github.com/${BODY_REPO}/actions/runs/51144603262` } },
  { id: 158087856374, name: 'Task-List PR Gate', status: 'completed', conclusion: 'cancelled', head_sha: BODY_HEAD, app: bodyGa, check_suite: { id: 7002 },
    started_at: '2026-12-22T22:18:40Z', completed_at: '2026-12-22T22:18:53Z' },
  { id: 900001, name: 'Compile & Test', status: 'completed', conclusion: 'success', head_sha: BODY_HEAD, app: bodyGa, check_suite: { id: 7100 },
    started_at: '2026-12-22T21:00:00Z', completed_at: '2026-12-22T21:40:00Z' },
  { id: 900002, name: 'Lighthouse CI', status: 'completed', conclusion: 'skipped', head_sha: BODY_HEAD, app: bodyGa, check_suite: { id: 7101 },
    started_at: '2026-12-22T21:00:00Z', completed_at: '2026-12-22T21:00:01Z' },
];
const bodyRun = (overrides = {}) => ({
  id: 51184671279, html_url: BODY_RUN_URL, run_attempt: 1,
  repository: { full_name: BODY_REPO }, head_repository: { full_name: BODY_REPO },
  path: '.github/workflows/task-list-pr-gate.yml', head_branch: 'main', event: 'workflow_run', head_sha: 'e7f63d76d2c276c6acc7166648fd20c42b048106',
  status: 'completed', conclusion: 'failure', run_started_at: '2026-12-22T22:18:53Z', updated_at: '2026-12-22T22:19:31Z',
  ...overrides,
});
const bodyJob = (overrides = {}) => ({
  id: 158087967352, run_id: 51184671279, run_attempt: 1, head_sha: 'e7f63d76d2c276c6acc7166648fd20c42b048106', name: 'Task-List PR Gate (evaluate)', conclusion: 'failure',
  steps: [
    { name: 'Start check run', conclusion: 'success', started_at: '2026-12-22T22:19:06Z', completed_at: '2026-12-22T22:19:06Z' },
    { name: 'Validate registration and completion evidence', conclusion: 'failure', started_at: '2026-12-22T22:19:24Z', completed_at: '2026-12-22T22:19:28Z' },
    { name: 'Report check run', conclusion: 'success', started_at: '2026-12-22T22:19:28Z', completed_at: '2026-12-22T22:19:29Z' },
  ],
  ...overrides,
});
const bodyWaiver = (overrides = {}) => ({ reason: 'マージ直前に本文へ CMP-ID が2つ入った。検分・実機・探索は済んでいる', checkRunId: 158088064421, ...overrides });
// 公式ジョブ（158087967352）の annotation。core.setFailed の文言が failure で残る（実データ）。
const bodyAnnotations = (message = BODY_REASON) => [
  { annotation_level: 'warning', message: 'Node.js 20 is deprecated.' },
  { annotation_level: 'failure', message },
];
const verifyBody = ({ waiver = bodyWaiver(), checkRuns = [...bodyOtherChecks(), bodyGateCheck()], statuses = [], run = bodyRun(), jobs = [bodyJob()], prNumber = 6161, annotations = bodyAnnotations() } = {}) =>
  validator.verifyTaskListGateBodyWaiver({
    waiver, checkRuns, statuses, repository: BODY_REPO, prNumber, headSha: BODY_HEAD, mergedAt: BODY_MERGED_AT,
    getRun: async (id) => { assert.equal(id, 51184671279); return run; },
    listJobs: async (id) => { assert.equal(id, 51184671279); return jobs; },
    listAnnotations: async (id) => { assert.equal(id, 158087967352); return annotations; },
  });
const bodyEvidence = (waiver = bodyWaiver()) => ({ ...evidence, implementation: { ...evidence.implementation, taskListGateBodyWaiver: waiver } });
const withBodyChecks = (checks, waivedTaskListGateFailure = { checkRunId: 158088064421 }) =>
  ({ ...validationOptions, implementation: { ...validationOptions.implementation, checks, waivedTaskListGateFailure } });

test('CMP-261229-2235 正: #6161 型（理由が CMP-ID の数だけの failure）を申告すれば、照合して判定から除き、完了証拠が合格する', async () => {
  const checkRuns = [...bodyOtherChecks(), bodyGateCheck()];
  const waived = await verifyBody();
  assert.deepEqual(waived, { checkRunId: 158088064421 });
  const checks = summarizeChecks({ checkRuns, statuses: [], mergedAt: BODY_MERGED_AT, waivedTaskListGateFailure: waived });
  assert.ok(!checks.includes('failure'));
  assert.ok(checks.includes('success'));
  assert.doesNotThrow(() => validateEvidence(bodyEvidence(), 'CMP-260101-0101', withBodyChecks(checks)));
  // 申告が無ければ、同じ記録は従来どおり failure で拒否される
  const plain = summarizeChecks({ checkRuns, statuses: [], mergedAt: BODY_MERGED_AT });
  assert.ok(plain.includes('failure'));
  assert.throws(() => validateEvidence(evidence, 'CMP-260101-0101', withBodyChecks(plain)), /check/);
});

test('CMP-261229-2235 正: 現行の commit status（公式ゲート・不合格: CMP-ID の数）でも、申告した status を照合して除く', async () => {
  const status = {
    id: 4401, context: 'Task-List PR Gate', state: 'failure', created_at: '2026-12-22T22:19:29Z', target_url: BODY_RUN_URL,
    description: `不合格: ${BODY_REASON}`, creator: { login: 'github-actions[bot]', type: 'Bot' },
  };
  const pending = { ...status, id: 4400, state: 'pending', created_at: '2026-12-22T22:19:06Z', description: '検査中: PR #6161 の台帳登録・完了証拠を検査している' };
  // 直前の公式の結果（別の run の success）
  const earlier = { ...status, id: 4300, state: 'success', created_at: '2026-12-22T19:07:36Z', target_url: `https://github.com/${BODY_REPO}/actions/runs/51144603262`, description: 'PR #6161 の台帳登録・完了証拠の検査に合格した' };
  const statusJob = bodyJob({ steps: [
    { name: 'Report pending status', conclusion: 'success', started_at: '2026-12-22T22:19:06Z', completed_at: '2026-12-22T22:19:06Z' },
    { name: 'Validate registration and completion evidence', conclusion: 'failure', started_at: '2026-12-22T22:19:24Z', completed_at: '2026-12-22T22:19:28Z' },
    { name: 'Report result status', conclusion: 'success', started_at: '2026-12-22T22:19:28Z', completed_at: '2026-12-22T22:19:30Z' },
  ] });
  const checkRuns = bodyOtherChecks().filter(check => check.name !== 'Task-List PR Gate');
  const statuses = [earlier, pending, status];
  const waiver = { reason: '本文に CMP-ID が2つ入った', statusId: 4401 };
  const waived = await verifyBody({ waiver, checkRuns, statuses, jobs: [statusJob] });
  assert.deepEqual(waived, { statusId: 4401 });
  const checks = summarizeChecks({ checkRuns, statuses, mergedAt: BODY_MERGED_AT, waivedTaskListGateFailure: waived });
  assert.ok(!checks.includes('failure'));
  assert.doesNotThrow(() => validateEvidence(bodyEvidence(waiver), 'CMP-260101-0101', withBodyChecks(checks, waived)));
  // 同じ run の pending が別PRの検査（同じ head SHA から開き直した PR など）なら除かない
  await assert.rejects(verifyBody({ waiver, checkRuns, statuses: [earlier, { ...pending, description: '検査中: PR #9999 の台帳登録・完了証拠を検査している' }, status], jobs: [statusJob] }), /taskListGateBodyWaiver/);
  await assert.rejects(verifyBody({ waiver, checkRuns, statuses: [earlier, status], jobs: [statusJob] }), /taskListGateBodyWaiver/);
  // 直前の公式の結果が無い・登録の不合格なら除かない
  await assert.rejects(verifyBody({ waiver, checkRuns, statuses: [pending, status], jobs: [statusJob] }), /taskListGateBodyWaiver/);
  await assert.rejects(verifyBody({ waiver, checkRuns, statuses: [{ ...earlier, state: 'failure', description: '不合格: CMP-X must be registered as 実装中 on main (state: 未着手).' }, pending, status], jobs: [statusJob] }), /taskListGateBodyWaiver/);
  // 説明が別の理由・作成者が公式でない・状態が error なら除かない
  for (const rejected of [
    { ...status, description: '不合格: CMP-261216-1823 must be registered as 実装中 on main (state: 完了).' },
    { ...status, creator: { login: 'someone', type: 'User' } },
    { ...status, state: 'error' },
  ]) {
    await assert.rejects(verifyBody({ waiver, checkRuns, statuses: [earlier, pending, rejected], jobs: [statusJob] }));
  }
  // 申告した status がマージ時点の最新でない（後に別の failure がある）なら除かない
  const later = { ...status, id: 4402, created_at: '2026-12-22T23:00:00Z', description: '不合格: 検査中に例外が起きた: boom' };
  await assert.rejects(verifyBody({ waiver, checkRuns, statuses: [...statuses, later], jobs: [statusJob] }));
});

test('CMP-261229-2235 負: 理由が別の failure（台帳の登録・構造・完了証拠そのもの・例外）は申告しても除かない', async () => {
  for (const reason of [
    'CMP-261216-1823 must be registered as 実装中 on main (state: 完了).',
    'CMP-261216-1823 must appear exactly once in the task list (docs/task-list.md or docs/task-list/*.md) on main; found 0.',
    'CMP-260101-0101: CI runが必要です',
    '検査中に例外が起きた: Code PR must contain exactly one CMP-ID in its title or body; found 2.',
    'Code PR must contain exactly one CMP-ID in its title or body; found 1.',
    'Code PR must contain exactly one CMP-ID in its title or body; found 2. ほかの理由',
  ]) {
    const check = bodyGateCheck({ output: { summary: `PR #6161 の検査に失敗した。\n\n${reason}\n\n詳細: ${BODY_RUN_URL}` } });
    await assert.rejects(verifyBody({ checkRuns: [...bodyOtherChecks(), check] }), /taskListGateBodyWaiver/, reason);
  }
  // output が無い・別PRの番号・詳細の run が違う
  for (const check of [
    bodyGateCheck({ output: { summary: null } }),
    bodyGateCheck({ output: null }),
    bodyGateCheck({ output: { summary: `PR #6162 の検査に失敗した。\n\n${BODY_REASON}\n\n詳細: ${BODY_RUN_URL}` } }),
    bodyGateCheck({ details_url: `https://github.com/${BODY_REPO}/actions/runs/99` }),
  ]) {
    await assert.rejects(verifyBody({ checkRuns: [...bodyOtherChecks(), check] }), /taskListGateBodyWaiver/);
  }
  // 公式 run・ジョブと突き合わせられない（別 workflow・main 以外・検査ステップが failure でない・報告ステップの時刻が合わない）
  for (const run of [bodyRun({ path: '.github/workflows/other.yml' }), bodyRun({ head_branch: 'feature/x' }), bodyRun({ conclusion: 'success' }), bodyRun({ event: 'pull_request' })]) {
    await assert.rejects(verifyBody({ run }), /taskListGateBodyWaiver/);
  }
  const steps = bodyJob().steps;
  for (const jobs of [
    [],
    [bodyJob({ steps: steps.map(step => step.name === 'Validate registration and completion evidence' ? { ...step, conclusion: 'success' } : step) })],
    [bodyJob({ steps: steps.filter(step => step.name !== 'Report check run') })],
    [bodyJob({ run_attempt: 2 })],
  ]) {
    await assert.rejects(verifyBody({ jobs }), /taskListGateBodyWaiver/);
  }
});

test('CMP-261229-2235 負: 他の check が failure なら、ゲートの failure を除いても拒否する', async () => {
  const checkRuns = [...bodyOtherChecks(), bodyGateCheck(),
    { id: 900003, name: 'PR 軽量検査', status: 'completed', conclusion: 'failure', head_sha: BODY_HEAD, app: bodyGa, check_suite: { id: 7102 },
      started_at: '2026-12-22T21:00:00Z', completed_at: '2026-12-22T21:05:00Z' }];
  const waived = await verifyBody({ checkRuns });
  const checks = summarizeChecks({ checkRuns, statuses: [], mergedAt: BODY_MERGED_AT, waivedTaskListGateFailure: waived });
  assert.ok(checks.includes('failure'));
  assert.throws(() => validateEvidence(bodyEvidence(), 'CMP-260101-0101', withBodyChecks(checks)), /check/);
  // 同名でも別 app・別の名前の failure は申告の対象にならない
  await assert.rejects(verifyBody({ waiver: bodyWaiver({ checkRunId: 900003 }), checkRuns }), /taskListGateBodyWaiver/);
  await assert.rejects(verifyBody({ checkRuns: [...bodyOtherChecks(), bodyGateCheck({ app: { id: 999, slug: 'other-app' } })] }), /taskListGateBodyWaiver/);
});

test('CMP-261229-2235 負: 申告が無ければ除かず、除いた記録の値は申告が無い証拠では受け付けない', () => {
  const checkRuns = [...bodyOtherChecks(), bodyGateCheck()];
  const checks = summarizeChecks({ checkRuns, statuses: [], mergedAt: BODY_MERGED_AT });
  assert.ok(checks.includes('failure'));
  // 照合済みの値が混ざっても、証拠 JSON が申告していなければ受け付けない
  const waivedChecks = summarizeChecks({ checkRuns, statuses: [], mergedAt: BODY_MERGED_AT, waivedTaskListGateFailure: { checkRunId: 158088064421 } });
  assert.throws(() => validateEvidence(evidence, 'CMP-260101-0101', withBodyChecks(waivedChecks)), /check/);
});

test('CMP-261229-2235 負: 申告の check run ID が違う（別の記録・マージ時点の最新でない・存在しない）なら除かない', async () => {
  // 存在しない ID
  await assert.rejects(verifyBody({ waiver: bodyWaiver({ checkRunId: 1 }) }), /taskListGateBodyWaiver/);
  // マージ前の success・cancelled を指す
  await assert.rejects(verifyBody({ waiver: bodyWaiver({ checkRunId: 157949049782 }) }), /taskListGateBodyWaiver/);
  await assert.rejects(verifyBody({ waiver: bodyWaiver({ checkRunId: 158087856374 }) }), /taskListGateBodyWaiver/);
  // 申告した failure の後に、別の理由の failure がマージ前に完了している（申告した記録はマージ時点の最新ではない）
  const later = bodyGateCheck({ id: 158100000000, started_at: '2026-12-22T23:00:00Z', completed_at: '2026-12-22T23:00:20Z',
    output: { summary: `PR #6161 の検査に失敗した。\n\nCMP-X must be registered as 実装中 on main (state: 完了).\n\n詳細: ${BODY_RUN_URL}` } });
  await assert.rejects(verifyBody({ checkRuns: [...bodyOtherChecks(), bodyGateCheck(), later] }), /taskListGateBodyWaiver/);
  // 別の head SHA・マージ後に完了した記録
  await assert.rejects(verifyBody({ checkRuns: [...bodyOtherChecks(), bodyGateCheck({ head_sha: 'b'.repeat(40) })] }), /taskListGateBodyWaiver/);
  await assert.rejects(verifyBody({ checkRuns: [...bodyOtherChecks(), bodyGateCheck({ completed_at: '2026-12-23T00:00:00Z' })] }), /taskListGateBodyWaiver/);
  // 照合済みの ID と違う failure は summarize で除かない
  const checks = summarizeChecks({ checkRuns: [...bodyOtherChecks(), bodyGateCheck()], statuses: [], mergedAt: BODY_MERGED_AT, waivedTaskListGateFailure: { checkRunId: 42 } });
  assert.ok(checks.includes('failure'));
});

test('CMP-261229-2235 負: 申告の形（理由が空・ID が無い・両方ある・余計な値）は拒否する', async () => {
  for (const waiver of [
    bodyWaiver({ reason: '' }),
    bodyWaiver({ reason: '   ' }),
    bodyWaiver({ reason: undefined }),
    { reason: '理由' },
    { reason: '理由', checkRunId: 158088064421, statusId: 4401 },
    bodyWaiver({ checkRunId: 0 }),
    bodyWaiver({ checkRunId: '158088064421' }),
    [],
    null,
  ]) {
    assert.throws(() => validator.validateTaskListGateBodyWaiverShape(waiver), /taskListGateBodyWaiver/, JSON.stringify(waiver));
    assert.throws(() => validateEvidence(bodyEvidence(waiver), 'CMP-260101-0101', validationOptions), /taskListGateBodyWaiver/, JSON.stringify(waiver));
    await assert.rejects(verifyBody({ waiver }), /taskListGateBodyWaiver/);
  }
});

test('CMP-261229-2235 W: ゲートの workflow は申告があるときだけ公式 run・ジョブを取得して照合し、照合結果だけを要約に渡す', () => {
  const workflow = readFileSync(new URL('../.github/workflows/task-list-pr-gate.yml', import.meta.url), 'utf8');
  assert.match(workflow, /if \(declaredGateBodyWaiver !== undefined && implementationPr\.merged_at\) \{/);
  assert.match(workflow, /waivedTaskListGateFailure = await trustedValidator\.verifyTaskListGateBodyWaiver\(\{/);
  assert.match(workflow, /waiver: declaredGateBodyWaiver, checkRuns, statuses, repository: `\$\{owner\}\/\$\{repo\}`, prNumber,/);
  assert.match(workflow, /listJobs: run_id => github\.paginate\(github\.rest\.actions\.listJobsForWorkflowRun, \{ owner, repo, run_id, filter: 'latest', per_page: 100 \}\)/);
  // 申告が無ければ null のまま要約に渡す（除かない）
  assert.match(workflow, /let waivedTaskListGateFailure = null;/);
});

test('CMP-261229-2235 検分1: 先に出ていた別の理由の不合格を、CMP-ID の数の不合格で隠させない（直前の公式の結果が success であることを求める）', async () => {
  const [success, cancelled, ...others] = bodyOtherChecks();
  const registration = { ...success, id: 157949049783, conclusion: 'failure',
    output: { summary: `PR #6161 の検査に失敗した。\n\nCMP-261216-1823 must be registered as 実装中 on main (state: 未着手).\n\n詳細: ${BODY_RUN_URL}` } };
  // A: 直前が登録の不合格（cancelled を挟んでも）なら拒否
  await assert.rejects(verifyBody({ checkRuns: [registration, cancelled, ...others, bodyGateCheck()] }), /taskListGateBodyWaiver/);
  // A2: 過去の Gate の結果が1件も無ければ拒否
  await assert.rejects(verifyBody({ checkRuns: [...others, bodyGateCheck()] }), /taskListGateBodyWaiver/);
  // 取り消ししか無い場合も拒否
  await assert.rejects(verifyBody({ checkRuns: [cancelled, ...others, bodyGateCheck()] }), /taskListGateBodyWaiver/);
  // success の後の CMP-ID の数だけの不合格（found 0）は飛ばして、その前の success を根拠にできる
  const bodyZero = bodyGateCheck({ id: 158087000000, started_at: '2026-12-22T20:00:00Z', completed_at: '2026-12-22T20:00:20Z',
    output: { summary: `PR #6161 の検査に失敗した。\n\nCode PR must contain exactly one CMP-ID in its title or body; found 0.\n\n詳細: ${BODY_RUN_URL}` } });
  assert.deepEqual(await verifyBody({ checkRuns: [success, bodyZero, cancelled, ...others, bodyGateCheck()] }), { checkRunId: 158088064421 });
  // 同時刻に success と別の理由の不合格が並ぶなら根拠にしない
  await assert.rejects(verifyBody({ checkRuns: [success, { ...registration, completed_at: success.completed_at }, ...others, bodyGateCheck()] }), /taskListGateBodyWaiver/);
});

test('CMP-261229-2235 検分2: 公式ジョブの failure の annotation が記録の理由と一致しなければ除かない（理由だけを書き換えた記録の偽造）', async () => {
  for (const annotations of [
    bodyAnnotations('CMP-261216-1823 must be registered as 実装中 on main (state: 未着手).'),
    [{ annotation_level: 'warning', message: BODY_REASON }],
    [],
    [...bodyAnnotations(), { annotation_level: 'failure', message: 'Process completed with exit code 1.' }],
  ]) {
    await assert.rejects(verifyBody({ annotations }), /taskListGateBodyWaiver/, JSON.stringify(annotations));
  }
  await assert.rejects(validator.verifyTaskListGateBodyWaiver({
    waiver: bodyWaiver(), checkRuns: [...bodyOtherChecks(), bodyGateCheck()], statuses: [], repository: BODY_REPO, prNumber: 6161,
    headSha: BODY_HEAD, mergedAt: BODY_MERGED_AT, getRun: async () => bodyRun(), listJobs: async () => [bodyJob()],
  }), /annotation/);
});

test('CMP-261229-2235 検分3: 申告した ID がゲートの照合した記録と違う証拠は、同じ実装PRでも受け付けない', () => {
  const checkRuns = [...bodyOtherChecks(), bodyGateCheck()];
  const waived = { checkRunId: 158088064421 };
  const checks = summarizeChecks({ checkRuns, statuses: [], mergedAt: BODY_MERGED_AT, waivedTaskListGateFailure: waived });
  assert.doesNotThrow(() => validateEvidence(bodyEvidence(), 'CMP-260101-0101', withBodyChecks(checks, waived)));
  assert.throws(() => validateEvidence(bodyEvidence(bodyWaiver({ checkRunId: 1 })), 'CMP-260101-0101', withBodyChecks(checks, waived)), /taskListGateBodyWaiver/);
  assert.throws(() => validateEvidence(bodyEvidence({ reason: '理由', statusId: 158088064421 }), 'CMP-260101-0101', withBodyChecks(checks, waived)), /taskListGateBodyWaiver/);
  // ゲートが照合していない（照合結果が無い）申告は受け付けない
  assert.throws(() => validateEvidence(bodyEvidence(), 'CMP-260101-0101', withBodyChecks(checks, null)), /taskListGateBodyWaiver/);
});

test('CMP-261229-2235 検分6: 例外が照合する文言を workflow が出している（文言の同期）', () => {
  const workflow = readFileSync(new URL('../.github/workflows/task-list-pr-gate.yml', import.meta.url), 'utf8');
  assert.ok(workflow.includes('fail(`Code PR must contain exactly one CMP-ID in its title or body; found ${references.length}.`);'));
  assert.ok(workflow.includes(': `不合格: ${reason}`);'));
  assert.ok(workflow.includes('passed ? `${target} の台帳登録・完了証拠の検査に合格した`'));
  assert.ok(workflow.includes('description: `検査中: PR #${process.env.PULL_NUMBER} の台帳登録・完了証拠を検査している`,'));
  assert.match(workflow, /listAnnotations: check_run_id => github\.paginate\(github\.rest\.checks\.listAnnotations, \{ owner, repo, check_run_id, per_page: 100 \}\)/);
  assert.match(workflow, /const declaredGateBodyWaiver = evidenceObjects\.find\(other => other\.implementation\?\.pr === prNumber && other\.implementation\?\.taskListGateBodyWaiver !== undefined\)/);
  assert.match(workflow, /\n {20}waivedTaskListGateFailure,\n/);
});

test('CMP-261229-2235 検分7: 境界（status と check run の両方が failure、マージ時点で実行中の後続の failure、found 0）', async () => {
  const checkRuns = [...bodyOtherChecks(), bodyGateCheck()];
  const waived = await verifyBody();
  // 同名の公式 status も failure なら、check run だけを申告しても status の failure が残り拒否される
  const status = { id: 4401, context: 'Task-List PR Gate', state: 'failure', created_at: '2026-12-22T23:00:00Z', target_url: BODY_RUN_URL,
    description: `不合格: ${BODY_REASON}`, creator: { login: 'github-actions[bot]', type: 'Bot' } };
  const withStatus = summarizeChecks({ checkRuns, statuses: [status], mergedAt: BODY_MERGED_AT, waivedTaskListGateFailure: waived });
  assert.ok(withStatus.includes('failure'));
  assert.throws(() => validateEvidence(bodyEvidence(), 'CMP-260101-0101', withBodyChecks(withStatus, waived)), /check/);
  // マージ時点で実行中で、マージ後に failure で終わった後続の起動は除かない
  const inflight = bodyGateCheck({ id: 158100000001, started_at: '2026-12-22T23:34:00Z', completed_at: '2026-12-22T23:35:30Z' });
  const withInflight = summarizeChecks({ checkRuns: [...checkRuns, inflight], statuses: [], mergedAt: BODY_MERGED_AT, waivedTaskListGateFailure: waived });
  assert.ok(withInflight.includes('failure'));
  // found 0（CMP-ID が1つも無い）も CMP-ID の数だけの不合格として除く
  const zero = `Code PR must contain exactly one CMP-ID in its title or body; found 0.`;
  assert.deepEqual(await verifyBody({ checkRuns: [...bodyOtherChecks(), bodyGateCheck({ output: { summary: `PR #6161 の検査に失敗した。\n\n${zero}\n\n詳細: ${BODY_RUN_URL}` } })], annotations: bodyAnnotations(zero) }), waived);
});

test('CMP-261229-2235 再検分1: 根拠にする直前の success は、実装PRの番号の合格の文言のときだけ使う（同じ head SHA で開き直した別PRの合格では代えない）', async () => {
  const [success, cancelled, ...others] = bodyOtherChecks();
  const another = { ...success, output: { summary: success.output.summary.replace('PR #6161', 'PR #9999') } };
  await assert.rejects(verifyBody({ checkRuns: [another, cancelled, ...others, bodyGateCheck()] }), /taskListGateBodyWaiver/);
  await assert.rejects(verifyBody({ checkRuns: [{ ...success, output: null }, cancelled, ...others, bodyGateCheck()] }), /taskListGateBodyWaiver/);
  // 別PRの合格の後に実装PR自身の合格があれば、それを根拠にできる
  const own = { ...success, id: 157949049790, completed_at: '2026-12-22T20:00:00Z' };
  assert.deepEqual(await verifyBody({ checkRuns: [another, own, cancelled, ...others, bodyGateCheck()] }), { checkRunId: 158088064421 });
  // status でも、説明の PR 番号が違う合格は根拠にしない
  const status = { id: 4401, context: 'Task-List PR Gate', state: 'failure', created_at: '2026-12-22T22:19:29Z', target_url: BODY_RUN_URL,
    description: `不合格: ${BODY_REASON}`, creator: { login: 'github-actions[bot]', type: 'Bot' } };
  const pending = { ...status, id: 4400, state: 'pending', created_at: '2026-12-22T22:19:06Z', description: '検査中: PR #6161 の台帳登録・完了証拠を検査している' };
  const earlier = { ...status, id: 4300, state: 'success', created_at: '2026-12-22T19:07:36Z', target_url: `https://github.com/${BODY_REPO}/actions/runs/51144603262`, description: 'PR #9999 の台帳登録・完了証拠の検査に合格した' };
  const statusJob = bodyJob({ steps: [
    { name: 'Validate registration and completion evidence', conclusion: 'failure', started_at: '2026-12-22T22:19:24Z', completed_at: '2026-12-22T22:19:28Z' },
    { name: 'Report result status', conclusion: 'success', started_at: '2026-12-22T22:19:28Z', completed_at: '2026-12-22T22:19:30Z' },
  ] });
  await assert.rejects(verifyBody({ waiver: { reason: '理由', statusId: 4401 }, checkRuns: others, statuses: [earlier, pending, status], jobs: [statusJob] }), /taskListGateBodyWaiver/);
  assert.deepEqual(await verifyBody({ waiver: { reason: '理由', statusId: 4401 }, checkRuns: others, statuses: [{ ...earlier, description: 'PR #6161 の台帳登録・完了証拠の検査に合格した' }, pending, status], jobs: [statusJob] }), { statusId: 4401 });
});

// ---------------------------------------------------------------------------
// CMP-261126-2156: マスター裁可の例外（implementation.masterApprovedCheckWaivers）
// 実例: 実装PR #4957（head 153e2d83bd）の Frontend — CI（run 52400131091）の Install と集約の Type check が、
// #4957 自身の変更（旧い代理ログインの削除を main 側のテストがまだ参照していた）で failure のままマージされた。
// 修正 #6614（main のコミット 8555ecf00b）が入り、main の Frontend — CI run 52752589749（5760ea5434）が success に戻った。
const MA_REPO = 'Mannschaft2026/mannschaft';
const MA_HEAD = '153e2d83bddb1589cdf478bc7f9aeaf19da7a6b8';
const MA_MERGED_AT = '2026-12-29T02:51:22Z';
const MA_FIX_SHA = '8555ecf00ba1d838a6a475eed7ced045fb6aa153';
const MA_MAIN_HEAD = '5760ea543448054381ea3359ec099853a74e440e';
const MA_FAILED_RUN = 52400131091;
const MA_SUCCESS_RUN = 52752589749;
// 修正前の main（#4957 の merge commit de7dac4de を含み、修正 8555ecf00b を含まない 8cfa1de701）の Frontend — CI の push run。
// Install（Unit test (vitest) の useApi.errorClassification.spec.ts）と Type check が failure。
const MA_MAIN_FAILED_RUN = 52436315785;
const MA_MAIN_FAILED_HEAD = '8cfa1de701038fb65327cb0a5d4a0b59f70b66ec';
const MA_IMPL_MERGE = 'de7dac4de0ea33c2dbbd27f27a1fd66e68b63d9a';
const MA_SUITE = 141694989802;
const MA_WORKFLOW = 266561308;
const MA_NOW = Date.parse('2026-12-31T03:00:00Z'); // JST 2026-12-31 12:00
const maRunUrl = id => `https://github.com/${MA_REPO}/actions/runs/${id}`;
const maWaiver = (overrides = {}) => ({
  check: 'Install',
  checkRunId: 162086164358,
  failedRunId: MA_FAILED_RUN,
  failedRunUrl: maRunUrl(MA_FAILED_RUN),
  reason: '#4957 が消した旧い代理ログインを main 側のテストがまだ参照していて、Unit test (vitest) が落ちた',
  fixPr: 6614,
  fixCommitSha: MA_FIX_SHA,
  mainFailedRunId: MA_MAIN_FAILED_RUN,
  mainSuccessRunId: MA_SUCCESS_RUN,
  approvedDate: '2026-12-31',
  approvalQuote: '#6746 後に例外',
  ...overrides,
});
const maWaivers = () => [
  maWaiver(),
  maWaiver({ check: 'Type check', checkRunId: 162108700327, reason: '集約の Type check は Install の失敗を受けて落ちた' }),
];
const maCheck = (overrides = {}) => ({
  id: 162086164358, name: 'Install', status: 'completed', conclusion: 'failure', head_sha: MA_HEAD,
  app: { id: 15368, slug: 'github-actions' }, check_suite: { id: MA_SUITE },
  started_at: '2026-12-28T22:37:00Z', completed_at: '2026-12-28T23:17:15Z',
  details_url: `${maRunUrl(MA_FAILED_RUN)}/job/162086164358`,
  ...overrides,
});
const maCheckRuns = () => [
  maCheck(),
  maCheck({ id: 162108700327, name: 'Type check', started_at: '2026-12-28T23:19:13Z', completed_at: '2026-12-28T23:19:17Z', details_url: `${maRunUrl(MA_FAILED_RUN)}/job/162108700327` }),
  maCheck({ id: 162000000001, name: 'Backend build', conclusion: 'success', check_suite: { id: 141694989900 }, started_at: '2026-12-28T22:35:00Z', completed_at: '2026-12-28T23:00:00Z', details_url: `${maRunUrl(52400131000)}/job/162000000001` }),
];
const maFailedRun = (overrides = {}) => ({
  id: MA_FAILED_RUN, html_url: maRunUrl(MA_FAILED_RUN), repository: { full_name: MA_REPO }, head_repository: { full_name: MA_REPO },
  workflow_id: MA_WORKFLOW, path: '.github/workflows/frontend-ci.yml', head_sha: MA_HEAD, head_branch: 'feature/z-b-support-access',
  event: 'pull_request', status: 'completed', conclusion: 'failure', check_suite_id: MA_SUITE, run_attempt: 1,
  created_at: '2026-12-28T22:34:07Z', run_started_at: '2026-12-28T22:34:07Z',
  ...overrides,
});
const maFailedJobs = () => [
  { id: 162086164358, run_id: MA_FAILED_RUN, run_attempt: 1, head_sha: MA_HEAD, name: 'Install', conclusion: 'failure' },
  { id: 162108700327, run_id: MA_FAILED_RUN, run_attempt: 1, head_sha: MA_HEAD, name: 'Type check', conclusion: 'failure' },
];
const maSuccessRun = (overrides = {}) => ({
  id: MA_SUCCESS_RUN, html_url: maRunUrl(MA_SUCCESS_RUN), repository: { full_name: MA_REPO }, head_repository: { full_name: MA_REPO },
  workflow_id: MA_WORKFLOW, path: '.github/workflows/frontend-ci.yml', head_sha: MA_MAIN_HEAD, head_branch: 'main',
  event: 'push', status: 'completed', conclusion: 'success', run_attempt: 1,
  created_at: '2026-12-30T12:44:21Z', run_started_at: '2026-12-30T12:44:21Z',
  ...overrides,
});
const maSuccessJobs = () => [
  { id: 163000000001, run_id: MA_SUCCESS_RUN, run_attempt: 1, head_sha: MA_MAIN_HEAD, name: 'Install', conclusion: 'success' },
  { id: 163000000002, run_id: MA_SUCCESS_RUN, run_attempt: 1, head_sha: MA_MAIN_HEAD, name: 'Type check', conclusion: 'success' },
];
const maMainFailedRun = (overrides = {}) => maSuccessRun({
  id: MA_MAIN_FAILED_RUN, html_url: maRunUrl(MA_MAIN_FAILED_RUN), head_sha: MA_MAIN_FAILED_HEAD, conclusion: 'failure',
  created_at: '2026-12-29T02:51:25Z', run_started_at: '2026-12-29T02:51:25Z',
  ...overrides,
});
const maMainFailedJobs = () => [
  { id: 162208162958, run_id: MA_MAIN_FAILED_RUN, run_attempt: 1, head_sha: MA_MAIN_FAILED_HEAD, name: 'Install', conclusion: 'failure' },
  { id: 162208162999, run_id: MA_MAIN_FAILED_RUN, run_attempt: 1, head_sha: MA_MAIN_FAILED_HEAD, name: 'Type check', conclusion: 'failure' },
];
const maFixPull = (overrides = {}) => ({
  number: 6614, merged_at: '2026-12-29T07:21:21Z', merge_commit_sha: MA_FIX_SHA,
  base: { ref: 'main', repo: { full_name: MA_REPO } },
  ...overrides,
});
const maCompare = (overrides = {}) => (base, head) => {
  const key = `${base}...${head}`;
  if (key in overrides) {
    const value = overrides[key];
    if (value instanceof Error) throw value;
    return value;
  }
  if (base === MA_FIX_SHA && (head === 'main' || head === MA_MAIN_HEAD)) return { status: 'ahead', ahead_by: 12, behind_by: 0 };
  if (base === MA_IMPL_MERGE && [ 'main', MA_MAIN_HEAD, MA_MAIN_FAILED_HEAD ].includes(head)) return { status: 'ahead', ahead_by: 40, behind_by: 0 };
  if (base === MA_FIX_SHA && head === MA_MAIN_FAILED_HEAD) return { status: 'behind', ahead_by: 0, behind_by: 33 };
  throw new Error(`compare ${key} は用意していません`);
};
const verifyMaster = async ({ waivers = maWaivers(), checkRuns = maCheckRuns(), failedRun = maFailedRun(), failedJobs = maFailedJobs(),
  successRun = maSuccessRun(), successJobs = maSuccessJobs(), fixPull = maFixPull(), compare = maCompare(), now = MA_NOW,
  mainFailedRun = maMainFailedRun(), mainFailedJobs = maMainFailedJobs(), compareCalls = null,
  prNumber = 4957, headSha = MA_HEAD, mergedAt = MA_MERGED_AT, implementationMergeSha = MA_IMPL_MERGE } = {}) => validator.verifyMasterApprovedCheckWaivers({
  waivers, checkRuns, repository: MA_REPO, prNumber, headSha, mergedAt, implementationMergeSha, now,
  getRun: async id => {
    if (id === MA_FAILED_RUN) return failedRun;
    if (id === MA_SUCCESS_RUN) return successRun;
    if (id === MA_MAIN_FAILED_RUN) return mainFailedRun;
    throw new Error(`run ${id} を取得できません（404）`);
  },
  listJobs: async id => id === MA_FAILED_RUN ? failedJobs : id === MA_SUCCESS_RUN ? successJobs : id === MA_MAIN_FAILED_RUN ? mainFailedJobs : [],
  getPull: async number => {
    if (number === 6614) return fixPull;
    throw new Error(`PR ${number} を取得できません（404）`);
  },
  compareCommits: async (base, head) => {
    compareCalls?.push(`${base}...${head}`);
    return compare(base, head);
  },
});
const maEvidence = (waivers = maWaivers()) => ({
  ...evidence,
  implementation: { pr: 4957, sha: MA_HEAD, masterApprovedCheckWaivers: waivers },
});
const maOptions = (checks, verified) => ({
  ...validationOptions,
  implementation: { repository: 'owner/repo', merged: true, sha: MA_HEAD, checks, files: ['scripts/check.mjs'], masterApprovedCheckWaivers: verified },
  runs: new Map([[100, { repository: 'owner/repo', sha: MA_HEAD, conclusion: 'success' }]]),
});
const MA_VERIFIED = [{ check: 'Install', checkRunId: 162086164358 }, { check: 'Type check', checkRunId: 162108700327 }];

test('CMP-261126-2156 MA-1: 実例 #4957 の Install・Type check をマスター裁可の例外として照合し、判定から外せる（正の例）', async () => {
  assert.equal(validator.MASTER_APPROVED_CHECK_WAIVED, 'waived-master-approved');
  const verified = await verifyMaster();
  assert.deepEqual(verified, MA_VERIFIED);
  const checks = summarizeChecks({ checkRuns: maCheckRuns(), statuses: [], mergedAt: MA_MERGED_AT, masterApprovedCheckWaivers: verified });
  assert.deepEqual([...checks].sort(), ['success', 'waived-master-approved', 'waived-master-approved']);
  assert.doesNotThrow(() => validateEvidence(maEvidence(), 'CMP-260101-0101', maOptions(checks, verified)));
  // 例外が無ければ従来どおり拒否される
  const plain = summarizeChecks({ checkRuns: maCheckRuns(), statuses: [], mergedAt: MA_MERGED_AT });
  assert.ok(plain.includes('failure'));
  assert.throws(() => validateEvidence({ ...evidence, implementation: { pr: 4957, sha: MA_HEAD } }, 'CMP-260101-0101', maOptions(plain, [])), /失敗・未完了check/);
});

test('CMP-261126-2156 MA-2: 形の検査（必須欄の欠落・空・書式違い・未知のキー・重複）で不合格', async () => {
  const required = ['check', 'checkRunId', 'failedRunId', 'failedRunUrl', 'reason', 'fixPr', 'fixCommitSha', 'mainFailedRunId', 'mainSuccessRunId', 'approvedDate', 'approvalQuote'];
  const bad = [];
  for (const key of required) {
    const waiver = maWaiver();
    delete waiver[key];
    bad.push([waiver]);
  }
  bad.push(
    [maWaiver({ reason: '  ' })],
    [maWaiver({ approvalQuote: '' })],
    [maWaiver({ check: '' })],
    [maWaiver({ checkRunId: 0 })],
    [maWaiver({ failedRunId: '52400131091' })],
    [maWaiver({ fixPr: -1 })],
    [maWaiver({ mainSuccessRunId: 1.5 })],
    [maWaiver({ mainSuccessRunId: MA_FAILED_RUN })],
    [maWaiver({ mainFailedRunId: MA_SUCCESS_RUN })],
    [maWaiver({ mainFailedRunId: MA_FAILED_RUN })],
    [maWaiver({ mainFailedRunId: 0 })],
    [maWaiver({ fixCommitSha: '8555ecf00b' })],
    [maWaiver({ failedRunUrl: maRunUrl(52400131092) })],
    [maWaiver({ failedRunUrl: `http://github.com/${MA_REPO}/actions/runs/${MA_FAILED_RUN}` })],
    [maWaiver({ approvedDate: '2026/12/31' })],
    [maWaiver({ approvedDate: '2026-02-30' })],
    [maWaiver({ extra: 1 })],
    [maWaiver(), maWaiver()],
    [null],
  );
  for (const waivers of bad) {
    assert.throws(() => validator.validateMasterApprovedCheckWaiversShape(waivers), /masterApprovedCheckWaivers/, JSON.stringify(waivers));
    assert.throws(() => validateEvidence(maEvidence(waivers), 'CMP-260101-0101', validationOptions), /masterApprovedCheckWaivers/, JSON.stringify(waivers));
    await assert.rejects(verifyMaster({ waivers }), /masterApprovedCheckWaivers/, JSON.stringify(waivers));
  }
  for (const waivers of [[], {}, 'Install']) {
    assert.throws(() => validator.validateMasterApprovedCheckWaiversShape(waivers), /masterApprovedCheckWaivers/);
    assert.throws(() => validateEvidence(maEvidence(waivers), 'CMP-260101-0101', validationOptions), /masterApprovedCheckWaivers/);
  }
});

test('CMP-261126-2156 MA-3: 外す check run が実装PR head のマージ前の failure でなければ不合格', async () => {
  const [install, typeCheck, other] = maCheckRuns();
  const cases = [
    [typeCheck, other], // 申告した check run が head に無い
    [maCheck({ name: 'Lint' }), typeCheck, other], // 名前が違う
    [maCheck({ conclusion: 'success' }), typeCheck, other],
    [maCheck({ conclusion: 'cancelled' }), typeCheck, other],
    [maCheck({ head_sha: 'b'.repeat(40) }), typeCheck, other],
    [maCheck({ app: { id: 1, slug: 'other-app' } }), typeCheck, other],
    [maCheck({ completed_at: '2026-12-29T03:00:00Z' }), typeCheck, other], // マージ後に完了
    [maCheck({ check_suite: { id: 1 } }), typeCheck, other], // 失敗 run の check suite でない
    [maCheck({ details_url: `${maRunUrl(52400131000)}/job/162086164358` }), typeCheck, other], // 別の run を指す
    // マージ時点の同名の最新ではない（後で同名の success が完了している）
    [install, maCheck({ id: 162200000000, conclusion: 'success', completed_at: '2026-12-29T01:00:00Z', details_url: `${maRunUrl(MA_FAILED_RUN)}/job/162200000000` }), typeCheck, other],
  ];
  for (const checkRuns of cases) {
    await assert.rejects(verifyMaster({ checkRuns }), /masterApprovedCheckWaivers/, JSON.stringify(checkRuns[0]));
  }
  // check run 自身の URL に正規化された details_url は受け付ける
  const normalized = [maCheck({ details_url: `https://github.com/${MA_REPO}/runs/162086164358` }), typeCheck, other];
  assert.deepEqual(await verifyMaster({ checkRuns: normalized }), MA_VERIFIED);
});

test('CMP-261126-2156 MA-4: 失敗 run の照合（URL・repo・head SHA・結論・check suite・世代・最新試行のジョブ）が合わなければ不合格', async () => {
  const runs = [
    maFailedRun({ id: 1 }),
    maFailedRun({ html_url: maRunUrl(1) }),
    maFailedRun({ repository: { full_name: 'other/repo' } }),
    maFailedRun({ head_sha: 'b'.repeat(40) }),
    maFailedRun({ conclusion: 'success' }),
    maFailedRun({ check_suite_id: 1 }),
    maFailedRun({ created_at: '2026-12-29T03:00:00Z' }),
    maFailedRun({ run_started_at: '2026-12-29T03:00:00Z' }), // マージ後に再実行された
    maFailedRun({ run_started_at: undefined }),
  ];
  for (const failedRun of runs) await assert.rejects(verifyMaster({ failedRun }), /masterApprovedCheckWaivers/, JSON.stringify(failedRun));
  const jobsCases = [
    [maFailedJobs()[1]], // Install のジョブが最新試行に無い
    maFailedJobs().map(job => ({ ...job, conclusion: 'success' })),
    maFailedJobs().map(job => ({ ...job, run_attempt: 2 })),
    maFailedJobs().map(job => job.name === 'Install' ? { ...job, name: 'Lint' } : job),
    null,
  ];
  for (const failedJobs of jobsCases) await assert.rejects(verifyMaster({ failedJobs }), /masterApprovedCheckWaivers/, JSON.stringify(failedJobs));
  // 失敗 run を取得できない（404）なら外さない
  await assert.rejects(verifyMaster({ waivers: [maWaiver({ failedRunId: 999, failedRunUrl: maRunUrl(999) })] }), /404|masterApprovedCheckWaivers/);
});

test('CMP-261126-2156 MA-5: 修正PRと修正コミット（merged・main 向け・merge commit 一致・origin/main の祖先）が合わなければ不合格', async () => {
  const pulls = [
    maFixPull({ number: 1 }),
    maFixPull({ merged_at: null }),
    maFixPull({ merge_commit_sha: 'c'.repeat(40) }),
    maFixPull({ base: { ref: 'develop', repo: { full_name: MA_REPO } } }),
    maFixPull({ base: { ref: 'main', repo: { full_name: 'other/repo' } } }),
    maFixPull({ merged_at: '2026-12-28T22:00:00Z' }), // 失敗 run より前にマージされた修正は、その失敗を直したものではない
  ];
  for (const fixPull of pulls) await assert.rejects(verifyMaster({ fixPull }), /masterApprovedCheckWaivers/, JSON.stringify(fixPull));
  // 実装PR自身は修正PRにできない
  await assert.rejects(verifyMaster({ waivers: [maWaiver({ fixPr: 4957 })] }), /masterApprovedCheckWaivers/);
  // 修正コミットが main の祖先でない（diverged・behind）・比較が失敗したら外さない
  for (const value of [{ status: 'diverged', ahead_by: 3, behind_by: 2 }, { status: 'behind', ahead_by: 0, behind_by: 4 }, { status: 'ahead', ahead_by: 3, behind_by: 1 }, new Error('compare 404')]) {
    await assert.rejects(verifyMaster({ compare: maCompare({ [`${MA_FIX_SHA}...main`]: value }) }), /masterApprovedCheckWaivers|compare 404/, JSON.stringify(value));
  }
  assert.deepEqual(await verifyMaster({ compare: maCompare({ [`${MA_FIX_SHA}...main`]: { status: 'identical', ahead_by: 0, behind_by: 0 } }) }), MA_VERIFIED);
});

test('CMP-261126-2156 MA-6: 修正後の main の run（同じ workflow・main の push・success・修正以降・同名ジョブが success）が合わなければ不合格', async () => {
  const runs = [
    maSuccessRun({ id: 1 }),
    maSuccessRun({ html_url: maRunUrl(1) }),
    maSuccessRun({ repository: { full_name: 'other/repo' } }),
    maSuccessRun({ head_repository: { full_name: 'fork/repo' } }),
    maSuccessRun({ workflow_id: 1 }),
    maSuccessRun({ path: '.github/workflows/other.yml' }),
    maSuccessRun({ head_branch: 'feature/x' }),
    maSuccessRun({ event: 'pull_request' }),
    maSuccessRun({ status: 'in_progress', conclusion: null }),
    maSuccessRun({ conclusion: 'failure' }),
    maSuccessRun({ created_at: '2026-12-29T07:00:00Z' }), // 修正のマージより前に作られた
  ];
  for (const successRun of runs) await assert.rejects(verifyMaster({ successRun }), /masterApprovedCheckWaivers/, JSON.stringify(successRun));
  const jobsCases = [
    [maSuccessJobs()[1]], // Install のジョブが無い
    maSuccessJobs().map(job => job.name === 'Install' ? { ...job, conclusion: 'skipped' } : job),
    [...maSuccessJobs(), { ...maSuccessJobs()[0], id: 163000000009, conclusion: 'failure' }], // 同名のジョブに失敗がある
    maSuccessJobs().map(job => ({ ...job, run_id: 1 })),
  ];
  for (const successJobs of jobsCases) await assert.rejects(verifyMaster({ successJobs }), /masterApprovedCheckWaivers/, JSON.stringify(successJobs));
  // main の run の head が修正コミットを含まない
  await assert.rejects(verifyMaster({ compare: maCompare({ [`${MA_FIX_SHA}...${MA_MAIN_HEAD}`]: { status: 'diverged', ahead_by: 1, behind_by: 1 } }) }), /masterApprovedCheckWaivers/);
});

test('CMP-261126-2156 MA-7: 裁可の日付（JST）が失敗より前・未来なら不合格', async () => {
  await assert.rejects(verifyMaster({ waivers: [maWaiver({ approvedDate: '2026-12-28' })] }), /masterApprovedCheckWaivers/); // 失敗は JST 2026-12-29 08:17
  await assert.rejects(verifyMaster({ waivers: [maWaiver({ approvedDate: '2027-01-01' })] }), /masterApprovedCheckWaivers/);
  assert.deepEqual(await verifyMaster({ waivers: [maWaiver({ approvedDate: '2026-12-29' })] }), [MA_VERIFIED[0]]);
});

test('CMP-261126-2156 MA-8: 外せるのは列挙した check run だけで、ほかの失敗があれば不合格のまま', async () => {
  // Type check を列挙しなければ、その failure が残って拒否される
  const onlyInstall = await verifyMaster({ waivers: [maWaiver()] });
  const checks = summarizeChecks({ checkRuns: maCheckRuns(), statuses: [], mergedAt: MA_MERGED_AT, masterApprovedCheckWaivers: onlyInstall });
  assert.ok(checks.includes('failure'));
  assert.throws(() => validateEvidence(maEvidence([maWaiver()]), 'CMP-260101-0101', maOptions(checks, onlyInstall)), /失敗・未完了check/);
  // 同名でも別の check run の failure は外さない
  const otherFailure = maCheck({ id: 162300000000, name: 'Install', check_suite: { id: 141694989999 }, completed_at: '2026-12-28T23:17:16Z' });
  const mixed = summarizeChecks({ checkRuns: [...maCheckRuns(), otherFailure], statuses: [], mergedAt: MA_MERGED_AT, masterApprovedCheckWaivers: MA_VERIFIED });
  assert.ok(mixed.includes('failure'));
  // commit status の failure も外さない
  const withStatus = summarizeChecks({ checkRuns: maCheckRuns(), statuses: [{ id: 1, context: 'external', state: 'failure', created_at: '2026-12-28T23:00:00Z' }], mergedAt: MA_MERGED_AT, masterApprovedCheckWaivers: MA_VERIFIED });
  assert.ok(withStatus.includes('failure'));
  // failure 以外（cancelled など）は置き換えない
  const cancelled = summarizeChecks({ checkRuns: [maCheck({ conclusion: 'cancelled' }), ...maCheckRuns().slice(1)], statuses: [], mergedAt: MA_MERGED_AT, masterApprovedCheckWaivers: MA_VERIFIED });
  assert.ok(cancelled.includes('cancelled'));
});

test('CMP-261126-2156 MA-9: 申告とゲートの照合結果が一致しなければ、また申告が無ければ waived-master-approved を受け付けない', async () => {
  const verified = await verifyMaster();
  const checks = summarizeChecks({ checkRuns: maCheckRuns(), statuses: [], mergedAt: MA_MERGED_AT, masterApprovedCheckWaivers: verified });
  // 照合結果が無い（ゲートが照合していない）
  assert.throws(() => validateEvidence(maEvidence(), 'CMP-260101-0101', maOptions(checks, undefined)), /masterApprovedCheckWaivers/);
  // 照合結果と申告の check run が違う
  assert.throws(() => validateEvidence(maEvidence([maWaiver()]), 'CMP-260101-0101', maOptions(checks, verified)), /masterApprovedCheckWaivers/);
  // 申告の無い証拠は waived-master-approved を受け付けない
  assert.throws(() => validateEvidence({ ...evidence, implementation: { pr: 4957, sha: MA_HEAD } }, 'CMP-260101-0101', maOptions(checks, verified)), /失敗・未完了check/);
  // 例外を使っても success が別に1つ以上必要
  const onlyWaived = checks.filter(value => value !== 'success');
  assert.throws(() => validateEvidence(maEvidence(), 'CMP-260101-0101', maOptions(onlyWaived, verified)), /失敗・未完了check/);
});

test('CMP-261126-2156 MA-10: ゲートの workflow は申告があるときだけ run・jobs・修正PR・比較を API で取得し、照合結果を要約と検証へ渡す', () => {
  const workflow = readFileSync(new URL('../.github/workflows/task-list-pr-gate.yml', import.meta.url), 'utf8');
  assert.match(workflow, /const declaredMasterApprovedWaivers = evidenceObjects\.find\(other => other\.implementation\?\.pr === prNumber && other\.implementation\?\.masterApprovedCheckWaivers !== undefined\)/);
  assert.match(workflow, /masterApprovedCheckWaivers = await trustedValidator\.verifyMasterApprovedCheckWaivers\(\{/);
  assert.match(workflow, /github\.rest\.repos\.compareCommitsWithBasehead\(\{ owner, repo, basehead: `\$\{base\}\.\.\.\$\{head\}` \}\)/);
  assert.match(workflow, /getPull: async pull_number => \(await github\.rest\.pulls\.get\(\{ owner, repo, pull_number \}\)\)\.data/);
  assert.match(workflow, /trustedValidator\.summarizeImplementationChecks\(\{ checkRuns, statuses, mergedAt: implementationPr\.merged_at, waivedFailures, supersededTaskListGateChecks, waivedTaskListGateFailure, masterApprovedCheckWaivers \}\)/);
  assert.match(workflow, /\n {20}masterApprovedCheckWaivers,\n/);
});

test('CMP-261126-2156 MA-11: 正本に使ってよい場面と書き方を記載している', () => {
  const doc = readFileSync(new URL('../docs/development/completion-evidence.md', import.meta.url), 'utf8');
  assert.match(doc, /### マスター裁可の例外（`masterApprovedCheckWaivers`/);
  for (const key of ['checkRunId', 'failedRunId', 'failedRunUrl', 'fixPr', 'fixCommitSha', 'mainSuccessRunId', 'approvedDate', 'approvalQuote', 'waived-master-approved']) {
    assert.ok(doc.includes(`\`${key}\``), key);
  }
});

test('CMP-261126-2156 MA-12: 修正後の main の run が実装PRの merge commit を含まない、または修正PRのマージが実装PRのマージより前なら不合格（検分1）', async () => {
  // 再現: 修正PRが失敗 run より後・実装PRのマージより前に入り、その直後の main の run（実装PRを含まない）が success
  const early = {
    fixPull: maFixPull({ merged_at: '2026-12-29T00:00:00Z' }),
    successRun: maSuccessRun({ created_at: '2026-12-29T01:00:00Z', run_started_at: '2026-12-29T01:00:00Z' }),
  };
  await assert.rejects(verifyMaster(early), /masterApprovedCheckWaivers/);
  // 修正PRのマージが実装PRのマージより前なら、success run が実装を含んでいても不合格
  await assert.rejects(verifyMaster({ fixPull: maFixPull({ merged_at: '2026-12-29T02:00:00Z' }) }), /masterApprovedCheckWaivers/);
  // success run の head が実装PRの merge commit を含まない
  await assert.rejects(verifyMaster({ compare: maCompare({ [`${MA_IMPL_MERGE}...${MA_MAIN_HEAD}`]: { status: 'diverged', ahead_by: 3, behind_by: 2 } }) }), /masterApprovedCheckWaivers/);
  // 実装PRの merge commit が渡されない・不正なら照合しない
  for (const implementationMergeSha of [null, '', 'de7dac4de', MA_IMPL_MERGE.toUpperCase().replace(/./, 'G')]) {
    await assert.rejects(verifyMaster({ implementationMergeSha }), /masterApprovedCheckWaivers/, String(implementationMergeSha));
  }
});

test('CMP-261126-2156 MA-13: 修正前の main（実装を含み修正を含まない push run）で同名のジョブが failure だったことを照合する（検分2）', async () => {
  const runs = [
    maMainFailedRun({ id: 1 }),
    maMainFailedRun({ html_url: maRunUrl(1) }),
    maMainFailedRun({ repository: { full_name: 'other/repo' } }),
    maMainFailedRun({ head_repository: { full_name: 'fork/repo' } }),
    maMainFailedRun({ workflow_id: 1 }),
    maMainFailedRun({ path: '.github/workflows/other.yml' }),
    maMainFailedRun({ head_branch: 'feature/x' }),
    maMainFailedRun({ event: 'pull_request' }),
    maMainFailedRun({ status: 'in_progress', conclusion: null }),
    maMainFailedRun({ conclusion: 'success' }),
  ];
  for (const mainFailedRun of runs) await assert.rejects(verifyMaster({ mainFailedRun }), /masterApprovedCheckWaivers/, JSON.stringify(mainFailedRun));
  const jobsCases = [
    [maMainFailedJobs()[1]], // Install のジョブが無い
    maMainFailedJobs().map(job => job.name === 'Install' ? { ...job, conclusion: 'success' } : job),
    maMainFailedJobs().map(job => ({ ...job, run_id: 1 })),
    maMainFailedJobs().map(job => ({ ...job, run_attempt: 2 })),
    null,
  ];
  for (const mainFailedJobs of jobsCases) await assert.rejects(verifyMaster({ mainFailedJobs }), /masterApprovedCheckWaivers/, JSON.stringify(mainFailedJobs));
  // head が実装PRの merge commit を含まない（実装より前の main の故障）
  await assert.rejects(verifyMaster({ compare: maCompare({ [`${MA_IMPL_MERGE}...${MA_MAIN_FAILED_HEAD}`]: { status: 'behind', ahead_by: 0, behind_by: 5 } }) }), /masterApprovedCheckWaivers/);
  // head が修正コミットをすでに含む（修正後も落ちていた別の故障）
  await assert.rejects(verifyMaster({ compare: maCompare({ [`${MA_FIX_SHA}...${MA_MAIN_FAILED_HEAD}`]: { status: 'ahead', ahead_by: 2, behind_by: 0 } }) }), /masterApprovedCheckWaivers/);
  await assert.rejects(verifyMaster({ compare: maCompare({ [`${MA_FIX_SHA}...${MA_MAIN_FAILED_HEAD}`]: { status: 'identical', ahead_by: 0, behind_by: 0 } }) }), /masterApprovedCheckWaivers/);
  // 比較が失敗したら外さない
  await assert.rejects(verifyMaster({ compare: maCompare({ [`${MA_FIX_SHA}...${MA_MAIN_FAILED_HEAD}`]: new Error('compare 404') }) }), /compare 404/);
  // 取得できない run は外さない
  await assert.rejects(verifyMaster({ waivers: [maWaiver({ mainFailedRunId: 999 })] }), /404|masterApprovedCheckWaivers/);
});

test('CMP-261126-2156 MA-14: コミット比較は base...head の順で、期待する組だけを問う（取り違えの検出）', async () => {
  const calls = [];
  await verifyMaster({ waivers: [maWaiver()], compareCalls: calls });
  assert.deepEqual([...new Set(calls)].sort(), [
    `${MA_FIX_SHA}...main`,
    `${MA_FIX_SHA}...${MA_MAIN_FAILED_HEAD}`,
    `${MA_FIX_SHA}...${MA_MAIN_HEAD}`,
    `${MA_IMPL_MERGE}...${MA_MAIN_FAILED_HEAD}`,
    `${MA_IMPL_MERGE}...${MA_MAIN_HEAD}`,
  ].sort());
  // 逆順（head...base）で問い合わせたのと同じ結果（ahead と behind が入れ替わる）なら不合格になる
  await assert.rejects(verifyMaster({ compare: (base, head) => {
    const r = maCompare()(base, head);
    return r.status === 'ahead' ? { status: 'behind', ahead_by: 0, behind_by: r.ahead_by } : r.status === 'behind' ? { status: 'ahead', ahead_by: r.behind_by, behind_by: 0 } : r;
  } }), /masterApprovedCheckWaivers/);
  // workflow の compareCommits は、受け取った (base, head) を basehead `${base}...${head}` の順で API に渡す
  const workflow = readFileSync(new URL('../.github/workflows/task-list-pr-gate.yml', import.meta.url), 'utf8');
  const line = workflow.split('\n').find(text => text.trim().startsWith('compareCommits: async (base, head) =>'));
  assert.ok(line, 'workflow に compareCommits の配線がありません');
  const source = line.trim().replace(/^compareCommits:\s*/, '').replace(/,$/, '');
  const seen = [];
  const github = { rest: { repos: { compareCommitsWithBasehead: async args => { seen.push(args); return { data: { status: 'ahead', behind_by: 0 } }; } } } };
  const compareCommits = new Function('github', 'owner', 'repo', `return ${source};`)(github, 'o', 'r');
  await compareCommits('BASE', 'HEAD');
  assert.deepEqual(seen, [{ owner: 'o', repo: 'r', basehead: 'BASE...HEAD' }]);
  // workflow は実装PRの merge commit を validator に渡す
  assert.match(workflow, /implementationMergeSha: implementationPr\.merge_commit_sha/);
  const cli = readFileSync(new URL('./implementation-evidence.mjs', import.meta.url), 'utf8');
  assert.match(cli, /implementationMergeSha: pull\.merge_commit_sha/);
  assert.match(cli, /compareCommits: \(baseRef, headRef\) => get\(`\/compare\/\$\{baseRef\}\.\.\.\$\{headRef\}`\)/);
});

test('CMP-261126-2156 MA-15: 正本の照合に、実装の merge commit を含むこと・修正前の main の故障を書いている', () => {
  const doc = readFileSync(new URL('../docs/development/completion-evidence.md', import.meta.url), 'utf8');
  assert.ok(doc.includes('`mainFailedRunId`'));
  assert.ok(doc.includes('`implementationMergeSha`'));
  assert.ok(doc.includes('"mainFailedRunId": 52436315785'));
});

test('CMP-261126-2156 MA-16: コミット比較の応答が壊れた形・矛盾した形なら、含む・含まないのどちらにもみなさず不合格（再検分）', async () => {
  const broken = [null, undefined, {}, { status: 'ahead' }, { status: 'ahead', ahead_by: 2, behind_by: 1 }, { status: 'identical', ahead_by: 0, behind_by: 3 },
    { status: 'behind' }, { status: 'behind', ahead_by: 0, behind_by: 0 }, { status: 'diverged', ahead_by: 1, behind_by: 0 }, { status: 'unknown', behind_by: 2 }, { status: 'behind', behind_by: '2' }];
  // 否定側（修正前の main の head が fixCommitSha を含まない）: behind か diverged の正しい形だけを「含まない」とみなす
  for (const value of broken) {
    await assert.rejects(verifyMaster({ compare: maCompare({ [`${MA_FIX_SHA}...${MA_MAIN_FAILED_HEAD}`]: value }) }), /比較の応答が不正/, JSON.stringify(value));
  }
  assert.deepEqual(await verifyMaster({ compare: maCompare({ [`${MA_FIX_SHA}...${MA_MAIN_FAILED_HEAD}`]: { status: 'diverged', ahead_by: 3, behind_by: 2 } }) }), MA_VERIFIED);
  // 肯定側（含む）も、想定外の形は不合格の理由を「比較の応答が不正」として throw する
  for (const key of [`${MA_FIX_SHA}...main`, `${MA_IMPL_MERGE}...${MA_MAIN_FAILED_HEAD}`, `${MA_FIX_SHA}...${MA_MAIN_HEAD}`, `${MA_IMPL_MERGE}...${MA_MAIN_HEAD}`]) {
    for (const value of broken) {
      await assert.rejects(verifyMaster({ compare: maCompare({ [key]: value }) }), /比較の応答が不正/, `${key} ${JSON.stringify(value)}`);
    }
  }
});

test('CMP-261126-2156 MA-17: 正本に比較の応答の扱いを書いている', () => {
  const doc = readFileSync(new URL('../docs/development/completion-evidence.md', import.meta.url), 'utf8');
  assert.ok(doc.includes('比較の応答が想定外の形'));
});
