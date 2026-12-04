import assert from 'node:assert/strict';
import { chmod, mkdtemp, mkdir, readFile, rm, stat, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import test from 'node:test';

const execFileAsync = promisify(execFile);
const script = fileURLToPath(new URL('./harness-doctor.mjs', import.meta.url));

async function git(cwd, args) {
  return execFileAsync('git', args, { cwd });
}

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'harness-doctor-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  await git(root, ['init', '-b', 'main']);
  await git(root, ['config', 'core.hooksPath', join(root, '.git', 'hooks')]);
  await git(root, ['config', 'user.email', 'doctor@example.test']);
  await git(root, ['config', 'user.name', 'doctor test']);
  await mkdir(join(root, '.githooks'), { recursive: true });
  await mkdir(join(root, '.claude', 'hooks'), { recursive: true });
  await mkdir(join(root, 'frontend'));
  await mkdir(join(root, 'backend'));
  await writeFile(join(root, '.githooks', 'pre-commit'), '#!/bin/sh\nexit 0\n');
  await writeFile(join(root, '.claude', 'hooks', 'block-honjin-git.mjs'), 'hook');
  await writeFile(join(root, '.claude', 'hooks', 'block-honjin-git-core.mjs'), 'hook');
  await writeFile(join(root, 'frontend', 'package.json'), JSON.stringify({ engines: { node: '22.23.2', npm: '10.9.8' } }));
  await writeFile(join(root, 'backend', 'gradlew'), 'gradle wrapper');
  return root;
}

async function run(root, ...args) {
  try { return await execFileAsync(process.execPath, [script, '--repo', root, '--json', ...args], { cwd: root }); }
  catch (error) { return { stdout: error.stdout ?? '', stderr: error.stderr ?? '', code: error.code }; }
}

test('既定実行は読み取り専用で、秘密の環境変数値を出力しない', async (t) => {
  const root = await fixture(t);
  const preCommit = join(root, '.git', 'hooks', 'pre-commit');
  const config = join(root, '.git', 'config');
  const before = [await readFile(preCommit).catch(() => null), await readFile(config)];
  const oldSecret = process.env.STRIPE_SECRET_KEY;
  process.env.STRIPE_SECRET_KEY = 'secret-value';
  const { stdout } = await run(root);
  if (oldSecret === undefined) delete process.env.STRIPE_SECRET_KEY;
  else process.env.STRIPE_SECRET_KEY = oldSecret;
  const after = [await readFile(preCommit).catch(() => null), await readFile(config)];
  assert.deepEqual(after, before);
  assert.doesNotMatch(stdout, /secret-value|token-value|password-value/i);
  const result = JSON.parse(stdout);
  assert.equal(result.installAttempted, false);
  assert.equal(result.claude.localHook, 'not-configured');
  assert.equal(typeof result.environment.CI, 'boolean');
  assert.equal(result.secretEnvironment.STRIPE_SECRET_KEY, true);
});

test('ツール実行失敗を欠損とtimeoutに分け、出力本文を公開しない', async () => {
  const { runTool } = await import('./harness-doctor.mjs');
  const missing = await runTool('missing', ['--version'], { spawn: () => { const error = new Error('missing'); error.code = 'ENOENT'; throw error; } });
  const timeout = await runTool('slow', ['--version'], { spawn: () => ({ error: { code: 'ETIMEDOUT' }, status: null, signal: 'SIGTERM', stdout: 'secret-value', stderr: 'token-value' }) });
  assert.equal(missing.status, 'missing');
  assert.equal(timeout.status, 'timeout');
  assert.doesNotMatch(JSON.stringify([missing, timeout]), /secret-value|token-value/);
});

test('Node/npm/Javaの実versionを期待値と比較し、hooksPath config originを保持する', async (t) => {
  const root = await fixture(t);
  const { diagnose } = await import('./harness-doctor.mjs');
  const spawn = (command) => {
    const output = command === process.execPath ? 'v22.23.2\n'
      : command === 'cmd.exe' ? '10.9.8\n'
        : command === 'java' ? 'openjdk version "17.0.10"\n'
          : '1.0.0\n';
    return { status: 0, stdout: command === 'java' ? '' : output, stderr: command === 'java' ? output : '' };
  };
  const result = await diagnose(root, { platform: 'win32', spawn });
  assert.equal(result.tools.node.status, 'available');
  assert.equal(result.tools.npm.status, 'available');
  assert.equal(result.tools.java.status, 'version-mismatch');
  assert.equal(result.hooks.hooksPathConfig.replaceAll('\\', '/').endsWith('/.git/hooks'), true);
  assert.match(result.hooks.hooksPathOrigin.replaceAll('\\', '/'), /\.git\/config/i);
});

test('既存の独自pre-commitを上書きせず、再導入は冪等', async (t) => {
  const root = await fixture(t);
  const target = join(root, '.git', 'hooks', 'pre-commit');
  await writeFile(target, '#!/bin/sh\necho custom\n');
  const conflict = JSON.parse((await run(root, '--install-hooks')).stdout);
  assert.equal(conflict.hookInstall.status, 'conflict');
  assert.equal(await readFile(target, 'utf8'), '#!/bin/sh\necho custom\n');
  await rm(target);
  const installed = JSON.parse((await run(root, '--install-hooks')).stdout);
  assert.equal(installed.hookInstall.status, 'installed');
  const content = await readFile(target, 'utf8');
  if (process.platform !== 'win32') assert.notEqual((await stat(target)).mode & 0o111, 0);
  const repeated = JSON.parse((await run(root, '--install-hooks')).stdout);
  assert.equal(repeated.hookInstall.status, 'already-installed');
  assert.equal(await readFile(target, 'utf8'), content);
});

test('linked worktreeから共有pre-commitの実行bitを変更しない', async (t) => {
  const root = await fixture(t);
  await writeFile(join(root, 'README.md'), 'fixture\n');
  await git(root, ['add', 'README.md']);
  await git(root, ['commit', '-m', 'fixture']);
  const linked = join(root, 'linked-worktree');
  await git(root, ['worktree', 'add', '--detach', linked, 'HEAD']);
  await mkdir(join(linked, '.githooks'), { recursive: true });
  await writeFile(join(linked, '.githooks', 'pre-commit'), '#!/bin/sh\nexit 0\n');
  const sharedHook = join(root, '.git', 'hooks', 'pre-commit');
  await writeFile(sharedHook, '#!/bin/sh\nexit 0\n');
  await chmod(sharedHook, 0o644);
  const beforeMode = (await stat(sharedHook)).mode;
  const { diagnose } = await import('./harness-doctor.mjs');
  let chmodCalls = 0;
  const result = await diagnose(linked, {
    installHooks: true,
    platform: 'linux',
    spawn: () => ({ status: 0, stdout: '22.23.2', stderr: '' }),
    statFile: async () => ({ mode: 0o100644, isDirectory: () => false }),
    chmodFile: async () => { chmodCalls += 1; },
  });
  assert.equal(chmodCalls, 0, 'linked worktreeから共有hookをchmodしない');
  assert.equal(result.hooks.preCommit, 'not-executable');
  assert.equal(result.hookInstall.status, 'outside-worktree');
  assert.equal((await stat(sharedHook)).mode, beforeMode);
});

const NODE_CMD = 'node "$CLAUDE_PROJECT_DIR/.claude/hooks/block-honjin-git.mjs"';
const PS1_CMD = 'powershell -NoProfile -ExecutionPolicy Bypass -File "$CLAUDE_PROJECT_DIR/.claude/hooks/block-honjin-git.ps1"';
function settingsWith({ bash = { command: NODE_CMD, if: 'Bash(git *)', timeout: 15, onFailure: 'block' }, powershell = { command: NODE_CMD, timeout: 15, onFailure: 'block' }, extra = [] } = {}) {
  return { hooks: { PreToolUse: [
    ...(bash ? [{ matcher: 'Bash', hooks: [bash] }] : []),
    ...(powershell ? [{ matcher: 'PowerShell', hooks: [powershell] }] : []),
    ...extra,
  ] } };
}

test('AC-6: node 版の登録（Bash は if 付き・PowerShell は if なし・両方 onFailure: block）を configured と診断する', async (t) => {
  const root = await fixture(t);
  await writeFile(join(root, '.claude', 'settings.local.json'), JSON.stringify(settingsWith()));
  const result = JSON.parse((await run(root)).stdout);
  assert.equal(result.claude.localHook, 'configured');
  assert.deepEqual(result.claude.issues, []);
  assert.equal(result.requiredFiles['.claude/hooks/block-honjin-git.mjs'], 'available');
});

test('AC-6: exec 形式（command: node ＋ args）の node 版登録も configured と診断する', async () => {
  const { diagnoseClaudeHook } = await import('./harness-doctor.mjs');
  const exec = { command: 'node', args: ['$' + '{CLAUDE_PROJECT_DIR}/.claude/hooks/block-honjin-git.mjs'], timeout: 15, onFailure: 'block' };
  assert.equal(diagnoseClaudeHook(settingsWith({ bash: { ...exec, if: 'Bash(git *)' }, powershell: exec })).status, 'configured');
});

test('AC-6: 旧 ps1 登録は legacy-ps1（旧版）と警告し、終了コード 1', async (t) => {
  const root = await fixture(t);
  await writeFile(join(root, '.claude', 'settings.local.json'), JSON.stringify(settingsWith({
    bash: { command: PS1_CMD, if: 'Bash(git *)', timeout: 15 }, powershell: { command: PS1_CMD, timeout: 15 },
  })));
  const out = await run(root);
  const result = JSON.parse(out.stdout);
  assert.equal(result.claude.localHook, 'legacy-ps1');
  assert.match(result.claude.issues.join('\n'), /旧版/);
  assert.equal(out.code, 1);
  const text = await execFileAsync(process.execPath, [script, '--repo', root], { cwd: root }).catch((error) => error);
  assert.match(text.stdout, /legacy-ps1（旧版/);
});

test('AC-6: onFailure 欠落・PowerShell の if・Bash の if 欠落・ps1 との混在は incomplete', async () => {
  const { diagnoseClaudeHook } = await import('./harness-doctor.mjs');
  const noFailure = diagnoseClaudeHook(settingsWith({ powershell: { command: NODE_CMD, timeout: 15 } }));
  assert.equal(noFailure.status, 'incomplete');
  assert.match(noFailure.issues.join('\n'), /PowerShell.*onFailure/);
  const psIf = diagnoseClaudeHook(settingsWith({ powershell: { command: NODE_CMD, if: 'PowerShell(git *)', timeout: 15, onFailure: 'block' } }));
  assert.match(psIf.issues.join('\n'), /if を付けない/);
  const bashNoIf = diagnoseClaudeHook(settingsWith({ bash: { command: NODE_CMD, timeout: 15, onFailure: 'block' } }));
  assert.match(bashNoIf.issues.join('\n'), /Bash\(git \*\)/);
  const mixed = diagnoseClaudeHook(settingsWith({ extra: [{ matcher: 'Bash', hooks: [{ command: PS1_CMD, if: 'Bash(git *)' }] }] }));
  assert.equal(mixed.status, 'incomplete');
  assert.match(mixed.issues.join('\n'), /旧版の ps1 登録が残っています/);
  const onlyBash = diagnoseClaudeHook(settingsWith({ powershell: null }));
  assert.match(onlyBash.issues.join('\n'), /PowerShell matcher に node 版の登録がありません/);
  assert.equal(diagnoseClaudeHook({}).status, 'not-configured');
});

test('AC-6: timeout が 15 でない登録（欠落・短すぎ・長すぎ・文字列）は incomplete（#5230 Codex 検分 P2 の回帰）', async () => {
  const { diagnoseClaudeHook } = await import('./harness-doctor.mjs');
  for (const [label, timeout] of [['欠落', undefined], ['1', 1], ['600', 600], ['文字列 "15"', '15']]) {
    const hook = { command: NODE_CMD, onFailure: 'block', ...(timeout === undefined ? {} : { timeout }) };
    const bashCase = diagnoseClaudeHook(settingsWith({ bash: { ...hook, if: 'Bash(git *)' } }));
    assert.equal(bashCase.status, 'incomplete', 'Bash の timeout ' + label);
    assert.match(bashCase.issues.join('\n'), /Bash matcher の node 版の timeout は 15/);
    const psCase = diagnoseClaudeHook(settingsWith({ powershell: hook }));
    assert.equal(psCase.status, 'incomplete', 'PowerShell の timeout ' + label);
    assert.match(psCase.issues.join('\n'), /PowerShell matcher の node 版の timeout は 15/);
  }
  assert.equal(diagnoseClaudeHook(settingsWith()).status, 'configured', '両方 15 なら configured');
});
