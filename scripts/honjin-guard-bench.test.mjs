import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import test from 'node:test';
import { parseArgs, percentile, summarize, hookCommand, payloadFor } from './honjin-guard-bench.mjs';

const execFileAsync = promisify(execFile);
const script = fileURLToPath(new URL('./honjin-guard-bench.mjs', import.meta.url));
const repo = resolve(fileURLToPath(new URL('..', import.meta.url)));

test('AC-5: 試行数・p95・最大・閾値超過件数を集計する', () => {
  const samples = [100, 200, 300, 400, 16000].map((ms, i) => ({ ms, ok: i !== 1 }));
  const s = summarize(samples, 15000);
  assert.deepEqual(s, { trials: 5, p50Ms: 300, p95Ms: 16000, maxMs: 16000, overThreshold: 1, thresholdMs: 15000, failures: 1 });
  assert.equal(percentile([5, 1, 3], 50), 3);
  assert.equal(percentile([], 95), null);
  assert.equal(percentile(Array.from({ length: 20 }, (_, i) => i + 1), 95), 19);
});

test('AC-5: 引数の検証と、計測対象の起動方法・ペイロード', () => {
  assert.deepEqual(parseArgs(['--impl', 'both', '--case', 'non-git', '--trials', '3', '--json']).impl, 'both');
  assert.throws(() => parseArgs(['--impl', 'cmd']));
  assert.throws(() => parseArgs(['--trials', '0']));
  assert.throws(() => parseArgs(['--shell', 'zsh']));
  assert.equal(hookCommand('node', repo).command, process.execPath);
  assert.match(hookCommand('ps1', repo).args.join(' '), /block-honjin-git\.ps1$/);
  assert.equal(payloadFor('non-git', repo).tool_name, 'PowerShell');
  assert.match(payloadFor('rev-parse', repo).tool_input.command, /^git commit/);
});

test('AC-5: node 版を実際に起動して JSON の計測結果を出す', async () => {
  const { stdout } = await execFileAsync(process.execPath, [script, '--impl', 'node', '--trials', '2', '--repo', repo, '--json'], { cwd: repo });
  const report = JSON.parse(stdout);
  assert.equal(report.results.length, 2);
  for (const r of report.results) {
    assert.equal(r.trials, 2);
    assert.equal(r.failures, 0);
    assert.equal(typeof r.p95Ms, 'number');
    assert.equal(typeof r.overThreshold, 'number');
  }
  assert.deepEqual(report.results.find((r) => r.case === 'non-git').decisions, ['allow']);
});
