#!/usr/bin/env node
/**
 * 本陣 git ガード（PreToolUse フック）の起動時間を計測する（CMP-261202-0404 AC-5）。
 *
 * 実際のフックと同じく PreToolUse の JSON を標準入力で渡して起動し、1回ごとの所要時間から
 * 試行数・p50・p95・最大・閾値（既定 15 秒＝登録の timeout）超過件数・異常終了件数を出す。
 * 判定するだけでコマンドは実行しないため、本陣を対象にしても何も変わらない。
 *
 * 使い方:
 *   node scripts/honjin-guard-bench.mjs [--impl node|ps1|both] [--case non-git|rev-parse|both]
 *                                       [--trials 30] [--threshold-ms 15000] [--repo <dir>]
 *                                       [--shell bash] [--json]
 *   --case non-git   : PowerShell ツールの非 git 呼び出し（PowerShell matcher は if なしで毎回起動する）
 *   --case rev-parse : 変更系 git（git commit）。対象判定に git rev-parse が走る
 *   --shell bash     : 登録の command と同じく bash -c 経由で起動する（Git Bash の起動時間も含めて測る）
 *
 * 登録経由（Claude Code が実際に起動する経路）の合否は、切替後に殿が実機で測る。この道具は
 * 同じ負荷条件で node 版と ps1 版を並べて比べるためのもの。
 */
import { spawn, spawnSync } from 'node:child_process';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export function parseArgs(argv) {
  const options = { impl: 'node', kase: 'both', trials: 30, thresholdMs: 15000, repo: null, shell: null, json: false };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    const value = () => { if (argv[i + 1] === undefined) throw new Error(arg + ' には値が必要です'); return argv[++i]; };
    if (arg === '--impl') options.impl = value();
    else if (arg === '--case') options.kase = value();
    else if (arg === '--trials') options.trials = Number(value());
    else if (arg === '--threshold-ms') options.thresholdMs = Number(value());
    else if (arg === '--repo') options.repo = resolve(value());
    else if (arg === '--shell') options.shell = value();
    else if (arg === '--json') options.json = true;
    else throw new Error('未対応の引数: ' + arg);
  }
  if (!['node', 'ps1', 'both'].includes(options.impl)) throw new Error('--impl は node / ps1 / both');
  if (!['non-git', 'rev-parse', 'both'].includes(options.kase)) throw new Error('--case は non-git / rev-parse / both');
  if (!Number.isInteger(options.trials) || options.trials < 1) throw new Error('--trials は 1 以上の整数');
  if (!Number.isFinite(options.thresholdMs) || options.thresholdMs <= 0) throw new Error('--threshold-ms は正の数');
  if (options.shell !== null && options.shell !== 'bash') throw new Error('--shell は bash のみ対応');
  return options;
}

/** 最近傍順位法の百分位数（p は 0〜100）。 */
export function percentile(values, p) {
  if (values.length === 0) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const rank = Math.max(1, Math.ceil((p / 100) * sorted.length));
  return sorted[rank - 1];
}

export function summarize(samples, thresholdMs) {
  const durations = samples.map((s) => s.ms);
  return {
    trials: samples.length,
    p50Ms: percentile(durations, 50),
    p95Ms: percentile(durations, 95),
    maxMs: durations.length ? Math.max(...durations) : null,
    overThreshold: durations.filter((ms) => ms > thresholdMs).length,
    thresholdMs,
    failures: samples.filter((s) => !s.ok).length,
  };
}

export function hookCommand(impl, repo) {
  const mjs = resolve(repo, '.claude', 'hooks', 'block-honjin-git.mjs');
  const ps1 = resolve(repo, '.claude', 'hooks', 'block-honjin-git.ps1');
  return impl === 'node'
    ? { command: process.execPath, args: [mjs], line: 'node "' + mjs.replace(/\\/g, '/') + '"' }
    : { command: 'powershell', args: ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', ps1], line: 'powershell -NoProfile -ExecutionPolicy Bypass -File "' + ps1.replace(/\\/g, '/') + '"' };
}

export function payloadFor(kase, repo) {
  return kase === 'non-git'
    ? { cwd: repo, tool_name: 'PowerShell', tool_input: { command: 'Get-ChildItem -Force' } }
    : { cwd: repo, tool_name: 'Bash', tool_input: { command: 'git commit -m bench' } };
}

function runOnce({ command, args, line }, payload, shell, cwd) {
  return new Promise((resolvePromise) => {
    const started = process.hrtime.bigint();
    const child = shell === 'bash'
      ? spawn('bash', ['-c', line], { cwd, windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] })
      : spawn(command, args, { cwd, windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] });
    let stdout = '';
    child.stdout.on('data', (d) => { stdout += d; });
    child.stderr.resume();
    const finish = (ok, decision) => resolvePromise({ ms: Number(process.hrtime.bigint() - started) / 1e6, ok, decision });
    child.on('error', () => finish(false, null));
    child.on('close', (code) => finish(code === 0, /"deny"/.test(stdout) ? 'deny' : 'allow'));
    child.stdin.end(JSON.stringify(payload));
  });
}

export async function benchmark(options) {
  const repo = options.repo ?? spawnSync('git', ['rev-parse', '--show-toplevel'], { encoding: 'utf8' }).stdout.trim();
  if (!repo) throw new Error('--repo を指定してください（git の toplevel を取得できませんでした）');
  const impls = options.impl === 'both' ? ['node', 'ps1'] : [options.impl];
  const cases = options.kase === 'both' ? ['non-git', 'rev-parse'] : [options.kase];
  const results = [];
  for (const impl of impls) {
    for (const kase of cases) {
      const samples = [];
      // node 版と ps1 版を同じ負荷条件で比べるため、各組を直列に測る（並列にすると互いが負荷になる）。
      for (let i = 0; i < options.trials; i += 1) samples.push(await runOnce(hookCommand(impl, repo), payloadFor(kase, repo), options.shell, repo));
      results.push({ impl, case: kase, shell: options.shell ?? 'direct', decisions: [...new Set(samples.map((s) => s.decision))], ...summarize(samples, options.thresholdMs) });
    }
  }
  return { repo, measuredAt: new Date().toISOString(), results };
}

function render(report) {
  const lines = ['本陣 git ガード起動時間 (' + report.repo + ', ' + report.measuredAt + ')'];
  for (const r of report.results) {
    lines.push(r.impl + ' / ' + r.case + ' / ' + r.shell + ': 試行 ' + r.trials + ' 回, p50 ' + r.p50Ms.toFixed(0) + 'ms, p95 ' + r.p95Ms.toFixed(0)
      + 'ms, 最大 ' + r.maxMs.toFixed(0) + 'ms, ' + r.thresholdMs + 'ms 超過 ' + r.overThreshold + ' 件, 異常終了 ' + r.failures + ' 件, 判定 ' + r.decisions.join('/'));
  }
  return lines.join('\n');
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const options = parseArgs(process.argv.slice(2));
    const report = await benchmark(options);
    console.log(options.json ? JSON.stringify(report, null, 2) : render(report));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
