/**
 * 本陣 git ガード（node 版）の試験。CMP-261202-0404。
 *
 * 実行: node --test .claude/hooks/block-honjin-git.test.mjs
 *
 * 一時ディレクトリに「本陣」（通常のリポジトリ）と、その linked worktree を作り、
 * 実際のフック入口（block-honjin-git.mjs）へ PreToolUse の JSON を標準入力で流して
 * deny / allow を確かめる。本物の本陣には触れない。
 *
 * 節の対応:
 *   AC-1 同値性 … test-block-honjin-git.ps1 の全ケースを移したもの＋空・壊れ JSON
 *   AC-2 パス/cwd … 大小文字・区切り・末尾区切り・/mnt・WSL ネイティブ・相対 cd・-C/--git-dir 優先・Set-Location
 *   AC-3 追加保護 … git.exe・引用された実行名・単独 |・空白入り引用パス（Bash / PowerShell × 本陣 / worktree）
 */
import assert from 'node:assert/strict';
import { spawn, execFileSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, realpathSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import {
  decide, evaluatePayload, isHonjinDir, joinPath, resolveWindowsPathFromMsys, resolveWindowsPathFromWsl, splitSegments,
} from './block-honjin-git-core.mjs';

const HOOK = fileURLToPath(new URL('./block-honjin-git.mjs', import.meta.url));
const IS_WIN = process.platform === 'win32';

function git(cwd, args) {
  return execFileSync('git', args, { cwd, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
}

/** 本陣とその worktree を作る。name に空白を含めれば空白入りパスの組になる。 */
function makeRepoPair(root, name) {
  const honjin = path.join(root, name);
  const worktree = path.join(root, name + '-wt');
  mkdirSync(honjin, { recursive: true });
  git(honjin, ['init', '-q', '-b', 'main']);
  git(honjin, ['-c', 'user.name=t', '-c', 'user.email=t@example.test', '-c', 'core.hooksPath=' + path.join(honjin, 'no-hooks'),
    'commit', '-q', '--allow-empty', '--no-verify', '-m', 'init']);
  git(honjin, ['worktree', 'add', '-q', '--detach', worktree, 'HEAD']);
  return { honjin, worktree };
}

const root = realpathSync(mkdtempSync(path.join(tmpdir(), 'honjin-guard-')));
const { honjin, worktree } = makeRepoPair(root, 'honjin');
const spaced = makeRepoPair(root, 'hon jin');
test.after(() => rmSync(root, { recursive: true, force: true }));

/** 実際のフック入口を子プロセスで起動する（Claude Code と同じく stdin に JSON を渡す）。 */
function runHook(stdin, cwd = root) {
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [HOOK], { cwd, stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
    let stdout = '';
    let stderr = '';
    child.stdout.on('data', (d) => { stdout += d; });
    child.stderr.on('data', (d) => { stderr += d; });
    child.on('error', reject);
    child.on('close', (code) => resolve({ code, stdout, stderr }));
    child.stdin.end(stdin);
  });
}

async function verdict({ cmd, cwd, tool = 'Bash' }) {
  const payload = JSON.stringify({ cwd, tool_name: tool, tool_input: { command: cmd } });
  const result = await runHook(payload, cwd && cwd.startsWith(root) ? cwd : root);
  assert.equal(result.code, 0, '終了コードは常に 0（stderr: ' + result.stderr + '）');
  if (!result.stdout.trim()) return 'allow';
  const parsed = JSON.parse(result.stdout);
  assert.equal(parsed.hookSpecificOutput.hookEventName, 'PreToolUse');
  return parsed.hookSpecificOutput.permissionDecision === 'deny' ? 'deny' : 'allow';
}

function runCases(title, cases) {
  test(title, { concurrency: 8 }, async (t) => {
    for (const c of cases) {
      const tool = c.tool ?? 'Bash';
      t.test('[' + tool + '] ' + c.name, { skip: c.winOnly && !IS_WIN ? 'Windows 専用' : false }, async () => {
        assert.equal(await verdict({ ...c, tool }), c.expect, 'コマンド: ' + c.cmd);
      });
    }
  });
}

const q = (p) => '"' + p + '"';

// ---------------------------------------------------------------------------
// AC-1: test-block-honjin-git.ps1 の全ケース（期待値もそのまま）
// ---------------------------------------------------------------------------
runCases('AC-1 同値性: 既存 ps1 試験の全ケース', [
  { name: '本陣 cwd で git commit', cwd: honjin, expect: 'deny', cmd: 'git commit -m "テスト"' },
  { name: '本陣 cwd で git checkout -b', cwd: honjin, expect: 'deny', cmd: 'git checkout -b feature/x' },
  { name: '本陣 cwd で git reset --hard', cwd: honjin, expect: 'deny', cmd: 'git reset --hard origin/main' },
  { name: '本陣 cwd で git merge', cwd: honjin, expect: 'deny', cmd: 'git merge origin/main' },
  { name: '本陣 cwd で git pull', cwd: honjin, expect: 'deny', cmd: 'git pull' },
  { name: '-C で本陣を明示して commit', cwd: worktree, expect: 'deny', cmd: 'git -C ' + q(honjin) + ' commit -m x' },
  { name: '複合の後段だけが本陣 commit', cwd: honjin, expect: 'deny', cmd: 'echo hi && git commit -m x' },
  { name: 'wsl 経由でも /mnt 経由で本陣を指す', cwd: worktree, expect: 'deny', winOnly: true, cmd: 'wsl -d Ubuntu-24.04 -- git -C ' + toMnt(honjin) + ' commit -m x' },
  { name: 'wsl 断片の後に Windows の本陣 commit', cwd: honjin, expect: 'deny', cmd: "wsl -- bash -lc 'echo a' && git commit -m x" },
  { name: 'worktree から cd で本陣へ移って commit', cwd: worktree, expect: 'deny', cmd: 'cd ' + q(honjin) + ' && git commit -m x' },
  { name: 'ヒアドキュメント本文の git commit（保護側に倒して deny）', cwd: honjin, expect: 'deny', cmd: "cat <<'EOF'\nまず git commit する手順\nEOF" },
  { name: '本陣 cwd で git checkout-index（変更系ゆえ deny 維持）', cwd: honjin, expect: 'deny', cmd: 'git checkout-index -a -f' },
  { name: '本陣 cwd で git merge-file（変更系ゆえ deny 維持）', cwd: honjin, expect: 'deny', cmd: 'git merge-file a.txt base.txt b.txt' },
  { name: '本陣 cwd で git merge-recursive（変更系ゆえ deny 維持）', cwd: honjin, expect: 'deny', cmd: 'git merge-recursive base -- HEAD other' },
  { name: '本陣 cwd で git merge-octopus（変更系ゆえ deny 維持）', cwd: honjin, expect: 'deny', cmd: 'git merge-octopus -- HEAD a b' },
  { name: '本陣 cwd で git merge-ours（変更系ゆえ deny 維持）', cwd: honjin, expect: 'deny', cmd: 'git merge-ours base -- HEAD other' },
  { name: '本陣 cwd で git merge-index（変更系ゆえ deny 維持）', cwd: honjin, expect: 'deny', cmd: 'git merge-index git-merge-one-file -a' },
  { name: '本陣 cwd で git revert', cwd: honjin, expect: 'deny', cmd: 'git revert HEAD' },
  { name: '本陣 cwd で git restore', cwd: honjin, expect: 'deny', cmd: 'git restore .' },
  { name: '本陣 cwd で git stash push', cwd: honjin, expect: 'deny', cmd: 'git stash push -u -m wip' },
  { name: '本陣 cwd で git stash pop', cwd: honjin, expect: 'deny', cmd: 'git stash pop' },
  { name: '本陣 cwd で git clean -fd', cwd: honjin, expect: 'deny', cmd: 'git clean -fd' },
  { name: '本陣 cwd で git apply', cwd: honjin, expect: 'deny', cmd: 'git apply fix.patch' },
  { name: '本陣 cwd で git am', cwd: honjin, expect: 'deny', cmd: 'git am 0001.patch' },
  { name: '本陣 cwd で git rm', cwd: honjin, expect: 'deny', cmd: 'git rm -r src' },
  { name: '本陣 cwd で git mv', cwd: honjin, expect: 'deny', cmd: 'git mv a.txt b.txt' },
  { name: '本陣 cwd で git sparse-checkout', cwd: honjin, expect: 'deny', cmd: 'git sparse-checkout set backend' },
  { name: '本陣 cwd で git update-ref', cwd: honjin, expect: 'deny', cmd: 'git update-ref refs/heads/main HEAD' },
  { name: '本陣 cwd で git branch -D（後片付けのため許可）', cwd: honjin, expect: 'allow', cmd: 'git branch -D feature/x' },
  { name: '本陣 cwd で git branch -d（後片付けのため許可）', cwd: honjin, expect: 'allow', cmd: 'git branch -d feature/x' },
  { name: '本陣 cwd で git branch --delete（許可）', cwd: honjin, expect: 'allow', cmd: 'git branch --delete feature/x' },
  { name: '本陣 cwd で git branch -D 複数（許可）', cwd: honjin, expect: 'allow', cmd: 'git branch -D feat/a fix/b' },
  { name: 'branch -D にパイプが後続（許可）', cwd: honjin, expect: 'allow', cmd: 'git branch -D feat/a | tail -3' },
  { name: 'branch -D に 2>&1 とパイプ（許可）', cwd: honjin, expect: 'allow', cmd: 'git branch -D feat/a 2>&1 | tail -8' },
  { name: 'branch -D 6本に 2>&1 とパイプ（許可）', cwd: honjin, expect: 'allow', cmd: 'git branch -D a b c d e f 2>&1 | tail -8' },
  { name: 'branch -D にリダイレクト（許可）', cwd: honjin, expect: 'allow', cmd: 'git branch -D feat/a > out.txt' },
  { name: 'パイプ前に追跡設定が混じれば拒否', cwd: honjin, expect: 'deny', cmd: 'git branch -D topic -u origin/main | tail -3' },
  { name: 'パイプ前にリモート指定が混じれば拒否', cwd: honjin, expect: 'deny', cmd: 'git branch -dr origin/topic | tail -3' },
  { name: '削除フラグに他の操作が混じれば拒否', cwd: honjin, expect: 'deny', cmd: 'git branch -D topic -u origin/main' },
  { name: 'リモート追跡参照の削除は許さない', cwd: honjin, expect: 'deny', cmd: 'git branch -dr origin/topic' },
  { name: '本陣 cwd で git branch -m 改名（拒否のまま）', cwd: honjin, expect: 'deny', cmd: 'git branch -m old new' },
  { name: '本陣 cwd で git branch 作成', cwd: honjin, expect: 'deny', cmd: 'git branch feature/x' },
  { name: '本陣 cwd で git branch -t 作成', cwd: honjin, expect: 'deny', cmd: 'git branch -t feature/x origin/main' },
  { name: '本陣 cwd で git branch --unset-upstream', cwd: honjin, expect: 'deny', cmd: 'git branch --unset-upstream' },
  { name: 'clean の --no-dry-run 迂回', cwd: honjin, expect: 'deny', cmd: 'git clean --dry-run --no-dry-run -f' },
  { name: 'apply の --apply 迂回', cwd: honjin, expect: 'deny', cmd: 'git apply --check --apply fix.patch' },
  { name: 'rm の --no-dry-run 迂回', cwd: honjin, expect: 'deny', cmd: 'git rm -n --no-dry-run src' },
  { name: 'clean の未知オプション混入', cwd: honjin, expect: 'deny', cmd: 'git clean -n --unknown-flag' },
  { name: 'rm の -- 後パス名による迂回', cwd: honjin, expect: 'deny', cmd: 'git rm -- --dry-run' },
  { name: 'clean の -- 後パス名による迂回', cwd: honjin, expect: 'deny', cmd: 'git clean -- --dry-run' },
  { name: 'worktree cwd で git commit', cwd: worktree, expect: 'allow', cmd: 'git commit -m "テスト"' },
  { name: '-C で worktree 絶対パスを指定', cwd: honjin, expect: 'allow', cmd: 'git -C ' + q(worktree) + ' commit -m x' },
  { name: 'wsl 内クォートの && 越しの checkout', cwd: honjin, expect: 'allow', cmd: "wsl -d Ubuntu-24.04 -- bash -lc 'cd ~/verify-0810 && git checkout -B verify origin/main'" },
  { name: 'git worktree add', cwd: honjin, expect: 'allow', cmd: 'git worktree add .claude/worktrees/foo -b feature/foo origin/main' },
  { name: 'cd worktree してから commit', cwd: honjin, expect: 'allow', cmd: 'cd .claude/worktrees/fix-hook && git commit -m x' },
  { name: 'git 以外（変更系サブコマンド無し）', cwd: honjin, expect: 'allow', cmd: 'git status' },
  { name: 'git merge-base（読み取り専用・誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git merge-base --is-ancestor HEAD origin/main' },
  { name: 'git merge-tree（読み取り専用・誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git merge-tree main feature/x' },
  { name: 'git stash list（読み取り専用・誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git stash list' },
  { name: 'git stash show（読み取り専用・誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git stash show stash@{0}' },
  { name: 'git branch（一覧表示・誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git branch --list' },
  { name: 'git branch（引数なし・誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git branch' },
  { name: 'git branch -a（一覧表示・誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git branch -a' },
  { name: 'git branch --show-current（誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git branch --show-current' },
  { name: 'git clean -n（試算のみ・誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git clean -n' },
  { name: 'git clean --dry-run（誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git clean --dry-run -d' },
  { name: 'git apply --check（検証のみ・誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git apply --check fix.patch' },
  { name: 'git apply --stat（誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git apply --stat fix.patch' },
  { name: 'git sparse-checkout list（誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git sparse-checkout list' },
  { name: 'git clean -n -d（誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git clean -n -d' },
  { name: 'git clean -n -- path（誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git clean -n -- backend/build' },
  { name: 'git apply --numstat（誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git apply --numstat fix.patch' },
  { name: 'git rm -n（試算のみ・誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git rm -n -r src' },
  { name: 'git log --grep=revert（誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git log --grep=revert' },
  { name: 'worktree cwd で git stash pop', cwd: worktree, expect: 'allow', cmd: 'git stash pop' },
  { name: 'worktree cwd で git revert', cwd: worktree, expect: 'allow', cmd: 'git revert HEAD' },
  { name: 'bash -lc のクォート内 cd＋worktree commit', cwd: honjin, expect: 'allow', cmd: "bash -lc 'cd .claude/worktrees/fix-hook && git commit -m x'" },
  { tool: 'PowerShell', name: 'PS: 本陣 cwd で git commit', cwd: honjin, expect: 'deny', cmd: 'git commit -m "テスト"' },
  { tool: 'PowerShell', name: 'PS: worktree cwd で git commit', cwd: worktree, expect: 'allow', cmd: 'git commit -m "テスト"' },
  { tool: 'PowerShell', name: 'PS: Set-Location 本陣 ; git commit', cwd: worktree, expect: 'deny', cmd: 'Set-Location ' + q(honjin) + ' ; git commit -m x' },
  { tool: 'PowerShell', name: 'PS: sl 本陣 ; git commit（別名）', cwd: worktree, expect: 'deny', cmd: 'sl ' + q(honjin) + ' ; git commit -m x' },
  { tool: 'PowerShell', name: 'PS: Set-Location -Path 本陣 ; git commit', cwd: worktree, expect: 'deny', cmd: 'Set-Location -Path ' + q(honjin) + ' ; git commit -m x' },
  { tool: 'PowerShell', name: 'PS: -C で本陣を明示して commit', cwd: worktree, expect: 'deny', cmd: 'git -C ' + q(honjin) + ' commit -m x' },
  { tool: 'PowerShell', name: 'PS: Set-Location worktree ; git commit（誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'Set-Location ' + q(worktree) + ' ; git commit -m x' },
  { tool: 'PowerShell', name: 'PS: 本陣 cwd で git status（誤検知しない）', cwd: honjin, expect: 'allow', cmd: 'git status --short' },
  // 現行どおり: add / push は本陣の作業木を書き換えないため対象外（許可）
  { name: '本陣 cwd で git add（現行どおり許可）', cwd: honjin, expect: 'allow', cmd: 'git add -A' },
  { name: '本陣 cwd で git push（現行どおり許可）', cwd: honjin, expect: 'allow', cmd: 'git push origin HEAD' },
  { tool: 'PowerShell', name: 'PS: & git commit（呼び出し演算子・現行どおり拒否）', cwd: honjin, expect: 'deny', cmd: '& git commit -m x' },
  { tool: 'PowerShell', name: 'PS: 非 git コマンド（現行どおり許可）', cwd: honjin, expect: 'allow', cmd: 'Get-ChildItem -Force' },
]);

function toMnt(p) {
  const m = /^([A-Za-z]):[\\/](.*)$/.exec(p);
  if (!m) return p;
  return '/mnt/' + m[1].toLowerCase() + '/' + m[2].replace(/\\/g, '/');
}

test('AC-1 同値性: 空・壊れた JSON・command 無しは何も出さず exit 0（現行どおり許可）', async (t) => {
  for (const [name, stdin] of [
    ['空入力', ''], ['空白だけ', '  \n'], ['壊れた JSON', '{"cwd":'], ['null', 'null'], ['配列', '[]'],
    ['tool_input 無し', JSON.stringify({ cwd: honjin })], ['command が空', JSON.stringify({ cwd: honjin, tool_input: { command: '' } })],
    ['BOM 付きの壊れた JSON', '\u{FEFF}{'],
  ]) {
    await t.test(name, async () => {
      const result = await runHook(stdin);
      assert.equal(result.code, 0);
      assert.equal(result.stdout, '');
    });
  }
});

test('AC-1 同値性: deny 時の出力は PreToolUse の deny JSON で、理由に worktree 隔離の案内を含む', async () => {
  const result = await runHook(JSON.stringify({ cwd: honjin, tool_name: 'Bash', tool_input: { command: 'git commit -m x' } }));
  assert.equal(result.code, 0);
  const parsed = JSON.parse(result.stdout);
  assert.equal(parsed.hookSpecificOutput.permissionDecision, 'deny');
  assert.match(parsed.hookSpecificOutput.permissionDecisionReason, /git worktree add \.claude\/worktrees/);
});

test('AC-1 同値性: BOM 付きの正しい JSON も判定する', async () => {
  const result = await runHook('\u{FEFF}' + JSON.stringify({ cwd: honjin, tool_input: { command: 'git commit -m x' } }));
  assert.match(result.stdout, /"deny"/);
});

// ---------------------------------------------------------------------------
// AC-2: パス / cwd の扱い（現行と同値）
// ---------------------------------------------------------------------------
const rel = path.relative(worktree, honjin);
runCases('AC-2 パス/cwd', [
  { name: '大小文字: git COMMIT も拒否（判定は大小文字を区別しない）', cwd: honjin, expect: 'deny', cmd: 'GIT COMMIT -m x' },
  { name: '大小文字: cwd を大文字にした本陣も本陣', cwd: honjin.toUpperCase(), expect: 'deny', winOnly: true, cmd: 'git commit -m x' },
  { name: '大小文字: cwd を小文字にした worktree は worktree', cwd: worktree.toLowerCase(), expect: 'allow', winOnly: true, cmd: 'git commit -m x' },
  { name: '区切り: / 区切りの本陣 cwd', cwd: honjin.replace(/\\/g, '/'), expect: 'deny', winOnly: true, cmd: 'git commit -m x' },
  { name: '末尾区切り: 本陣 cwd の末尾に区切り', cwd: honjin + path.sep, expect: 'deny', cmd: 'git commit -m x' },
  { name: '末尾区切り: worktree cwd の末尾に区切り', cwd: worktree + path.sep, expect: 'allow', cmd: 'git commit -m x' },
  { name: '/mnt: 大文字ドライブ・末尾スラッシュの /mnt 形式でも本陣', cwd: worktree, expect: 'deny', winOnly: true, cmd: 'wsl -- git -C ' + toMnt(honjin).replace(/^\/mnt\/(\w)/, (s, d) => '/mnt/' + d.toUpperCase()) + '/ commit -m x' },
  { name: '/mnt: worktree を /mnt 形式で指せば許可', cwd: honjin, expect: 'allow', winOnly: true, cmd: 'wsl -- git -C ' + toMnt(worktree) + ' commit -m x' },
  { name: 'WSL ネイティブ: /home/... は本陣とみなさない', cwd: honjin, expect: 'allow', cmd: 'wsl -- git -C /home/kenta/mannschaft commit -m x' },
  { name: 'WSL: -C 無しの wsl 経由は判定不能で許可', cwd: honjin, expect: 'allow', cmd: 'wsl -- git commit -m x' },
  { name: '相対: worktree から ../本陣 へ cd して commit', cwd: worktree, expect: 'deny', cmd: 'cd ' + rel + ' && git commit -m x' },
  { name: '相対: 本陣から ../worktree へ cd して commit', cwd: honjin, expect: 'allow', cmd: 'cd ' + path.relative(honjin, worktree) + ' && git commit -m x' },
  { name: '相対: -C の相対パスはペイロード cwd 起点', cwd: root, expect: 'deny', cmd: 'git -C honjin commit -m x' },
  { name: '相対: -C の相対パスで worktree を指せば許可', cwd: root, expect: 'allow', cmd: 'git -C honjin-wt commit -m x' },
  { name: '優先: 本陣 cwd でも -C worktree が優先', cwd: honjin, expect: 'allow', cmd: 'git -C ' + q(worktree) + ' reset --hard' },
  { name: '優先: --git-dir で本陣を指せば拒否', cwd: worktree, expect: 'deny', cmd: 'git --git-dir=' + path.join(honjin, '.git') + ' commit -m x' },
  { name: '優先: --git-dir で worktree の git-dir を指せば許可', cwd: honjin, expect: 'allow', cmd: 'git --git-dir=' + path.join(honjin, '.git', 'worktrees', 'honjin-wt') + ' commit -m x' },
  { name: '優先: -C と --git-dir が両方あれば -C を採る（現行どおり）', cwd: honjin, expect: 'allow', cmd: 'git -C ' + q(worktree) + ' --git-dir=' + path.join(honjin, '.git') + ' commit -m x' },
  { tool: 'PowerShell', name: 'Set-Location -LiteralPath 本陣 ; git commit', cwd: worktree, expect: 'deny', cmd: 'Set-Location -LiteralPath ' + q(honjin) + ' ; git commit -m x' },
  { tool: 'PowerShell', name: 'Set-Location -LiteralPath worktree ; git commit', cwd: honjin, expect: 'allow', cmd: 'Set-Location -LiteralPath ' + q(worktree) + ' ; git commit -m x' },
  { name: 'chdir 本陣 && git commit', cwd: worktree, expect: 'deny', cmd: 'chdir ' + q(honjin) + ' && git commit -m x' },
  { name: 'chdir worktree && git commit', cwd: honjin, expect: 'allow', cmd: 'chdir ' + q(worktree) + ' && git commit -m x' },
  { name: 'wsl 経由の cd は追跡しない（Windows cwd の本陣で判定）', cwd: honjin, expect: 'deny', cmd: 'wsl -- cd /tmp ; git commit -m x' },
]);

// ---------------------------------------------------------------------------
// AC-3: 追加保護（仕様変更）。Bash / PowerShell × 本陣=拒否 / worktree=許可 の対
// ---------------------------------------------------------------------------
const ac3 = [];
function pair(name, honjinCase, worktreeCase) {
  for (const tool of ['Bash', 'PowerShell']) {
    ac3.push({ tool, name: name + '（本陣=拒否）', expect: 'deny', ...honjinCase });
    ac3.push({ tool, name: name + '（worktree=許可）', expect: 'allow', ...worktreeCase });
  }
}
pair('git.exe commit', { cwd: honjin, cmd: 'git.exe commit -m x' }, { cwd: worktree, cmd: 'git.exe commit -m x' });
pair('"git" commit', { cwd: honjin, cmd: '"git" commit -m x' }, { cwd: worktree, cmd: '"git" commit -m x' });
pair("'git' commit", { cwd: honjin, cmd: "'git' commit -m x" }, { cwd: worktree, cmd: "'git' commit -m x" });
pair('& "git.exe" commit', { cwd: honjin, cmd: '& "git.exe" commit -m x' }, { cwd: worktree, cmd: '& "git.exe" commit -m x' });
pair('& "C:\\Program Files\\Git\\cmd\\git.exe" reset', { cwd: honjin, cmd: '& "C:\\Program Files\\Git\\cmd\\git.exe" reset --hard' }, { cwd: worktree, cmd: '& "C:\\Program Files\\Git\\cmd\\git.exe" reset --hard' });
pair('単独 |: 前段の git -C worktree に後段の commit が隠れない',
  { cwd: honjin, cmd: 'git -C ' + q(worktree) + ' status | git commit -m x' },
  { cwd: worktree, cmd: 'git -C ' + q(honjin) + ' status | git commit -m x' });
pair('単独 |: 前段の .claude/worktrees 文字列で後段が許可されない',
  { cwd: honjin, cmd: 'ls .claude/worktrees | git commit -m x' },
  { cwd: worktree, cmd: 'echo x | git commit -m x' });
pair('空白入り引用パスの -C',
  { cwd: spaced.worktree, cmd: 'git -C ' + q(spaced.honjin) + ' commit -m x' },
  { cwd: spaced.honjin, cmd: 'git -C ' + q(spaced.worktree) + ' commit -m x' });
pair("空白入り ' 引用パスの -C",
  { cwd: spaced.worktree, cmd: "git -C '" + spaced.honjin + "' reset --hard" },
  { cwd: spaced.honjin, cmd: "git -C '" + spaced.worktree + "' reset --hard" });
pair('空白入り引用パスの --git-dir=',
  { cwd: spaced.worktree, cmd: 'git --git-dir=' + q(path.join(spaced.honjin, '.git')) + ' commit -m x' },
  { cwd: spaced.honjin, cmd: 'git --git-dir=' + q(path.join(spaced.honjin, '.git', 'worktrees', 'hon jin-wt')) + ' commit -m x' });
pair('空白区切りの --git-dir <path>',
  { cwd: spaced.worktree, cmd: 'git --git-dir ' + q(path.join(spaced.honjin, '.git')) + ' commit -m x' },
  { cwd: spaced.honjin, cmd: 'git --git-dir ' + q(path.join(spaced.honjin, '.git', 'worktrees', 'hon jin-wt')) + ' commit -m x' });
pair('git -c key=value は -C と取り違えない',
  { cwd: honjin, cmd: 'git -c user.name=x commit -m x' },
  { cwd: worktree, cmd: 'git -c user.name=x commit -m x' });
pair('改行区切り: cd の後の改行で後段が飲み込まれない',
  { cwd: worktree, cmd: 'cd ' + q(honjin) + '\ngit commit -m x' },
  { cwd: honjin, cmd: 'cd ' + q(worktree) + '\ngit commit -m x' });
pair('パイプ内の cd で後段の commit の cwd は変わらない',
  { cwd: honjin, cmd: 'cd ' + q(worktree) + ' | git commit -m x' },
  { cwd: worktree, cmd: 'cd ' + q(worktree) + ' | git commit -m x' });
// Bash: パイプ内の cd はサブシェルに閉じ、パイプ外の後続文へ漏れない（#5230 Codex 検分 P2 の回帰）
ac3.push({ tool: 'Bash', name: 'Bash: パイプ内の cd 本陣は後続文へ漏れない（worktree の commit を拒否しない）', cwd: worktree, expect: 'allow', cmd: 'cd ' + q(honjin) + ' | true; git commit -m x' });
ac3.push({ tool: 'Bash', name: 'Bash: パイプ内の cd 本陣は && の後続へも漏れない', cwd: worktree, expect: 'allow', cmd: 'cd ' + q(honjin) + ' | cat && git commit -m x' });
ac3.push({ tool: 'Bash', name: 'Bash: パイプ内の cd worktree で本陣 cwd の後続 commit は拒否のまま', cwd: honjin, expect: 'deny', cmd: 'cd ' + q(worktree) + ' | true; git commit -m x' });
ac3.push({ tool: 'Bash', name: 'Bash: パイプ外の cd 本陣は従来どおり後続へ効く', cwd: worktree, expect: 'deny', cmd: 'cd ' + q(honjin) + ' && echo a | true; git commit -m x' });
// Bash: パイプ末尾の cd は lastpipe で親シェルに効きうるため旧・新の両方を候補に残す（#5230 再検分 P2 の回帰）
ac3.push({ tool: 'Bash', name: 'Bash: パイプ末尾の cd 本陣の後の git commit は拒否（lastpipe）', cwd: worktree, expect: 'deny', cmd: 'echo a | cd ' + q(honjin) + '; git commit -m x' });
ac3.push({ tool: 'Bash', name: 'Bash: パイプ末尾の cd worktree でも旧 cwd 本陣を候補に残す', cwd: honjin, expect: 'deny', cmd: 'echo a | cd ' + q(worktree) + '; git commit -m x' });
ac3.push({ tool: 'Bash', name: 'Bash: パイプ末尾の cd が worktree 同士なら許可', cwd: worktree, expect: 'allow', cmd: 'echo a | cd ' + q(worktree) + '; git commit -m x' });
ac3.push({ tool: 'Bash', name: 'Bash: パイプ中間の cd 本陣は後続へ漏れない', cwd: worktree, expect: 'allow', cmd: 'echo a | cd ' + q(honjin) + ' | cat; git commit -m x' });
// パイプ直後の継続改行（#5230 再検分 P2 の回帰）
ac3.push({ tool: 'Bash', name: 'Bash: | の直後の改行はパイプ継続（中間 cd 本陣は漏れない）', cwd: worktree, expect: 'allow', cmd: 'cd ' + q(honjin) + ' |\ncat; git commit -m x' });
ac3.push({ tool: 'Bash', name: 'Bash: | と空白の後の改行もパイプ継続（末尾 cd 本陣は候補に残す）', cwd: worktree, expect: 'deny', cmd: 'echo a |  \ncd ' + q(honjin) + '; git commit -m x' });
ac3.push({ tool: 'Bash', name: 'Bash: | の直後の改行の後の git commit も判定する', cwd: honjin, expect: 'deny', cmd: 'echo a |\ngit commit -m x' });
// PowerShell: Set-Location はパイプライン内でも場所を変えうるため、旧・新の両方を候補に残す（現行の安全側を固定）
ac3.push({ tool: 'PowerShell', name: 'PS: パイプ内の Set-Location 本陣は後続文で本陣として扱う', cwd: worktree, expect: 'deny', cmd: 'Set-Location ' + q(honjin) + ' | Out-Null; git commit -m x' });
ac3.push({ tool: 'PowerShell', name: 'PS: パイプ内の Set-Location worktree でも旧 cwd 本陣を候補に残す', cwd: honjin, expect: 'deny', cmd: 'Set-Location ' + q(worktree) + ' | Out-Null; git commit -m x' });
ac3.push({ tool: 'PowerShell', name: 'PS: worktree 同士のパイプ内 Set-Location は許可', cwd: worktree, expect: 'allow', cmd: 'Set-Location ' + q(worktree) + ' | Out-Null; git commit -m x' });
ac3.push({ name: 'Git Bash 形式 /c/... の本陣へ cd して commit', cwd: worktree, expect: 'deny', winOnly: true, cmd: 'cd ' + toMsys(honjin) + ' && git commit -m x' });
ac3.push({ name: 'Git Bash 形式 /c/... の worktree へ cd して commit', cwd: honjin, expect: 'allow', winOnly: true, cmd: 'cd ' + toMsys(worktree) + ' && git commit -m x' });
runCases('AC-3 追加保護（仕様変更）', ac3);

function toMsys(p) {
  const m = /^([A-Za-z]):[\\/](.*)$/.exec(p);
  return m ? '/' + m[1].toLowerCase() + '/' + m[2].replace(/\\/g, '/') : p;
}

// ---------------------------------------------------------------------------
// 部品の単体試験（プラットフォームを差し替えて OS に依らず確かめる）
// ---------------------------------------------------------------------------
test('部品: splitSegments はクォート内の区切りで分けず、; && || | 改行で分ける', () => {
  assert.deepEqual(splitSegments("a && b || c; d | e\nf 'g && h' \"i | j\"").map((s) => s.text.trim()),
    ['a', 'b', 'c', 'd', 'e', "f 'g && h' \"i | j\""]);
  assert.deepEqual(splitSegments('x | y').map((s) => s.sep), ['|', null]);
  assert.deepEqual(splitSegments("echo 'unterminated && git commit").length, 1);
  // | / && / || の直後の改行は継続であり区切りではない（直前の区切りを保持する）
  assert.deepEqual(splitSegments('a |\nb').map((s) => [s.text.trim(), s.sep]), [['a', '|'], ['b', null]]);
  assert.deepEqual(splitSegments('a | \r\n  b').map((s) => [s.text.trim(), s.sep]), [['a', '|'], ['b', null]]);
  assert.deepEqual(splitSegments('a &&\nb\nc').map((s) => [s.text.trim(), s.sep]), [['a', '&&'], ['b', '\n'], ['c', null]]);
});

test('部品: /mnt 読み替え（大小文字・末尾スラッシュ不問）と Git Bash 形式', () => {
  assert.equal(resolveWindowsPathFromWsl('/mnt/c/Claude/mannschaft'), 'C:\\Claude\\mannschaft');
  assert.equal(resolveWindowsPathFromWsl('/MNT/C/Claude/mannschaft/'), 'C:\\Claude\\mannschaft');
  assert.equal(resolveWindowsPathFromWsl('/mnt/d'), 'D:\\');
  assert.equal(resolveWindowsPathFromWsl('/home/kenta/x'), '/home/kenta/x');
  assert.equal(resolveWindowsPathFromMsys('/c/Claude/mannschaft/'), 'C:\\Claude\\mannschaft');
  assert.equal(resolveWindowsPathFromMsys('/home/kenta'), '/home/kenta');
  assert.equal(joinPath('C:\\a', '.claude/worktrees/x'), 'C:\\a\\.claude\\worktrees\\x');
  assert.equal(joinPath('/a/b', '../c'), '/a/c');
});

test('部品: isHonjinDir は Windows で WSL ネイティブパスを本陣とみなさず、rev-parse 結果を正規化して比べる', () => {
  const calls = [];
  const revParse = (dir) => { calls.push(dir); return ['C:/Claude/mannschaft/.git', 'c:\\claude\\mannschaft\\.git\\']; };
  assert.equal(isHonjinDir('/home/kenta/mannschaft', { platform: 'win32', viaWsl: true, revParse }), false);
  assert.equal(calls.length, 0, 'WSL ネイティブパスでは git を呼ばない');
  assert.equal(isHonjinDir('/mnt/c/Claude/mannschaft', { platform: 'win32', viaWsl: true, revParse }), true);
  assert.equal(calls.at(-1), 'C:\\Claude\\mannschaft');
  assert.equal(isHonjinDir('x', { platform: 'win32', revParse: () => ['C:/r/.git/worktrees/x', 'C:/r/.git'] }), false);
  assert.equal(isHonjinDir('x', { platform: 'win32', revParse: () => null }), false, '判定不能は許可');
  assert.equal(isHonjinDir('', { revParse }), false);
});

test('部品: decide のパイプ内 cd は Bash では閉じ、PowerShell と不明ツールでは旧・新の両方を候補に残す', () => {
  const honjinOnly = (dir) => (dir === '/H' ? ['/H/.git', '/H/.git'] : null);
  const cmd = 'cd /H | true; git commit -m x';
  assert.equal(decide(cmd, '/W', { platform: 'linux', revParse: honjinOnly, toolName: 'Bash' }), null);
  assert.equal(decide(cmd, '/W', { platform: 'linux', revParse: honjinOnly, toolName: 'PowerShell' }), ' git commit -m x');
  assert.equal(decide(cmd, '/W', { platform: 'linux', revParse: honjinOnly }), ' git commit -m x');
  // Bash でもパイプ末尾の cd は lastpipe を考えて旧・新の両方を候補に残す
  assert.equal(decide('true | cd /H; git commit -m x', '/W', { platform: 'linux', revParse: honjinOnly, toolName: 'Bash' }), ' git commit -m x');
  assert.equal(decide('true | cd /H | cat; git commit -m x', '/W', { platform: 'linux', revParse: honjinOnly, toolName: 'Bash' }), null);
});

test('部品: decide は git 管理外・判定不能を許可し、evaluatePayload は deny JSON を返す', () => {
  const honjinOnly = (dir) => (dir === 'H' ? ['H/.git', 'H/.git'] : null);
  assert.equal(decide('git commit -m x', 'H', { platform: 'linux', revParse: honjinOnly }), 'git commit -m x');
  assert.equal(decide('git commit -m x', 'N', { platform: 'linux', revParse: honjinOnly }), null);
  assert.equal(decide('git commit -m x', '', { platform: 'linux', revParse: honjinOnly }), null);
  const out = evaluatePayload(JSON.stringify({ cwd: 'H', tool_input: { command: 'git reset --hard' } }), { platform: 'linux', revParse: honjinOnly });
  assert.equal(JSON.parse(out).hookSpecificOutput.permissionDecision, 'deny');
});
