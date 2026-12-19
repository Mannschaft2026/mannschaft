import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { chmodSync, mkdtempSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';

const script = readFileSync(new URL('../backend-loop.sh', import.meta.url), 'utf8');
const gitPath = execFileSync('which', ['git'], { encoding: 'utf8' }).trim();

function git(cwd, ...args) {
  return execFileSync(gitPath, args, { cwd, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
}

async function until(predicate, message, timeout = 9000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    if (predicate()) return;
    await delay(50);
  }
  assert.fail(message);
}

function contents(path) {
  try { return readFileSync(path, 'utf8'); } catch (error) {
    if (error.code === 'ENOENT') return '';
    throw error;
  }
}

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'backend-loop-test-'));
  const home = join(root, 'home');
  const windows = join(root, 'windows');
  const remote = join(root, 'remote.git');
  const seed = join(root, 'seed');
  const repo = join(home, 'mannschaft');
  const backend = join(repo, 'backend');
  const log = join(windows, 'logs', 'backend-loop.log');
  const bin = join(root, 'bin');
  const starts = join(root, 'starts');
  const calls = join(root, 'git-calls');
  const stop = join(windows, '.stop-backend');
  const hold = join(root, 'hold-sync');
  const entered = join(root, 'sync-entered');
  mkdirSync(home, { recursive: true });
  mkdirSync(windows, { recursive: true });
  mkdirSync(bin);
  git(root, 'init', '--bare', '--initial-branch=main', remote);
  git(root, 'clone', remote, seed);
  git(seed, 'config', 'user.email', 'test@example.invalid');
  git(seed, 'config', 'user.name', 'Test');
  writeFileSync(join(seed, 'version'), 'first\n');
  mkdirSync(join(seed, 'backend'));
  writeFileSync(join(seed, 'backend', 'gradlew'), `#!/bin/sh\n${gitPath} rev-parse HEAD >> "$STARTS"\nwhile [ ! -f "$STOP" ]; do sleep 0.05; done\n`, { mode: 0o644 });
  git(seed, 'add', 'version', 'backend/gradlew');
  git(seed, 'commit', '-m', 'first');
  git(seed, 'push', '-u', 'origin', 'main');
  git(root, 'clone', remote, repo);
  git(repo, 'config', 'user.email', 'test@example.invalid');
  git(repo, 'config', 'user.name', 'Test');
  chmodSync(join(backend, 'gradlew'), 0o755);
  writeFileSync(join(bin, 'git'), `#!/bin/sh\nprintf '%s\\n' "$*" >> "$CALLS"\ncase "$1" in fetch|pull) if [ -f "$HOLD" ]; then touch "$ENTERED"; while [ -f "$HOLD" ]; do sleep 0.05; done; fi ;; esac\nexec ${gitPath} "$@"\n`, { mode: 0o755 });
  const isolatedScript = join(root, 'backend-loop.sh');
  writeFileSync(isolatedScript, script.replaceAll('/home/kenta', home).replaceAll('/mnt/c/Claude/mannschaft', windows).replaceAll('sleep 5', 'sleep 0.2'));
  let child;
  t.after(async () => {
    if (child && child.exitCode === null && child.signalCode === null) {
      writeFileSync(stop, 'stop');
      await Promise.race([new Promise(resolveExit => child.once('exit', resolveExit)), delay(1500)]);
      if (child.exitCode === null && child.signalCode === null) {
        process.kill(-child.pid, 'SIGKILL');
        await new Promise(resolveExit => child.once('exit', resolveExit));
      }
    }
    rmSync(root, { recursive: true, force: true });
  });
  return {
    root, remote, seed, repo, backend, log, starts, calls, stop, hold, entered,
    start() {
      child = spawn('bash', [isolatedScript], {
        detached: true,
        env: { ...process.env, PATH: `${bin}:${process.env.PATH}`, STARTS: starts, CALLS: calls, STOP: stop, HOLD: hold, ENTERED: entered },
        stdio: 'ignore',
      });
      return child;
    },
    advance() {
      writeFileSync(join(seed, 'version'), 'second\n');
      git(seed, 'commit', '-am', 'second');
      git(seed, 'push');
      return git(seed, 'rev-parse', 'HEAD');
    },
  };
}

async function attemptedSync(f) {
  await until(() => contents(f.starts) !== '' || contents(f.log).includes('sync failed:'), '同期失敗または起動を観測できなかった');
}

async function stopAndWait(f, child) {
  writeFileSync(f.stop, 'stop');
  await until(() => child.exitCode !== null || child.signalCode !== null, '停止フラグで終了しなかった', 7500);
  assert.equal(child.exitCode, 0);
}

test('fast-forward 後の最新 SHA で起動し停止する', { timeout: 12000 }, async t => {
  const f = fixture(t);
  const expected = f.advance();
  assert.match(git(f.repo, 'ls-files', '--stage', 'backend/gradlew'), /^100644 /);
  assert.match(git(f.repo, 'status', '--porcelain', 'backend/gradlew'), /^M backend\/gradlew/);
  const child = f.start();
  await until(() => contents(f.starts).trim() !== '', '起動しなかった');
  assert.deepEqual(contents(f.starts).trim().split('\n'), [expected]);
  assert.ok(contents(f.log).includes(expected), '起動 SHA がログに記録されなかった');
  await stopAndWait(f, child);
});

test('fetch 失敗中は旧版を起動せず、復旧後に最新版を起動する', { timeout: 18000 }, async t => {
  const f = fixture(t);
  const expected = f.advance();
  renameSync(f.remote, `${f.remote}.offline`);
  const child = f.start();
  await attemptedSync(f);
  assert.equal(contents(f.starts), '', '同期失敗時に旧版が起動した');
  renameSync(`${f.remote}.offline`, f.remote);
  await until(() => contents(f.starts).trim() !== '', '復旧後に起動しなかった', 10000);
  assert.deepEqual(contents(f.starts).trim().split('\n'), [expected]);
  await stopAndWait(f, child);
});

for (const scenario of ['diverged', 'ahead', 'other-branch']) {
  test(`${scenario} では起動せず停止できる`, { timeout: 12000 }, async t => {
    const f = fixture(t);
    if (scenario === 'other-branch') {
      git(f.repo, 'checkout', '-b', 'other');
    } else {
      writeFileSync(join(f.repo, 'local'), 'local\n');
      git(f.repo, 'add', 'local');
      git(f.repo, 'commit', '-m', 'local');
      if (scenario === 'diverged') f.advance();
    }
    const child = f.start();
    await attemptedSync(f);
    assert.equal(contents(f.starts), '', `${scenario} で起動した`);
    await stopAndWait(f, child);
    assert.equal(contents(f.starts), '', `${scenario} の停止後に起動した`);
  });
}


test('未コミットの競合変更を保持し、同期できない場合は起動しない', { timeout: 12000 }, async t => {
  const f = fixture(t);
  f.advance();
  writeFileSync(join(f.repo, 'version'), 'local changes\n');
  const child = f.start();
  await attemptedSync(f);
  assert.equal(contents(join(f.repo, 'version')), 'local changes\n');
  assert.equal(contents(f.starts), '', '未コミット変更があるまま旧版を起動した');
  await stopAndWait(f, child);
  assert.equal(contents(f.starts), '', '停止後に起動した');
});

test('同期中の停止要求を受けたら同期完了後に起動せず終了する', { timeout: 12000 }, async t => {
  const f = fixture(t);
  f.advance();
  writeFileSync(f.hold, 'hold');
  const child = f.start();
  await until(() => { try { readFileSync(f.entered); return true; } catch { return false; } }, '同期が開始されなかった');
  writeFileSync(f.stop, 'stop');
  rmSync(f.hold);
  await until(() => child.exitCode !== null || child.signalCode !== null, '同期後に停止しなかった', 7500);
  assert.equal(child.exitCode, 0);
  assert.equal(contents(f.starts), '', '停止要求後に起動した');
});
