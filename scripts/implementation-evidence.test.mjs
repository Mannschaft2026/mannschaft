import { test } from 'node:test';
import assert from 'node:assert/strict';
import { inspectImplementation } from './implementation-evidence.mjs';

const sha = 'a'.repeat(40);
const repo = 'org/repo';
function fixture() {
  const data = {
    '/pulls/12': {
      number: 12,
      merged_at: '2026-01-02T00:00:00Z',
      head: { sha, ref: 'branch' },
      base: { repo: { full_name: repo } },
      changed_files: 1,
    },
    [`/commits/${sha}/check-runs?filter=all&per_page=100`]: {
      check_runs: [
        {
          id: 1,
          name: 'CI',
          started_at: '2026-01-01T00:00:00Z',
          completed_at: '2026-01-01T01:00:00Z',
          conclusion: 'success',
        },
      ],
    },
    [`/commits/${sha}/statuses?per_page=100`]: [],
    '/pulls/12/files?per_page=100': [{ filename: 'scripts/x.mjs' }],
    [`/actions/runs?head_sha=${sha}&per_page=100`]: [
      {
        id: 42,
        name: 'CI',
        head_sha: sha,
        status: 'completed',
        conclusion: 'success',
        repository: { full_name: repo },
        html_url: 'https://github.com/org/repo/actions/runs/42',
      },
    ],
    '/actions/runs/42': { id: 42, head_sha: sha, conclusion: 'success', repository: { full_name: repo } },
  };
  return {
    data,
    get: async (path) => {
      if (!(path in data)) throw new Error(`missing ${path}`);
      return data[path];
    },
  };
}
const evidence = () => ({
  schemaVersion: 1,
  cmpId: 'CMP-261229-1255',
  scope: 'tooling',
  implementation: { pr: 12, sha },
  acceptanceCriteria: [{ id: 'AC1', description: '確認', tests: [{ name: 'test', evidence: 'docs/test.md' }] }],
  ci: [{ runId: 42 }],
  stages: {
    review: { status: 'passed', evidence: 'docs/test.md' },
    real: { status: 'not-applicable', scope: 'tooling', reason: '対象外' },
    exploratory: { status: 'not-applicable', scope: 'tooling', reason: '対象外' },
  },
  regressions: [],
});
const inspect = (f, extra = {}) =>
  inspectImplementation({
    pr: 12,
    cmpId: 'CMP-261229-1255',
    get: f.get,
    repository: repo,
    fileExists: () => true,
    ...extra,
  });

test('マージ時の検査とscope、候補を取得し証拠を照合する', async () => {
  const result = await inspect(fixture(), { evidence: evidence() });
  assert.equal(result.scope, 'tooling');
  assert.deepEqual(result.checks, ['success']);
  assert.equal(result.ciCandidates[0].runId, 42);
  assert.equal(result.evidenceValidated, true);
});
test('未マージ、欠測、PR不一致と証拠のSHA不一致は失敗する', async () => {
  let f = fixture();
  f.data['/pulls/12'].merged_at = null;
  await assert.rejects(inspect(f));
  f = fixture();
  f.data['/pulls/12'].changed_files = 2;
  await assert.rejects(inspect(f));
  f = fixture();
  f.data['/pulls/12'].number = 13;
  await assert.rejects(inspect(f));
  f = fixture();
  const e = evidence();
  e.implementation.sha = 'b'.repeat(40);
  await assert.rejects(inspect(f, { evidence: e }));
});
test('失敗チェック、取得失敗、runの不一致は失敗する', async () => {
  let f = fixture();
  f.data[`/commits/${sha}/check-runs?filter=all&per_page=100`].check_runs[0].conclusion = 'failure';
  await assert.rejects(inspect(f));
  f = fixture();
  delete f.data['/pulls/12/files?per_page=100'];
  await assert.rejects(inspect(f));
  f = fixture();
  f.data['/actions/runs/42'].head_sha = 'b'.repeat(40);
  await assert.rejects(inspect(f, { evidence: evidence() }));
});
test('宣言された例外は公式の形式検証とAPI照合を通す', async () => {
  const f = fixture();
  const e = evidence();
  e.implementation.baseFailureWaivers = [
    { check: 'CI', failedRunId: 99, baseEvidenceRunIds: [100], fixPr: 7, reason: '基盤障害' },
  ];
  await assert.rejects(inspect(f, { evidence: e }), /missing \/actions\/runs\/99/);
  e.implementation.baseFailureWaivers = [];
  await assert.rejects(inspect(f, { evidence: e }), /baseFailureWaivers/);
});
test('成功CI候補や証拠ファイルが欠けた場合は失敗する', async () => {
  const f = fixture();
  f.data[`/actions/runs?head_sha=${sha}&per_page=100`] = [];
  await assert.rejects(inspect(f), /成功CI run/);
  await assert.rejects(inspect(fixture(), { evidence: evidence(), fileExists: () => false }), /証拠ファイル/);
});

test('時刻が欠落した失敗チェックや status を成功に隠さない', async () => {
  for (const check of [
    { id: 2, name: 'failed', conclusion: 'failure', completed_at: null },
    { id: 2, name: 'failed', conclusion: 'failure', started_at: '2026-01-01T00:00:00Z' },
  ]) {
    const f = fixture();
    f.data[`/commits/${sha}/check-runs?filter=all&per_page=100`].check_runs.push(check);
    await assert.rejects(inspect(f));
  }
  const f = fixture();
  f.data[`/commits/${sha}/statuses?per_page=100`].push({ id: 2, context: 'failed', state: 'failure' });
  await assert.rejects(inspect(f));
});

test('不正なファイル名や rename 元の欠落を拒否する', async () => {
  for (const file of [
    {},
    { filename: '' },
    { filename: 'scripts/x.mjs', status: 'renamed' },
    { filename: 'scripts/x.mjs', status: 'renamed', previous_filename: '' },
  ]) {
    const f = fixture();
    f.data['/pulls/12/files?per_page=100'] = [file];
    await assert.rejects(inspect(f));
  }
});

test('一覧中の不正な要素を検証し、別の成功結果で隠さない', async () => {
  for (const [path, bad] of [
    [`/commits/${sha}/check-runs?filter=all&per_page=100`, null],
    [`/commits/${sha}/statuses?per_page=100`, null],
    ['/pulls/12/files?per_page=100', null],
  ]) {
    const f = fixture();
    const list = f.data[path].check_runs ?? f.data[path];
    list.push(bad);
    if (path.includes('/files?')) f.data['/pulls/12'].changed_files++;
    await assert.rejects(inspect(f));
  }
});

test('変更ファイルの重複を拒否する', async () => {
  const f = fixture();
  f.data['/pulls/12'].changed_files = 2;
  f.data['/pulls/12/files?per_page=100'].push({ filename: 'scripts/x.mjs' });
  await assert.rejects(inspect(f), /重複/);
});

test('本文のCMP-ID数の免責は公式runとannotationまで照合する', async () => {
  const f = fixture();
  const e = evidence();
  e.implementation.taskListGateBodyWaiver = { reason: '本文にIDが重複', checkRunId: 22 };
  const prefix = `https://github.com/${repo}/actions/runs/99`;
  const reason = 'Code PR must contain exactly one CMP-ID in its title or body; found 2.';
  const app = { id: 123, slug: 'github-actions' };
  f.data[`/commits/${sha}/check-runs?filter=all&per_page=100`].check_runs.push(
    {
      id: 21,
      name: 'Task-List PR Gate',
      status: 'completed',
      conclusion: 'success',
      head_sha: sha,
      app,
      started_at: '2026-01-01T00:00:00Z',
      completed_at: '2026-01-01T00:01:00Z',
      output: { summary: 'PR #12 の台帳登録・完了証拠の検査に合格した。' },
    },
    {
      id: 22,
      name: 'Task-List PR Gate',
      status: 'completed',
      conclusion: 'failure',
      head_sha: sha,
      app,
      started_at: '2026-01-01T01:00:00Z',
      completed_at: '2026-01-01T01:01:00Z',
      details_url: prefix,
      output: { summary: `PR #12 の検査に失敗した。\n\n${reason}\n\n詳細: ${prefix}` },
    },
  );
  f.data['/actions/runs/99'] = {
    id: 99,
    html_url: prefix,
    repository: { full_name: repo },
    head_repository: { full_name: repo },
    path: '.github/workflows/task-list-pr-gate.yml',
    head_branch: 'main',
    event: 'workflow_run',
    head_sha: sha,
    status: 'completed',
    conclusion: 'failure',
    run_attempt: 1,
    run_started_at: '2026-01-01T00:59:00Z',
    updated_at: '2026-01-01T01:02:00Z',
  };
  f.data['/actions/runs/99/jobs?filter=latest&per_page=100'] = [
    {
      id: 77,
      run_id: 99,
      run_attempt: 1,
      head_sha: sha,
      name: 'Task-List PR Gate (evaluate)',
      conclusion: 'failure',
      steps: [
        {
          name: 'Start check run',
          conclusion: 'success',
          started_at: '2026-01-01T01:00:00Z',
          completed_at: '2026-01-01T01:00:00Z',
        },
        { name: 'Validate registration and completion evidence', conclusion: 'failure' },
        {
          name: 'Report check run',
          conclusion: 'success',
          started_at: '2026-01-01T01:01:00Z',
          completed_at: '2026-01-01T01:01:00Z',
        },
      ],
    },
  ];
  f.data['/check-runs/77/annotations?per_page=100'] = [{ annotation_level: 'failure', message: reason }];
  const result = await inspect(f, { evidence: e });
  assert.equal(result.evidenceValidated, true);
  f.data['/check-runs/77/annotations?per_page=100'][0].message = '別の失敗';
  await assert.rejects(inspect(f, { evidence: e }), /annotation/);
  await assert.rejects(inspect(f), /チェック/);
});

test('マージ以前の終了時刻で判定できるチェックは開始時刻がなくても照合する', async () => {
  const f = fixture();
  const [check] = f.data[`/commits/${sha}/check-runs?filter=all&per_page=100`].check_runs;
  check.started_at = null;
  assert.deepEqual((await inspect(f)).checks, ['success']);
  check.completed_at = '2026-01-03T00:00:00Z';
  await assert.rejects(inspect(f), /開始時刻/);
});

test('マスター裁可の例外は失敗run・修正PR・比較・mainのsuccess runまで照合してから外す（CMP-261126-2156）', async () => {
  const f = fixture();
  const e = evidence();
  const fixSha = 'f'.repeat(40);
  const mainSha = 'e'.repeat(40);
  e.implementation.masterApprovedCheckWaivers = [
    {
      check: 'Install',
      checkRunId: 31,
      failedRunId: 50,
      failedRunUrl: `https://github.com/${repo}/actions/runs/50`,
      reason: 'PR 自身の変更で main 側のテストが落ちた',
      fixPr: 13,
      fixCommitSha: fixSha,
      mainFailedRunId: 52,
      mainSuccessRunId: 51,
      approvedDate: '2026-01-02',
      approvalQuote: '例外でよい',
    },
  ];
  f.data[`/commits/${sha}/check-runs?filter=all&per_page=100`].check_runs.push({
    id: 31,
    name: 'Install',
    status: 'completed',
    conclusion: 'failure',
    head_sha: sha,
    app: { id: 15368, slug: 'github-actions' },
    check_suite: { id: 700 },
    started_at: '2026-01-01T00:00:00Z',
    completed_at: '2026-01-01T00:10:00Z',
    details_url: `https://github.com/${repo}/actions/runs/50/job/31`,
  });
  const run = (id, extra) => ({
    id,
    html_url: `https://github.com/${repo}/actions/runs/${id}`,
    repository: { full_name: repo },
    head_repository: { full_name: repo },
    workflow_id: 9,
    path: '.github/workflows/frontend-ci.yml',
    status: 'completed',
    run_attempt: 1,
    ...extra,
  });
  f.data['/actions/runs/50'] = run(50, {
    head_sha: sha,
    head_branch: 'branch',
    event: 'pull_request',
    conclusion: 'failure',
    check_suite_id: 700,
    created_at: '2026-01-01T00:00:00Z',
    run_started_at: '2026-01-01T00:00:00Z',
  });
  f.data['/actions/runs/50/jobs?filter=latest&per_page=100'] = [
    { id: 31, run_id: 50, run_attempt: 1, head_sha: sha, name: 'Install', conclusion: 'failure' },
  ];
  f.data['/actions/runs/51'] = run(51, {
    head_sha: mainSha,
    head_branch: 'main',
    event: 'push',
    conclusion: 'success',
    created_at: '2026-01-02T01:00:00Z',
  });
  f.data['/actions/runs/51/jobs?filter=latest&per_page=100'] = [
    { id: 32, run_id: 51, run_attempt: 1, head_sha: mainSha, name: 'Install', conclusion: 'success' },
  ];
  const implMerge = 'd'.repeat(40);
  const brokenSha = 'c'.repeat(40);
  f.data['/pulls/12'].merge_commit_sha = implMerge;
  f.data['/actions/runs/52'] = run(52, {
    head_sha: brokenSha,
    head_branch: 'main',
    event: 'push',
    conclusion: 'failure',
    created_at: '2026-01-02T00:01:00Z',
  });
  f.data['/actions/runs/52/jobs?filter=latest&per_page=100'] = [
    { id: 33, run_id: 52, run_attempt: 1, head_sha: brokenSha, name: 'Install', conclusion: 'failure' },
  ];
  f.data[`/compare/${implMerge}...${brokenSha}`] = { status: 'ahead', ahead_by: 1, behind_by: 0 };
  f.data[`/compare/${fixSha}...${brokenSha}`] = { status: 'behind', ahead_by: 0, behind_by: 1 };
  f.data[`/compare/${implMerge}...${mainSha}`] = { status: 'ahead', ahead_by: 3, behind_by: 0 };
  f.data['/pulls/13'] = {
    number: 13,
    merged_at: '2026-01-02T00:30:00Z',
    merge_commit_sha: fixSha,
    base: { ref: 'main', repo: { full_name: repo } },
  };
  f.data[`/compare/${fixSha}...main`] = { status: 'ahead', ahead_by: 2, behind_by: 0 };
  f.data[`/compare/${fixSha}...${mainSha}`] = { status: 'ahead', ahead_by: 1, behind_by: 0 };
  const result = await inspect(f, { evidence: e });
  assert.equal(result.evidenceValidated, true);
  assert.ok(result.checks.includes('waived-master-approved'));
  // 申告が無ければ外さない
  await assert.rejects(inspect(f), /チェック/);
  // 修正コミットが main の祖先でなければ外さない
  f.data[`/compare/${fixSha}...main`] = { status: 'diverged', ahead_by: 2, behind_by: 1 };
  await assert.rejects(inspect(f, { evidence: e }), /masterApprovedCheckWaivers/);
});
