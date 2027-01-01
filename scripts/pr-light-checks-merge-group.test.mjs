import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { delimiter, dirname, join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

// PR 軽量検査（.github/workflows/pr-light-checks.yml）を merge queue（merge_group）でも走らせる（CMP-261207-0917）。
// 経緯: on: pull_request だけだったため、PR 単独ではどちらも緑の2 PR（FE ページ棚卸し #5407 と、ページを足した #5176）が
// 合わさった main で docs/features/early_release/scripts/test_page_inventory.py が赤になった（#5440 で修正）。
// ここでは YAML の静的検査に加え、merge_group の SHA を使う step の run: 本体を一時 git リポジトリで実際に実行し、
// 出力値（走査範囲・lockfile 変更の有無・base の lockfile の取り出し元）を固定する。

const repository = fileURLToPath(new URL('../', import.meta.url));
const WORKFLOW = '.github/workflows/pr-light-checks.yml';
const text = readFileSync(join(repository, WORKFLOW), 'utf8').replace(/\r\n/g, '\n');
const lines = text.split('\n');

function topLevelBlock(key) {
  const start = lines.findIndex((line) => line === `${key}:` || line.startsWith(`${key}: `));
  assert.ok(start >= 0, `トップレベルの ${key}: が無い`);
  const block = [];
  for (const line of lines.slice(start + 1)) {
    if (/^[^\s#]/.test(line)) break;
    block.push(line);
  }
  return block;
}

/** steps のうち、指定行（`        id: X` や `      - name: "X"`）を含む step の行を返す。 */
function stepBlock(marker) {
  const at = lines.indexOf(marker);
  assert.ok(at >= 0, `step が無い: ${marker}`);
  let start = at;
  while (!lines[start].startsWith('      - ')) start -= 1;
  let end = lines.findIndex((line, index) => index > start && (line.startsWith('      - ') || /^ {0,4}[^\s#]/.test(line)));
  if (end < 0) end = lines.length;
  return lines.slice(start, end);
}

/** step の run: | 本体（字下げを外す）。${{ }} が残っていれば Actions 上と食い違うので拒否する。 */
function runBody(marker) {
  const block = stepBlock(marker);
  const runLine = block.indexOf('        run: |');
  assert.ok(runLine >= 0, `${marker} に run: | が無い`);
  const body = [];
  for (const line of block.slice(runLine + 1)) {
    if (line.trim() !== '' && !line.startsWith('          ')) break;
    body.push(line.slice(10));
  }
  const script = body.join('\n').replace(/\s+$/, '') + '\n';
  assert.doesNotMatch(script, /\$\{\{/, `${marker} の run: 本体に \${{ }} が残っている（env 経由で渡すこと）`);
  return script;
}

function stepIfs() {
  return lines.filter((line) => /^ {8}if: /.test(line)).map((line) => line.trim());
}

test('on: に pull_request と merge_group（types: [checks_requested]）がある', () => {
  const on = topLevelBlock('on');
  assert.ok(on.includes('  pull_request:'), 'on.pull_request が消えている');
  const index = on.indexOf('  merge_group:');
  assert.ok(index >= 0, 'on.merge_group が無い');
  assert.equal(on[index + 1].trim(), 'types: [checks_requested]');
});

test('check 名「PR 軽量検査」と「Secret Scan (gitleaks)」のジョブは各1つだけで、job-level if を持たない（merge_group でも同名で報告される）', () => {
  const jobs = topLevelBlock('jobs');
  assert.deepEqual(jobs.filter((line) => /^ {2}[^\s#]/.test(line)), ['  light-checks:', '  secret-scan:']);
  assert.equal(jobs.filter((line) => line === '    name: PR 軽量検査').length, 1);
  // 必須チェック（main Ruleset の required status checks）に登録した名前。改名すると全 PR が恒久ブロックされる。
  assert.equal(jobs.filter((line) => line === '    name: Secret Scan (gitleaks)').length, 1);
  assert.equal(jobs.filter((line) => /^ {4}if:/.test(line)).length, 0, 'job-level if は skipped の check を生む');
});

test('gitleaks の step はすべて独立ジョブ secret-scan にあり、PR 軽量検査ジョブには残っていない（必須チェック化。2026-12-16）', () => {
  const jobs = topLevelBlock('jobs');
  const split = jobs.indexOf('  secret-scan:');
  assert.ok(split > 0);
  const light = jobs.slice(0, split).join('\n');
  const scan = jobs.slice(split).join('\n');
  assert.doesNotMatch(light, /gitleaks detect/);
  assert.doesNotMatch(light, /name: "\[gitleaks\]/);
  for (const marker of ['[gitleaks] バイナリを取得', '[gitleaks] 秘密情報スキャンの実Git回帰試験', '[gitleaks] 走査範囲を決定（ベース〜HEAD 差分）', '[gitleaks] 実行（差分スキャン・ログに秘密を出力しない）', '[gitleaks] スキャンレポートをアップロード']) {
    assert.ok(scan.includes(`      - name: "${marker}"`), marker);
  }
  assert.match(scan, /uses: actions\/checkout@v4\n {8}with:\n {10}fetch-depth: 0/);
});

test('PR は番号と head SHA で分離し、merge_group は github.ref を使う。後着の旧 run も別の検査を止めない', () => {
  const group = topLevelBlock('concurrency').find((line) => line.trim().startsWith('group:'));
  assert.equal(group.trim(), "group: pr-light-checks-${{ github.event_name == 'pull_request' && format('{0}-{1}', github.event.pull_request.number, github.event.pull_request.head.sha) || github.ref }}");
  assert.ok(topLevelBlock('concurrency').some((line) => line.trim() === 'cancel-in-progress: false'));
});

test('main 向け判定は github.base_ref 直参照をやめ、merge_group の base_ref（refs/heads/main）でも真になる', () => {
  const env = topLevelBlock('jobs').find((line) => line.trim().startsWith('TARGETS_MAIN:'));
  assert.ok(env, 'ジョブの env に TARGETS_MAIN が無い');
  assert.match(env, /github\.event_name == 'merge_group' && github\.event\.merge_group\.base_ref == 'refs\/heads\/main'/);
  assert.match(env, /github\.event_name == 'pull_request' && github\.base_ref == 'main'/);
  const ifs = stepIfs();
  assert.ok(ifs.length > 0);
  for (const line of ifs) {
    assert.doesNotMatch(line, /github\.base_ref/, `step の if が github.base_ref を直接見ている（merge_group では空になり skip で緑に化ける）: ${line}`);
  }
  // 軽量検査に残る main 限定 step は従来の18件と、閉鎖先直書きリンクの凍結台帳1件・範囲外の言及の凍結台帳1件と
  // その構文解析の依存の導入1件（陣 A4-7 T9）。
  // 範囲内画面→API 検査は Compile & Test へ移り、そちらで常時実行を検証する。
  const mainChecks = ifs.filter((line) => !line.includes("github.run_attempt") && line.includes("env.TARGETS_MAIN == 'true'"));
  assert.equal(mainChecks.length, 21);
  assert.ok(mainChecks.every((line) => line.includes("env.STALE_PR != 'true'")));
  // 秘密情報スキャンは従来どおり全イベントで走る
  for (const marker of ['        id: range', '        id: gitleaks']) {
    assert.ok(stepBlock(marker).includes('        if: ${{ !cancelled() }}'), marker);
  }
});

// ---------------------------------------------------------------------------
// run: 本体の実行
// ---------------------------------------------------------------------------

function git(cwd, ...args) {
  const result = spawnSync('git', args, { cwd, encoding: 'utf8' });
  if (result.status !== 0) throw new Error(`git ${args.join(' ')} が失敗: ${result.stderr}`);
  return result.stdout.trim();
}

function put(root, path, content) {
  const full = join(root, path);
  mkdirSync(dirname(full), { recursive: true });
  writeFileSync(full, content);
}

function commit(root, message) {
  git(root, 'add', '-A');
  git(root, 'commit', '-q', '--allow-empty', '-m', message);
  return git(root, 'rev-parse', 'HEAD');
}

/** main（base）と、その上の merge_group 合成コミット相当（head）を持つ一時リポジトリ。 */
function makeRepo(t, { changeLockfile }) {
  const root = mkdtempSync(join(tmpdir(), 'mannschaft-light-checks-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  git(root, 'init', '-q', '-b', 'main');
  git(root, 'config', 'user.email', 'test@example.invalid');
  git(root, 'config', 'user.name', 'test');
  put(root, 'frontend/package-lock.json', '{"packages":{}}\n');
  put(root, 'README.md', 'root\n');
  const base = commit(root, 'base');
  if (changeLockfile) put(root, 'frontend/package-lock.json', '{"packages":{"x":{}}}\n');
  else put(root, 'README.md', 'changed\n');
  const head = commit(root, 'entry');
  return { root, base, head };
}

function runStep(t, root, script, env) {
  const output = join(mkdtempSync(join(tmpdir(), 'mannschaft-light-out-')), 'out');
  t.after(() => rmSync(dirname(output), { recursive: true, force: true }));
  writeFileSync(output, '');
  const result = spawnSync('bash', ['-c', script], { cwd: root, encoding: 'utf8', env: { PATH: process.env.PATH, HOME: process.env.HOME, GITHUB_OUTPUT: output, ...env } });
  const values = Object.fromEntries(readFileSync(output, 'utf8').split('\n').filter(Boolean).map((line) => line.split(/=(.*)/s).slice(0, 2)));
  return { status: result.status, stdout: result.stdout, stderr: result.stderr, values };
}

test('gitleaks の走査範囲: merge_group は merge_group.base_sha..head_sha、pull_request は PR の base..head（env 経由）', (t) => {
  const block = stepBlock('        id: range').join('\n');
  assert.match(block, /github\.event_name == 'merge_group' && github\.event\.merge_group\.base_sha \|\| github\.event\.pull_request\.base\.sha/);
  assert.match(block, /github\.event_name == 'merge_group' && github\.event\.merge_group\.head_sha \|\| github\.event\.pull_request\.head\.sha/);
  const script = runBody('        id: range');
  const { root, base, head } = makeRepo(t, { changeLockfile: false });
  for (const event of ['merge_group', 'pull_request']) {
    const ok = runStep(t, root, script, { EVENT_NAME: event, BASE_SHA: base, HEAD_SHA: head });
    assert.equal(ok.status, 0, ok.stderr);
    assert.equal(ok.values.log_opts, `${base}..${head}`);
  }
  // SHA が空・不正なら範囲を作らず赤にする（空範囲で緑に化けない）
  for (const env of [{ BASE_SHA: '', HEAD_SHA: head }, { BASE_SHA: base, HEAD_SHA: '' }, { BASE_SHA: 'main', HEAD_SHA: head }]) {
    const ng = runStep(t, root, script, { EVENT_NAME: 'merge_group', ...env });
    assert.notEqual(ng.status, 0, JSON.stringify(env));
    assert.equal(ng.values.log_opts, undefined);
  }
  // 想定外のイベントも赤
  assert.notEqual(runStep(t, root, script, { EVENT_NAME: 'push', BASE_SHA: base, HEAD_SHA: head }).status, 0);
});

test('lockfile 変更判定: merge_group はこのエントリ自身の差分（base_sha..HEAD）で判定し、base の lockfile も base_sha から取る', (t) => {
  const script = runBody('        id: lockfile_detect');
  const changed = makeRepo(t, { changeLockfile: true });
  const result = runStep(t, changed.root, script, { EVENT_NAME: 'merge_group', BASE_REF: '', MERGE_GROUP_BASE_SHA: changed.base });
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.values.changed, 'true');
  assert.equal(result.values.base_lock_rev, changed.base);
  const unchanged = makeRepo(t, { changeLockfile: false });
  const none = runStep(t, unchanged.root, script, { EVENT_NAME: 'merge_group', BASE_REF: '', MERGE_GROUP_BASE_SHA: unchanged.base });
  assert.equal(none.status, 0, none.stderr);
  assert.equal(none.values.changed, 'false');
  // base_sha が空・存在しない SHA なら「変更なし」に化けさせず赤にする
  for (const sha of ['', '0123456789abcdef0123456789abcdef01234567']) {
    const ng = runStep(t, changed.root, script, { EVENT_NAME: 'merge_group', BASE_REF: '', MERGE_GROUP_BASE_SHA: sha });
    assert.notEqual(ng.status, 0, sha);
    assert.equal(ng.values.changed, undefined);
  }
});

test('lockfile 変更判定: pull_request は従来どおり origin/<base_ref> との merge-base で判定する', (t) => {
  const { root, base } = makeRepo(t, { changeLockfile: true });
  git(root, 'update-ref', 'refs/remotes/origin/main', base);
  const result = runStep(t, root, runBody('        id: lockfile_detect'), { EVENT_NAME: 'pull_request', BASE_REF: 'main', MERGE_GROUP_BASE_SHA: '' });
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.values.changed, 'true');
  assert.equal(result.values.base_lock_rev, 'origin/main');
});

test('base の lockfile 取り出しと ALLOW_LOCKFILE_SHRINK のラベル取得は merge_group でも動く', () => {
  const extract = runBody('      - name: "[lockfile] base の lockfile を取り出す"');
  assert.match(extract, /git show "\$\{BASE_LOCK_REV\}:frontend\/package-lock\.json"/);
  assert.match(stepBlock('      - name: "[lockfile] base の lockfile を取り出す"').join('\n'), /BASE_LOCK_REV: \$\{\{ steps\.lockfile_detect\.outputs\.base_lock_rev \}\}/);
  const shrink = stepBlock('      - name: "[lockfile] プラットフォーム固有依存が base より減っていないか"').join('\n');
  assert.match(shrink, /MERGE_GROUP_HEAD_REF: \$\{\{ github\.event\.merge_group\.head_ref \}\}/);
  assert.match(shrink, /gh-readonly-queue/);
});

test('merge_group の head_ref から PR 番号を取り出す（取れなければ赤）', (t) => {
  const block = runBody('      - name: "[lockfile] プラットフォーム固有依存が base より減っていないか"');
  // 番号の取り出し部分だけを実行する（gh api 以降は実行しない）
  const parse = block.split('\n').filter((line, index, all) => index < all.findIndex((l) => l.includes('gh api'))).join('\n') + '\necho "pr=${PR_NUMBER}" >> "$GITHUB_OUTPUT"\n';
  const root = mkdtempSync(join(tmpdir(), 'mannschaft-light-pr-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const ok = runStep(t, root, parse, { EVENT_NAME: 'merge_group', PR_NUMBER: '', MERGE_GROUP_HEAD_REF: `refs/heads/gh-readonly-queue/main/pr-5392-${'a'.repeat(40)}` });
  assert.equal(ok.status, 0, ok.stderr);
  assert.equal(ok.values.pr, '5392');
  const pr = runStep(t, root, parse, { EVENT_NAME: 'pull_request', PR_NUMBER: '77', MERGE_GROUP_HEAD_REF: '' });
  assert.equal(pr.values.pr, '77');
  assert.notEqual(runStep(t, root, parse, { EVENT_NAME: 'merge_group', PR_NUMBER: '', MERGE_GROUP_HEAD_REF: 'refs/heads/main' }).status, 0);
});

test('新試験が PR 軽量検査の Harness に登録されている', () => {
  assert.match(text, /scripts\/pr-light-checks-merge-group\.test\.mjs/);
});

test('旧 head 判定は初回 PR の軽量検査の先頭と構文解析前だけで、必須の別ジョブには影響しない', () => {
  const jobs = topLevelBlock('jobs');
  const light = jobs.slice(0, jobs.indexOf('  secret-scan:')).join('\n');
  assert.match(light, /pull-requests: read/);
  assert.match(light, /PR_HEAD: \$\{\{ github\.event\.pull_request\.head\.sha \}\}/);
  assert.match(light, /PR_NUM: \$\{\{ github\.event\.pull_request\.number \}\}/);
  const guards = light.split('run: bash .github/scripts/check-pr-head.sh');
  assert.equal(guards.length, 3);
  assert.match(guards[0], /uses: actions\/checkout/);
  assert.match(guards[1], /scripts\/merge-queue-sweep\.test\.mjs/);
  assert.match(guards[2], /scope_out_mentions\.py --check/);
  assert.equal(stepIfs().filter((line) => line.includes("github.event_name == 'pull_request' && github.run_attempt == '1' && env.TARGETS_MAIN == 'true' && env.STALE_PR != 'true'")).length, 2);
  assert.doesNotMatch(jobs.slice(jobs.indexOf('  secret-scan:')).join('\n'), /STALE_PR|check-pr-head|needs: light-checks/);
});

test('PR の新 head が子孫だと確認できたときだけ残りを止め、旧 head は緑にしない', (t) => {
  const dir = mkdtempSync(join(tmpdir(), 'pr-head-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const head = 'a'.repeat(40);
  const next = 'b'.repeat(40);
  const envFile = join(dir, 'env');
  writeFileSync(join(dir, 'gh'), `#!/bin/sh
case "$2" in
  repos/o/r/pulls/17) echo "$CURRENT"; exit "$PR_STATUS" ;;
  repos/o/r/compare/${head}...${next}) echo "$RELATION"; exit "$COMPARE_STATUS" ;;
  *) exit 2 ;;
esac
`, { mode: 0o755 });
  function check(current, relation = 'ahead', pr = 0, compare = 0) {
    writeFileSync(envFile, '');
    const result = spawnSync('bash', [join(repository, '.github/scripts/check-pr-head.sh')], {
      encoding: 'utf8',
      env: { PATH: dir + delimiter + process.env.PATH, GITHUB_ENV: envFile, GITHUB_REPOSITORY: 'o/r',
        PR_NUM: '17', PR_HEAD: head, CURRENT: current, RELATION: relation, PR_STATUS: String(pr), COMPARE_STATUS: String(compare) },
    });
    return [result.status, readFileSync(envFile, 'utf8').trim()];
  }
  assert.deepEqual(check(next), [1, 'STALE_PR=true']);
  for (const args of [[head], [''], ['invalid'], [next, 'behind'], [next, 'diverged'], [next, 'identical'],
    [next, 'ahead', 1], [next, 'ahead', 0, 1]]) {
    assert.deepEqual(check(...args), [0, ''], JSON.stringify(args));
  }
});
