import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('../', import.meta.url));
const branch = 'gh-readonly-queue/main/pr-123-' + 'a'.repeat(40);
const other = branch.replace('123', '124');

test('一時ブランチ削除でのみ追加起動し、通常の掃除や別の削除の待機を置き換えない', () => {
  const workflow = readFileSync(join(root, '.github/workflows/merge-queue-sweep.yml'), 'utf8');
  assert.match(workflow, /^  delete:$/m);
  assert.match(workflow, /github\.event\.ref_type == 'branch'\s*&& startsWith\(github\.event\.ref, 'gh-readonly-queue\/main\/pr-'\)/);
  assert.match(workflow, /github\.event_name == 'delete' && format\('merge-queue-sweep-\{0\}', github\.event\.ref\) \|\| 'merge-queue-sweep'/);
  assert.match(workflow, /DELETED_BRANCH: \$\{\{ github\.event\.ref \}\}/);
  assert.match(workflow, /github\.event\.workflow_run\.event == 'merge_group'/);
  assert.match(workflow, /github\.event_name == 'workflow_run'\s*&& github\.event\.action == 'completed'/);
});

// 実 API は呼ばない。状態遷移で同じ run が2度列挙され、他の枝も混ざる応答を再現する。
function sweep(t, env = {}) {
  const dir = mkdtempSync(join(tmpdir(), 'queue-sweep-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  writeFileSync(join(dir, 'gh'), [
    '#!/bin/bash',
    'echo "$*" >> "$CALLS"',
    'case "$*" in',
    '  *"actions/runs?event=merge_group&status=queued"*)',
    '    printf "1\\tBackend\\t$BRANCH\\tgroup1\\n2\\tBackend\\t$OTHER\\tgroup2\\n" ;;',
    '  *"actions/runs?event=merge_group&status=in_progress"*)',
    '    printf "1\\tBackend\\t$BRANCH\\tgroup1\\n3\\tDrift\\t$BRANCH\\tgroup1\\n" ;;',
    '  *"/git/ref/heads/"*)',
    '    if [[ $HTTP != 200 ]]; then echo "gh: error (HTTP $HTTP)" >&2; exit 1; fi ;;',
    '  *"POST "*"actions/runs/"*"/cancel") ;;',
    '  *) exit 1 ;;',
    'esac',
  ].join('\n'), { mode: 0o755 });
  const calls = join(dir, 'calls');
  writeFileSync(calls, '');
  const result = spawnSync('bash', ['.github/scripts/merge-queue-sweep.sh'], {
    cwd: root, encoding: 'utf8',
    env: { PATH: dir + ':/usr/bin:/bin', CALLS: calls, HTTP: '404', REPO: 'test/repo', BRANCH: branch, OTHER: other,
      GITHUB_EVENT_NAME: 'delete', DELETED_BRANCH: branch, ...env },
  });
  assert.equal(result.status, 0, result.stderr);
  const log = readFileSync(calls, 'utf8');
  return { log, output: result.stdout, stopped: [...log.matchAll(/POST .*runs\/(\d+)\/cancel/g)].map(m => m[1]) };
}

test('削除された枝だけを照合し、消失を確認した run を一度ずつ止める', t => {
  const { log, stopped } = sweep(t);
  assert.deepEqual(stopped, ['1', '3']);
  assert.equal(log.split('&branch=' + branch).length - 1, 2);
  assert.equal(log.split('/git/ref/heads/').length - 1, 1);
  assert.ok(!log.includes(other));
});

test('再作成済み・API障害時は止めず、対象外や不正な削除イベントでは API を呼ばない', t => {
  for (const HTTP of ['200', '403', '429', '500']) assert.deepEqual(sweep(t, { HTTP }).stopped, []);
  for (const ref of ['', 'main', branch + '&event=pull_request', branch.replace('/main/', '/dev/')]) {
    assert.equal(sweep(t, { DELETED_BRANCH: ref }).log, '');
  }
});

test('従来の全体掃除、dry-run、同じ SHA の必須検査失敗による打ち切りを維持する', t => {
  const scheduled = { GITHUB_EVENT_NAME: 'schedule', DELETED_BRANCH: '' };
  assert.deepEqual(sweep(t, scheduled).stopped, ['1', '2', '3']);
  const dry = sweep(t, { ...scheduled, GITHUB_EVENT_NAME: 'workflow_dispatch', DRY_RUN: 'true' });
  assert.deepEqual(dry.stopped, []);
  assert.match(dry.output, /cancel 3 件/);
  assert.deepEqual(sweep(t, { GITHUB_EVENT_NAME: 'workflow_run', FAILED_HEAD_SHA: 'group1', HTTP: '200' }).stopped, ['1', '3']);
});
