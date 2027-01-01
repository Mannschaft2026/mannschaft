#!/usr/bin/env node
/** 開発環境の依存ツールと本陣保護・送信前フックを読み取り専用で診断する。 */
import { spawnSync } from 'node:child_process';
import { access, chmod, copyFile, lstat, mkdir, readFile, stat } from 'node:fs/promises';
import { constants } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const DEFAULT_TIMEOUT_MS = 5000;
const MAX_OUTPUT_BYTES = 4096;
const SECRET_ENV_VARS = ['JWT_SECRET', 'STRIPE_SECRET_KEY', 'AWS_ACCESS_KEY_ID', 'AWS_SECRET_ACCESS_KEY', 'SPRING_DATASOURCE_PASSWORD', 'MAIL_PASSWORD'];

export function parseArgs(argv) {
  const options = { repo: process.cwd(), json: false, installHooks: false };
  for (let i = 0; i < argv.length; i += 1) {
    if (argv[i] === '--repo') {
      if (!argv[i + 1]) throw new Error('--repo にはリポジトリパスが必要です');
      options.repo = resolve(argv[++i]);
    } else if (argv[i] === '--json') options.json = true;
    else if (argv[i] === '--install-hooks') options.installHooks = true;
    else throw new Error(`未対応の引数: ${argv[i]}`);
  }
  return options;
}

/** 子プロセスの本文は結果に含めない。shell:false・固定引数・時間と出力量の上限付き。 */
export async function runTool(command, args, { cwd, timeout = DEFAULT_TIMEOUT_MS, spawn = spawnSync } = {}) {
  try {
    const result = spawn(command, args, {
      cwd, shell: false, windowsHide: true, timeout, maxBuffer: MAX_OUTPUT_BYTES,
      encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'],
    });
    if (result.error?.code === 'ENOENT') return { status: 'missing' };
    if (result.error?.code === 'ETIMEDOUT' || result.signal === 'SIGTERM' || result.signal === 'SIGKILL') return { status: 'timeout' };
    if (result.error) return { status: 'failed' };
    const output = `${result.stdout ?? ''}\n${result.stderr ?? ''}`;
    const version = output.match(/(?:^|[\s"'v])(\d+\.\d+(?:\.\d+)?)(?=$|[\s"'])/)?.[1];
    return { status: result.status === 0 ? 'available' : 'failed', ...(version ? { version } : {}) };
  } catch (error) {
    if (error.code === 'ENOENT') return { status: 'missing' };
    if (error.code === 'ETIMEDOUT') return { status: 'timeout' };
    return { status: 'failed' };
  }
}

async function git(repo, args) {
  const result = spawnSync('git', args, { cwd: repo, shell: false, windowsHide: true, encoding: 'utf8', timeout: DEFAULT_TIMEOUT_MS, maxBuffer: MAX_OUTPUT_BYTES });
  if (result.error || result.status !== 0) throw new Error('Git設定を確認できませんでした');
  return (result.stdout ?? '').trim();
}

async function exists(path) {
  try { await access(path); return true; } catch { return false; }
}

const NODE_HOOK = 'block-honjin-git.mjs';
const LEGACY_HOOK = 'block-honjin-git.ps1';
/** 登録の timeout（秒）。手順書 honjin_protection_setup.md の正本と同じ値。 */
const GUARD_TIMEOUT_SECONDS = 15;

/** フック1件の起動内容（shell 形式の command と exec 形式の args の両方）を1つの文字列にする。 */
function hookLine(hook) {
  const args = Array.isArray(hook?.args) ? hook.args.filter((arg) => typeof arg === 'string') : [];
  return [typeof hook?.command === 'string' ? hook.command : '', ...args].join(' ');
}

/**
 * settings.local.json の PreToolUse 登録から本陣 git ガードの状態を判定する（CMP-261202-0404）。
 * configured: Bash（if: Bash(git *)）と PowerShell（if なし）の両 matcher が node 版を onFailure: "block"・timeout: 15 で呼ぶ。
 * legacy-ps1: 両 matcher とも旧版の ps1 を呼んでいる（node 版へ切替えるべき旧版登録）。
 * incomplete: 上記以外（片方だけ・混在・if の誤り・onFailure 欠落など）。issues に理由を並べる。
 */
export function diagnoseClaudeHook(settings) {
  const entries = Array.isArray(settings?.hooks?.PreToolUse) ? settings.hooks.PreToolUse : [];
  const guardOf = (matcher) => {
    const hooks = entries.filter((entry) => entry?.matcher === matcher).flatMap((entry) => (Array.isArray(entry.hooks) ? entry.hooks : []));
    const node = hooks.filter((hook) => hookLine(hook).includes(NODE_HOOK));
    const legacy = hooks.filter((hook) => hookLine(hook).includes(LEGACY_HOOK));
    return { node, legacy };
  };
  const bash = guardOf('Bash');
  const powershell = guardOf('PowerShell');
  const issues = [];
  const bothLegacyOnly = bash.node.length === 0 && powershell.node.length === 0 && bash.legacy.length > 0 && powershell.legacy.length > 0;
  if (bothLegacyOnly) {
    issues.push('旧版の ps1 登録です。node 版（.claude/hooks/block-honjin-git.mjs）へ切替えてください');
    return { status: 'legacy-ps1', issues };
  }
  for (const [name, guard] of [['Bash', bash], ['PowerShell', powershell]]) {
    if (guard.node.length === 0) issues.push(name + ' matcher に node 版の登録がありません');
    if (guard.legacy.length > 0) issues.push(name + ' matcher に旧版の ps1 登録が残っています（二重起動になります）');
    if (guard.node.length > 1) issues.push(name + ' matcher に node 版が重複登録されています');
    if (guard.node.some((hook) => hook.onFailure !== 'block')) issues.push(name + ' matcher の node 版に onFailure: "block" がありません');
    if (guard.node.some((hook) => hook.timeout !== GUARD_TIMEOUT_SECONDS)) issues.push(name + ' matcher の node 版の timeout は ' + GUARD_TIMEOUT_SECONDS + ' にしてください（欠落すると既定 600 秒、短すぎると高負荷時に拒否されます）');
  }
  if (bash.node.length > 0 && !bash.node.every((hook) => hook.if === 'Bash(git *)')) issues.push('Bash matcher の node 版は if: "Bash(git *)" で絞り込んでください');
  if (powershell.node.some((hook) => Object.hasOwn(hook, 'if'))) issues.push('PowerShell matcher の node 版に if を付けないでください（素通りの穴になります）');
  if (entries.length === 0) return { status: 'not-configured', issues: [] };
  return { status: issues.length === 0 ? 'configured' : 'incomplete', issues };
}

async function inspectGitHook(name, { repo, hooksDir, gitDir, commonDir, install, platform, statFile, chmodFile }) {
  const source = join(repo, '.githooks', name);
  const target = join(hooksDir, name);
  const sourceExists = await exists(source);
  let gitHook = sourceExists ? 'missing' : 'source-missing';
  // リンク切れを含む独自の配置は上書きも chmod もしない。
  const entry = await lstat(target).catch((error) => {
    if (error.code !== 'ENOENT' && error.code !== 'ENOTDIR') throw error;
    return null;
  });
  if (sourceExists && entry && !entry.isFile()) {
    gitHook = 'custom-hook-conflict';
  } else if (sourceExists && entry) {
    const [expected, actual] = await Promise.all([readFile(source), readFile(target)]);
    if (expected.equals(actual)) {
      const targetStat = await statFile(target);
      gitHook = platform !== 'win32' && (targetStat.mode & 0o111) === 0 ? 'not-executable' : 'installed';
    } else gitHook = 'custom-hook-conflict';
  }

  let installResult = null;
  if (install) {
    if (!sourceExists) installResult = { status: 'source-missing', message: `.githooks/${name} が見つかりません` };
    else if (gitHook === 'installed') installResult = { status: 'already-installed', message: 'Git hook は正本と一致しています' };
    else if (gitHook === 'custom-hook-conflict') installResult = { status: 'conflict', message: `既存の${name}を上書きしません。内容を確認して手動で統合してください` };
    else if (gitDir !== commonDir) {
      installResult = { status: 'outside-worktree', message: 'hookはgit共通ディレクトリにあります。書込権限のある本陣作業環境で実行してください' };
    } else if (![join(commonDir, 'hooks'), resolve(repo, '.githooks')].includes(hooksDir)
        || (await exists(hooksDir) && (await lstat(hooksDir)).isSymbolicLink())) {
      installResult = { status: 'custom-hooks-path', message: '独自の hooksPath には書き込みません。手動で統合してください' };
    } else if (gitHook === 'not-executable') {
      try {
        await chmodFile(target, (await statFile(target)).mode | 0o111);
        gitHook = 'installed';
        installResult = { status: 'already-installed', message: '正本と一致するhookへ実行bitを付与しました' };
      } catch {
        installResult = { status: 'permission-required', message: 'Git hookへの実行bit設定に権限が必要です' };
      }
    } else {
      try {
        await mkdir(hooksDir, { recursive: true });
        await access(hooksDir, constants.W_OK);
        if (!(await stat(hooksDir)).isDirectory()) throw new Error('hooks path is not a directory');
        await copyFile(source, target, constants.COPYFILE_EXCL);
        if (platform !== 'win32') await chmod(target, (await stat(source)).mode | 0o111);
        installResult = { status: 'installed', message: `Git ${name}を導入しました` };
        gitHook = 'installed';
      } catch (error) {
        if (error.code === 'EEXIST') installResult = { status: 'conflict', message: `既存の${name}を上書きしませんでした` };
        else installResult = { status: 'permission-required', message: 'Git hooksディレクトリへの書込権限が必要です。権限のある環境で再実行してください' };
      }
    }
  }

  return { gitHook, installResult };
}

async function inspectHooks(repo, install, platform = process.platform, statFile = stat, chmodFile = chmod) {
  const commonDir = resolve(repo, await git(repo, ['rev-parse', '--path-format=absolute', '--git-common-dir']));
  const gitDir = resolve(repo, await git(repo, ['rev-parse', '--absolute-git-dir']));
  const hooksDir = resolve(repo, await git(repo, ['rev-parse', '--path-format=absolute', '--git-path', 'hooks']));
  let hooksPathConfig = 'unset';
  let hooksPathOrigin = 'default';
  const config = spawnSync('git', ['config', '--show-origin', '--get', 'core.hooksPath'], { cwd: repo, shell: false, windowsHide: true, encoding: 'utf8', timeout: DEFAULT_TIMEOUT_MS, maxBuffer: MAX_OUTPUT_BYTES });
  if (!config.error && config.status === 0) {
    const selected = (config.stdout ?? '').trim().split(/\t/);
    hooksPathOrigin = selected[0]?.replace(/^file:/, '') ?? 'configured';
    hooksPathConfig = selected.slice(1).join('\t') || 'configured';
  }
  const localSettingsPath = join(repo, '.claude', 'settings.local.json');
  const localSettingsExists = await exists(localSettingsPath);
  let claudeHook = 'not-configured';
  let claudeIssues = [];
  if (localSettingsExists) {
    try {
      const settings = JSON.parse(await readFile(localSettingsPath, 'utf8'));
      const diagnosis = diagnoseClaudeHook(settings);
      claudeHook = diagnosis.status;
      claudeIssues = diagnosis.issues;
    } catch {
      claudeHook = 'invalid-settings';
    }
  }

  const context = { repo, hooksDir, gitDir, commonDir, install, platform, statFile, chmodFile };
  const commit = await inspectGitHook('pre-commit', context);
  const push = await inspectGitHook('pre-push', context);

  return {
    git: { commonDir, worktreeGitDir: gitDir, hooksPath: hooksDir, hooksPathConfig, hooksPathOrigin, source: commit.gitHook === 'source-missing' ? 'missing' : 'available', preCommit: commit.gitHook, prePush: push.gitHook },
    claude: { settings: localSettingsExists ? 'available' : 'missing', localHook: claudeHook, issues: claudeIssues, guidance: 'docs/development/honjin_protection_setup.md を参照。Claude設定は自動変更しません' },
    installResult: commit.installResult, prePushInstall: push.installResult,
  };
}

export async function diagnose(repo, { installHooks = false, platform = process.platform, spawn, statFile = stat, chmodFile = chmod } = {}) {
  const requiredFiles = [
    '.githooks/pre-commit', '.githooks/pre-push', '.claude/hooks/block-honjin-git.mjs', '.claude/hooks/block-honjin-git-core.mjs', 'frontend/package.json', 'backend/gradlew',
  ];
  const files = {};
  for (const file of requiredFiles) files[file] = await exists(join(repo, file)) ? 'available' : 'missing';
  const toolCommands = [
    ['node', process.execPath, ['--version']],
    ['npm', platform === 'win32' ? 'cmd.exe' : 'npm', platform === 'win32' ? ['/d', '/s', '/c', 'npm --version'] : ['--version']],
    ['java', 'java', ['-version']],
    ['git', 'git', ['--version']],
    ['gh', 'gh', ['--version']],
    ['docker', 'docker', ['--version']],
  ];
  const tools = {};
  for (const [name, command, args] of toolCommands) tools[name] = await runTool(command, args, { cwd: repo, spawn });
  let expected = {};
  try {
    const packageJson = JSON.parse(await readFile(join(repo, 'frontend', 'package.json'), 'utf8'));
    expected = { node: packageJson.engines?.node, npm: packageJson.engines?.npm, javaMajor: 21 };
  } catch {
    expected = { configuration: 'missing-or-invalid' };
  }
  for (const name of ['node', 'npm']) {
    const version = tools[name].version;
    const wanted = expected[name];
    if (tools[name].status === 'available' && wanted && version && version !== wanted) tools[name].status = 'version-mismatch';
  }
  const javaVersion = tools.java.version;
  if (tools.java.status === 'available' && javaVersion && Number(javaVersion.split('.')[0]) !== expected.javaMajor) tools.java.status = 'version-mismatch';
  const hooks = await inspectHooks(repo, installHooks, platform, statFile, chmodFile);
  const environment = {};
  for (const name of ['CI', 'JAVA_HOME', 'DOCKER_HOST', 'CLAUDE_PROJECT_DIR']) environment[name] = Boolean(process.env[name]);
  const secretEnvironment = Object.fromEntries(SECRET_ENV_VARS.map((name) => [name, Boolean(process.env[name])]));
  return { repo, tools, expectedVersions: expected, requiredFiles: files, hooks: hooks.git, claude: hooks.claude, hookInstall: hooks.installResult, prePushInstall: hooks.prePushInstall, installAttempted: installHooks, environment, secretEnvironment };
}

function render(result) {
  const lines = ['開発環境診断'];
  for (const [name, value] of Object.entries(result.tools)) {
    const expected = name === 'java' ? `${result.expectedVersions.javaMajor}.x` : result.expectedVersions[name];
    lines.push(`tool ${name}: ${value.status}${value.version ? ` (actual ${value.version}${expected ? ` / expected ${expected}` : ''})` : ''}`);
  }
  for (const [name, value] of Object.entries(result.requiredFiles)) lines.push(`file ${name}: ${value}`);
  lines.push(`git pre-commit: ${result.hooks.preCommit} (${result.hooks.hooksPathOrigin})`);
  lines.push(`git pre-push: ${result.hooks.prePush}`);
  lines.push(`Claude local hook: ${result.claude.localHook}${result.claude.localHook === 'legacy-ps1' ? '（旧版。node 版へ切替えてください）' : ''}`);
  for (const issue of result.claude.issues ?? []) lines.push(`  - ${issue}`);
  for (const [name, present] of Object.entries(result.environment)) lines.push(`env ${name}: ${present ? 'set' : 'unset'}`);
  for (const [name, present] of Object.entries(result.secretEnvironment)) lines.push(`env ${name}: ${present ? 'set' : 'unset'}`);
  if (result.hookInstall) lines.push(`pre-commit install: ${result.hookInstall.status} — ${result.hookInstall.message}`);
  if (result.prePushInstall) lines.push(`pre-push install: ${result.prePushInstall.status} — ${result.prePushInstall.message}`);
  lines.push(result.claude.guidance);
  return lines.join('\n');
}

async function main() {
  const options = parseArgs(process.argv.slice(2));
  const result = await diagnose(options.repo, { installHooks: options.installHooks });
  console.log(options.json ? JSON.stringify(result, null, 2) : render(result));
  const failedTools = Object.values(result.tools).some((tool) => tool.status !== 'available');
  const failedFiles = Object.values(result.requiredFiles).some((status) => status !== 'available');
  const failedHook = result.hooks.preCommit !== 'installed' || result.hooks.prePush !== 'installed';
  const failedInstall = [result.hookInstall, result.prePushInstall].some((item) => item && !['installed', 'already-installed'].includes(item.status));
  if (failedTools || failedFiles || failedHook || failedInstall || result.claude.localHook !== 'configured') process.exitCode = 1;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((error) => { console.error(error.message); process.exitCode = 1; });
}
