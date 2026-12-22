// セッション連絡板の受け入れテスト。正本: docs/development/session-board-plan.md §3・§5。
// origin は実際のローカル bare リポジトリ。runner の差し替えは通信失敗・応答喪失・競合タイミングの再現だけに使う。
import test from 'node:test';
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { mkdtemp, mkdir, readFile, rename, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { REF, SessionBoard, git } from './session-board.mjs';

const CLI = fileURLToPath(new URL('./session-board.mjs', import.meta.url));
const BRANCH = 'coordination/session-board';
const BOARD_REF = `refs/heads/${BRANCH}`;
const CMP_A = 'CMP-261222-0101';
const CMP_B = 'CMP-261222-0202';
const CMP_C = 'CMP-017'; // 旧形式
const EVIDENCE = 'https://github.com/Mannschaft2026/mannschaft/issues/4022#issuecomment-1';
const KINDS = ['conflicts', 'inbox', 'outbox', 'mine'];
const HOUR = 3_600_000;
const FILE = 'frontend/app/components/shift/Table.vue';
const DIR = 'frontend/app/components/shift/';

/** 子プロセスを実行し、終了コードと出力をそのまま返す（失敗でも投げない）。 */
function run(file, args, options = {}) {
  return new Promise(resolve => {
    execFile(file, args, { maxBuffer: 64 * 1024 * 1024, windowsHide: true, ...options }, (error, stdout, stderr) => {
      resolve({ code: error ? error.code ?? -1 : 0, stdout, stderr });
    });
  });
}
/** 検証側の Git。実装の git() に依存せず、結果を独立に確かめる。 */
async function raw(cwd, ...args) {
  const { code, stdout, stderr } = await run('git', args, { cwd });
  assert.equal(code, 0, `検証用git失敗: git ${args.join(' ')}\n${stderr}`);
  return stdout.trimEnd();
}
const cli = (repo, ...args) => run(process.execPath, [CLI, ...args, '--repo', repo]);
function parseOk(result) {
  assert.equal(result.code, 0, result.stderr);
  return JSON.parse(result.stdout); // JSON 1個以外が混ざれば構文エラーになる
}
function assertCliFailure(result, label) {
  assert.equal(result.code, 1, `${label}: 終了コード1`);
  assert.equal(result.stdout, '', `${label}: stdoutは空`);
  assert.notEqual(result.stderr.trim(), '', `${label}: stderrに理由`);
}

async function fixture(t, { initialize = true } = {}) {
  const dir = await mkdtemp(join(tmpdir(), 'session-board-'));
  t.after(() => rm(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 100 }));
  const bare = join(dir, 'remote.git');
  const hooks = join(dir, 'no-hooks');
  await mkdir(hooks);
  await raw(dir, 'init', '-q', '--bare', '-b', 'main', bare);
  const make = async name => {
    const repo = join(dir, name);
    await raw(dir, 'init', '-q', '-b', 'main', repo);
    for (const [key, value] of [['user.name', '連絡板試験'], ['user.email', 'board@example.invalid'],
      ['commit.gpgsign', 'false'], ['core.autocrlf', 'false'], ['core.hooksPath', hooks]]) {
      await raw(repo, 'config', key, value);
    }
    await raw(repo, 'remote', 'add', 'origin', bare);
    return repo;
  };
  const a = await make('client-a');
  await mkdir(join(a, 'frontend', 'app', 'components', 'shift'), { recursive: true });
  await writeFile(join(a, 'README.md'), '試験用\n');
  await writeFile(join(a, 'frontend', 'app', 'components', 'shift', 'Existing.vue'), '<template />\n');
  await raw(a, 'add', '.');
  await raw(a, 'commit', '-q', '-m', '試験用main');
  await raw(a, 'push', '-q', 'origin', 'main');
  const b = await make('client-b');
  await raw(b, 'fetch', '-q', 'origin', 'main');
  await raw(b, 'reset', '-q', '--hard', 'FETCH_HEAD');
  const admin = await make('admin');

  const f = { dir, bare, a, b, board: new SessionBoard(a), boardB: new SessionBoard(b) };
  f.head = async () => (await raw(bare, 'for-each-ref', '--format=%(objectname)', BOARD_REF)) || null;
  f.show = async path => JSON.parse(await raw(bare, 'show', `${BOARD_REF}:${path}`));
  f.files = async () => (await raw(bare, 'ls-tree', '-r', '--name-only', BOARD_REF)).split('\n').filter(Boolean);
  f.claims = async () => Promise.all((await f.files()).filter(p => p.startsWith('claims/')).map(f.show));
  /** 他者の更新や壊れたデータを、実装を通さず連絡板ブランチへ直接 commit する。null は削除。 */
  f.commit = async changes => {
    if (await f.head()) {
      await raw(admin, 'fetch', '-q', 'origin', BOARD_REF);
      await raw(admin, 'checkout', '-q', '-f', '-B', 'seed', 'FETCH_HEAD');
    } else {
      await raw(admin, 'checkout', '-q', '--orphan', 'seed');
    }
    for (const [path, value] of Object.entries(changes)) {
      const target = join(admin, ...path.split('/'));
      if (value === null) { await rm(target); continue; }
      await mkdir(dirname(target), { recursive: true });
      await writeFile(target, typeof value === 'string' ? value : `${JSON.stringify(value, null, 2)}\n`);
    }
    await raw(admin, 'add', '-A');
    await raw(admin, 'commit', '-q', '-m', '他者の更新');
    await raw(admin, 'push', '-q', 'origin', `HEAD:${BOARD_REF}`);
    return f.head();
  };
  if (initialize) await f.board.init();
  return f;
}

/** §3.2 の担当。 */
function claimDoc({ cmp = CMP_B, owner = randomUUID(), paths = [FILE], summary = '他者の作業', overdue = false } = {}) {
  const now = Date.now();
  return {
    id: `C-${randomUUID()}`, cmp, owner, paths, summary,
    claimedAt: new Date(now - 48 * HOUR).toISOString(),
    reviewAt: new Date(now + (overdue ? -24 : 24) * HOUR).toISOString(),
  };
}
const claimFiles = docs => Object.fromEntries(docs.map(doc => [`claims/${doc.id}.json`, doc]));
const claim = (board, owner, paths, extra = {}) =>
  board.mutate('claim', { cmp: CMP_A, owner, paths, summary: '試験の作業', ...extra });
const ask = (board, owner, extra = {}) =>
  board.mutate('request', { cmp: CMP_A, owner, to: CMP_B, text: 'APIの引渡しをお願いします', ...extra });
/** 拒否され、かつ連絡板が一切変わらないこと。 */
async function refused(f, operation, label, check) {
  operation.catch(() => {}); // 通信前に拒否されても、下の照合より先に未処理の拒否とみなされないようにする
  const before = await f.head();
  await assert.rejects(operation, check, label);
  assert.equal(await f.head(), before, `${label}: 連絡板は不変`);
}
/** 相手の CMP と該当パス（相手側か要求側）が理由に含まれること。 */
const namesConflict = (cmp, ...paths) => error => {
  const message = String(error.message);
  assert.ok(message.includes(cmp), `相手のCMPを示す: ${message}`);
  assert.ok(paths.some(path => message.toLowerCase().includes(path.toLowerCase())), `該当パスを示す: ${message}`);
  return true;
};
const isPush = args => args.includes('push');
/** push の直前に hook を挟む runner。push 自体は実際に行う。 */
const beforePush = hook => {
  let count = 0;
  return async (repo, args, input) => {
    if (isPush(args)) await hook(++count);
    return git(repo, args, input);
  };
};

// ---- AC-1 ----

test('AC-1: 重ならないパスは担当を取れ、保存形式とbriefに契約どおり現れる', async t => {
  const f = await fixture(t);
  assert.equal(REF, BOARD_REF);
  assert.deepEqual(await f.show('board.json'), { schema: 1 });
  const owner = randomUUID();
  const started = Date.now();
  const paths = ['frontend/app/pages/shift/index.vue', DIR];
  const result = await claim(f.board, owner, paths);
  assert.deepEqual(Object.keys(result).sort(), ['action', 'head', 'id', 'recovered']);
  assert.equal(result.action, 'claim');
  assert.equal(result.recovered, false);
  assert.equal(result.head, await f.head());
  assert.match(result.id, /^C-[0-9a-f-]{36}$/);

  const stored = await f.show(`claims/${result.id}.json`);
  assert.deepEqual(Object.keys(stored).sort(), ['claimedAt', 'cmp', 'id', 'owner', 'paths', 'reviewAt', 'summary']);
  assert.deepEqual([stored.id, stored.cmp, stored.owner, stored.summary], [result.id, CMP_A, owner, '試験の作業']);
  assert.deepEqual([...stored.paths].sort(), [...paths].sort());
  assert.match(stored.claimedAt, /Z$/);
  assert.match(stored.reviewAt, /Z$/);
  assert.ok(Math.abs(Date.parse(stored.reviewAt) - started - 24 * HOUR) < 5 * 60_000, '既定は24時間後');

  // 重ならない2件目は別クローン・別戦役からも取れる
  const second = await claim(f.boardB, randomUUID(), ['docs/features/shift/'], { cmp: CMP_B });
  assert.equal((await f.claims()).length, 2);

  const brief = await f.board.brief({ cmp: CMP_A, owner });
  assert.deepEqual(Object.keys(brief).sort(),
    ['cmp', 'conflicts', 'counts', 'head', 'inbox', 'mine', 'omitted', 'outbox', 'sharedPaths']);
  assert.equal(brief.head, second.head);
  assert.equal(brief.cmp, CMP_A);
  assert.equal(brief.mine.length, 1);
  const { paths: _paths, ...rest } = stored;
  assert.deepEqual(brief.mine[0], { ...rest, pathCount: 2, overdue: false });
  assert.deepEqual(brief.counts, { conflicts: 0, inbox: 0, outbox: 0, mine: 1, sharedPaths: 0 });
});

test('AC-1: briefは他者の担当だけを重なりとして契約どおりの要素で返す', async t => {
  const f = await fixture(t);
  const [self, sibling] = [randomUUID(), randomUUID()];
  const own = await claim(f.board, self, ['frontend/app/components/shift/Own.vue']);
  const same = await claim(f.board, sibling, ['frontend/app/components/shift/Sibling.vue']);
  const foreign = await claim(f.boardB, randomUUID(), ['docs/features/shift/'], { cmp: CMP_B });

  const withOwner = await f.board.brief({ cmp: CMP_A, owner: self, paths: [DIR] });
  assert.deepEqual(withOwner.conflicts.map(c => c.id), [same.id], '同じ戦役の別セッションも他者、自分は除く');
  const stored = await f.show(`claims/${same.id}.json`);
  assert.deepEqual(withOwner.conflicts[0], {
    id: same.id, cmp: CMP_A, owner: sibling, path: 'frontend/app/components/shift/Sibling.vue',
    requested: DIR, overlapCount: 1, reviewAt: stored.reviewAt, overdue: false,
  });
  assert.deepEqual(withOwner.mine.map(c => c.id), [own.id]);

  const withoutOwner = await f.board.brief({ cmp: CMP_A, paths: [DIR] });
  assert.deepEqual(withoutOwner.conflicts.map(c => c.id).sort(), [own.id, same.id].sort(), 'owner省略時はすべて示す');
  const lower = await f.board.brief({ cmp: CMP_A, owner: self, paths: ['DOCS/features/shift/spec.md'] });
  assert.deepEqual(lower.conflicts.map(c => c.id), [foreign.id]);
  assert.equal(lower.conflicts[0].path, 'docs/features/shift/');
  assert.equal(lower.conflicts[0].requested, 'DOCS/features/shift/spec.md');
});

test('AC-1: CLIは全操作でstdoutにJSONを1個だけ返す', async t => {
  const f = await fixture(t, { initialize: false });
  const [one, two, three] = [randomUUID(), randomUUID(), randomUUID()];
  parseOk(await cli(f.a, 'init'));
  assert.ok(await f.head());
  const update = async (...args) => {
    const result = parseOk(await cli(f.a, ...args));
    assert.deepEqual(Object.keys(result).sort(), ['action', 'head', 'id', 'recovered']);
    assert.equal(result.action, args[0]);
    assert.equal(result.head, await f.head());
    return result;
  };
  const { id } = await update('claim', '--cmp', CMP_A, '--owner', one, '--paths', `${FILE},docs/features/shift/`, '--summary', '表の作業');
  assert.deepEqual([...(await f.show(`claims/${id}.json`)).paths].sort(), ['docs/features/shift/', FILE]);
  await update('renew', '--id', id, '--owner', one, '--review-hours', '48');
  assert.ok(Date.parse((await f.show(`claims/${id}.json`)).reviewAt) > Date.now() + 47 * HOUR);
  await update('handoff', '--id', id, '--owner', one, '--to', two);
  await update('takeover', '--id', id, '--owner', three, '--evidence', EVIDENCE);
  assert.equal((await f.show(`claims/${id}.json`)).owner, three);
  await update('release', '--id', id, '--owner', three);
  const request = await update('request', '--cmp', CMP_A, '--owner', one, '--to', CMP_B, '--text', '確認願います', '--link', EVIDENCE);
  await update('answer', '--id', request.id, '--cmp', CMP_B, '--owner', two, '--text', '確認しました');
  // --repo の既定は現在のディレクトリ
  const brief = parseOk(await run(process.execPath, [CLI, 'brief', '--cmp', CMP_A, '--owner', one, '--paths', FILE], { cwd: f.a }));
  assert.deepEqual(brief.outbox.map(r => r.id), [request.id]);
  await update('close', '--id', request.id, '--cmp', CMP_A, '--owner', one);
  assert.deepEqual(await f.files(), ['board.json']);
});

// ---- AC-2 ----

for (const [label, held, wanted] of [
  ['同一パス', FILE, FILE],
  ['同一ディレクトリ', DIR, DIR],
  ['親ディレクトリ', FILE, DIR],
  ['子ファイル', DIR, FILE],
  ['子ディレクトリ', DIR, 'frontend/app/components/shift/cell/'],
  ['大文字小文字だけ違うファイル', FILE, 'frontend/app/components/Shift/TABLE.vue'],
  ['大文字小文字だけ違う親', FILE, 'frontend/app/components/SHIFT/'],
]) {
  test(`AC-2: ${label}は相手のCMPと該当パスを示して失敗する`, async t => {
    const f = await fixture(t);
    await claim(f.boardB, randomUUID(), [held], { cmp: CMP_B });
    const owner = randomUUID();
    // 対照: 同じ引数でも重ならないパスなら通る
    await claim(f.board, owner, ['docs/features/control/']);
    await refused(f, claim(f.board, owner, ['docs/features/free/', wanted]), label, namesConflict(CMP_B, held, wanted));
    const brief = await f.board.brief({ cmp: CMP_A, owner, paths: [wanted] });
    assert.deepEqual(brief.conflicts.map(c => [c.cmp, c.path, c.requested]), [[CMP_B, held, wanted]]);
  });
}

test('AC-2: 同じCMPの別セッション同士でも重なれば失敗する', async t => {
  const f = await fixture(t);
  await claim(f.board, randomUUID(), [DIR]);
  const sibling = randomUUID();
  await claim(f.boardB, sibling, ['docs/features/control/']);
  await refused(f, claim(f.boardB, sibling, [FILE]), '同一CMP', namesConflict(CMP_A, DIR, FILE));
});

test('AC-2: 前方一致だけの別物は重ならない', async t => {
  const f = await fixture(t);
  await claim(f.board, randomUUID(), ['docs/features/shift/', 'docs/features/plan.md']);
  const paths = ['docs/features/shiftbaz', 'docs/features/shift-old/', 'docs/features/plan.md.bak'];
  assert.deepEqual((await f.boardB.brief({ cmp: CMP_B, paths })).conflicts, []);
  await claim(f.boardB, randomUUID(), paths, { cmp: CMP_B });
  assert.equal((await f.claims()).length, 2);
});

// ---- AC-3 ----

/** 2つのクローンの最初の push を同時に解き放つ。 */
function pushBarrier() {
  let arrivals = 0;
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  return () => beforePush(async count => {
    if (count > 1) return;
    if (++arrivals === 2) release();
    await gate;
  });
}

test('AC-3: 別クローンから同じパスを同時に取ると片方だけ成功する', async t => {
  const f = await fixture(t);
  const runner = pushBarrier();
  const [x, y] = [randomUUID(), randomUUID()];
  const results = await Promise.allSettled([
    claim(new SessionBoard(f.a, runner()), x, [FILE]),
    claim(new SessionBoard(f.b, runner()), y, [DIR], { cmp: CMP_B }),
  ]);
  const winner = results.findIndex(r => r.status === 'fulfilled');
  assert.equal(results.filter(r => r.status === 'fulfilled').length, 1, JSON.stringify(results));
  namesConflict([CMP_A, CMP_B][winner], FILE, DIR)(results[1 - winner].reason);
  const stored = await f.claims();
  assert.deepEqual(stored.map(c => [c.id, c.owner]), [[results[winner].value.id, [x, y][winner]]]);
});

test('AC-3: 別クローンから別々のパスを同時に取ると両方成功する', async t => {
  const f = await fixture(t);
  const runner = pushBarrier();
  const results = await Promise.all([
    claim(new SessionBoard(f.a, runner()), randomUUID(), [FILE]),
    claim(new SessionBoard(f.b, runner()), randomUUID(), ['docs/features/shift/'], { cmp: CMP_B }),
  ]);
  assert.deepEqual((await f.claims()).map(c => c.id).sort(), results.map(r => r.id).sort());
});

test('AC-3: 実プロセス同士の同時取得でも勝者は必ず1つ', async t => {
  const f = await fixture(t);
  for (let round = 0; round < 4; round++) {
    const path = `docs/features/race-${round}/`;
    const results = await Promise.all([[f.a, CMP_A], [f.b, CMP_B]].map(([repo, cmp]) =>
      cli(repo, 'claim', '--cmp', cmp, '--owner', randomUUID(), '--paths', path, '--summary', '競走')));
    const won = results.filter(r => r.code === 0);
    assert.equal(won.length, 1, results.map(r => r.stderr).join('\n'));
    assertCliFailure(results.find(r => r.code !== 0), '敗者');
    assert.deepEqual((await f.claims()).filter(c => c.paths.includes(path)).map(c => c.id), [parseOk(won[0]).id]);
  }
});

test('AC-3: push直前に他者が重なる担当を取ったら、条件を確かめ直して失敗する', async t => {
  const f = await fixture(t);
  const rival = claimDoc({ paths: [DIR] });
  const board = new SessionBoard(f.a, beforePush(async n => { if (n === 1) await f.commit(claimFiles([rival])); }));
  await assert.rejects(claim(board, randomUUID(), [FILE]), namesConflict(CMP_B, DIR, FILE));
  assert.deepEqual(await f.claims(), [rival]);
});

test('AC-3: push直前に無関係な更新が入っても、両方の内容を残して成功する', async t => {
  const f = await fixture(t);
  const rival = claimDoc({ paths: ['docs/features/rival/'] });
  let rivalHead;
  const board = new SessionBoard(f.a, beforePush(async n => { if (n === 1) rivalHead = await f.commit(claimFiles([rival])); }));
  const result = await claim(board, randomUUID(), [FILE]);
  assert.equal(result.recovered, false);
  assert.equal(result.head, await f.head());
  assert.deepEqual((await f.claims()).map(c => c.id).sort(), [result.id, rival.id].sort());
  await raw(f.bare, 'merge-base', '--is-ancestor', rivalHead, result.head);
});

test('AC-3: push直前に担当が他者へ移ったら、旧ownerの解放は失敗する', async t => {
  const f = await fixture(t);
  const [owner, successor] = [randomUUID(), randomUUID()];
  const { id } = await claim(f.board, owner, [FILE]);
  const moved = { ...await f.show(`claims/${id}.json`), owner: successor };
  const board = new SessionBoard(f.a, beforePush(async n => { if (n === 1) await f.commit(claimFiles([moved])); }));
  await assert.rejects(board.mutate('release', { id, owner }));
  assert.deepEqual(await f.claims(), [moved]);
  await f.board.mutate('release', { id, owner: successor });
});

test('AC-3: 競合が続いたら上限で打ち切り、成功と言わない', async t => {
  const f = await fixture(t);
  let pushes = 0;
  const board = new SessionBoard(f.a, beforePush(async n => {
    pushes = n;
    await f.commit(claimFiles([claimDoc({ paths: [`docs/features/rival-${n}/`] })]));
  }));
  await assert.rejects(claim(board, randomUUID(), [FILE]));
  // 「最大8回」が初回を含むかは契約に無いので、8回・9回の両方を認める
  assert.ok(pushes === 8 || pushes === 9, `push ${pushes}回`);
  const stored = await f.claims();
  assert.equal(stored.length, pushes);
  assert.ok(stored.every(c => !c.paths.includes(FILE)));
});

test('AC-3: init中に他者が先に作った連絡板を上書きしない', async t => {
  const f = await fixture(t, { initialize: false });
  const rival = claimDoc();
  const board = new SessionBoard(f.a, beforePush(async n => {
    if (n === 1) await f.commit({ 'board.json': { schema: 1 }, ...claimFiles([rival]) });
  }));
  await board.init().catch(() => {}); // 成否の扱いは契約に無い。壊さないことだけを見る
  assert.deepEqual(await f.claims(), [rival]);
  const head = await f.head();
  await f.board.init().catch(() => {});
  assert.equal(await f.head(), head, '既にある連絡板への再initは何も変えない');
});

// ---- AC-4 ----

test('AC-4: 他者のownerでは解放・引き渡し・延長ができない', async t => {
  const f = await fixture(t);
  const [owner, other] = [randomUUID(), randomUUID()];
  for (const [action, extra] of [['renew', {}], ['handoff', { to: randomUUID() }], ['release', {}]]) {
    const control = await claim(f.board, owner, [`docs/features/${action}-control/`]);
    const target = await claim(f.board, owner, [`docs/features/${action}-target/`]);
    await f.board.mutate(action, { id: control.id, owner, ...extra });
    await refused(f, f.board.mutate(action, { id: target.id, owner: other, ...extra }), action);
    assert.equal((await f.show(`claims/${target.id}.json`)).owner, owner);
  }
  await refused(f, f.board.mutate('release', { id: `C-${randomUUID()}`, owner }), '存在しない担当');
});

test('AC-4: 引き渡し後は後任だけが操作でき、解放でファイルが消える', async t => {
  const f = await fixture(t);
  const [owner, next] = [randomUUID(), randomUUID()];
  const { id } = await claim(f.board, owner, [FILE]);
  await f.board.mutate('handoff', { id, owner, to: next });
  const stored = await f.show(`claims/${id}.json`);
  assert.deepEqual([stored.owner, stored.cmp, stored.paths], [next, CMP_A, [FILE]]);
  await refused(f, f.board.mutate('release', { id, owner }), '旧ownerの解放');
  await f.boardB.mutate('release', { id, owner: next });
  assert.deepEqual(await f.files(), ['board.json']);
  await claim(f.boardB, randomUUID(), [FILE], { cmp: CMP_B }); // 解放後は他者が取れる
});

test('AC-4: 証拠なしの引き取りはできない', async t => {
  const f = await fixture(t);
  const control = claimDoc({ overdue: true, paths: ['docs/features/control/'] });
  const target = claimDoc({ overdue: true });
  await f.commit(claimFiles([control, target]));
  const owner = randomUUID();
  await f.board.mutate('takeover', { id: control.id, owner, evidence: EVIDENCE });
  assert.equal((await f.show(`claims/${control.id}.json`)).owner, owner);
  await refused(f, f.board.mutate('takeover', { id: target.id, owner }), '証拠なし');
  await refused(f, f.board.mutate('takeover', { id: target.id, owner, evidence: '' }), '空の証拠');
  assertCliFailure(await cli(f.a, 'takeover', '--id', target.id, '--owner', owner), 'CLIで証拠なし');
  assert.deepEqual(await f.show(`claims/${target.id}.json`), target);
});

// ---- AC-5 ----

test('AC-5: 依頼は宛先に出て、回答後は依頼元に出て、終了で双方から消える', async t => {
  const f = await fixture(t);
  const [from, to] = [randomUUID(), randomUUID()];
  const view = async () => {
    const [sender, receiver, third] = await Promise.all([CMP_A, CMP_B, CMP_C].map(cmp => f.board.brief({ cmp })));
    assert.deepEqual([third.inbox, third.outbox], [[], []], '無関係な戦役には出ない');
    return { sender, receiver };
  };
  const { id } = await ask(f.board, from, { link: EVIDENCE });
  assert.match(id, /^R-[0-9a-f-]{36}$/);
  const stored = await f.show(`requests/${id}.json`);
  assert.deepEqual([stored.id, stored.from, stored.to, stored.text, stored.link, stored.state],
    [id, { cmp: CMP_A, owner: from }, CMP_B, 'APIの引渡しをお願いします', EVIDENCE, 'open']);
  assert.match(stored.createdAt, /Z$/);

  let { sender, receiver } = await view();
  assert.deepEqual(receiver.inbox.map(r => [r.id, r.from.cmp, r.text, r.link]), [[id, CMP_A, stored.text, EVIDENCE]]);
  assert.deepEqual([receiver.outbox, sender.inbox, sender.outbox], [[], [], []], '未回答は依頼元のoutboxに出ない');

  await f.boardB.mutate('answer', { id, cmp: CMP_B, owner: to, text: '引き渡しました' });
  ({ sender, receiver } = await view());
  assert.deepEqual(sender.outbox.map(r => [r.id, r.state, r.answer, r.text]), [[id, 'answered', '引き渡しました', stored.text]]);
  assert.deepEqual([receiver.inbox, receiver.outbox, sender.inbox], [[], [], []]);

  // 終了は依頼元の「戦役」が行う。セッションが替わっていてもよい
  await f.board.mutate('close', { id, cmp: CMP_A, owner: randomUUID() });
  ({ sender, receiver } = await view());
  assert.deepEqual([sender.outbox, receiver.inbox], [[], []]);
  assert.deepEqual(await f.files(), ['board.json']);
});

test('AC-5: 宛先以外は回答できず、依頼元以外は終了できない', async t => {
  const f = await fixture(t);
  const owner = randomUUID();
  const control = await ask(f.board, owner);
  const target = await ask(f.board, owner);
  const text = '回答';
  await f.board.mutate('answer', { id: control.id, cmp: CMP_B, owner, text });
  await refused(f, f.board.mutate('answer', { id: target.id, cmp: CMP_C, owner, text }), '第三者の回答');
  await refused(f, f.board.mutate('answer', { id: target.id, cmp: CMP_A, owner, text }), '依頼元の自己回答');
  // 未回答のままの取り下げも依頼元だけができる
  const withdrawn = await ask(f.board, owner);
  await f.board.mutate('close', { id: withdrawn.id, cmp: CMP_A, owner });
  await refused(f, f.board.mutate('close', { id: target.id, cmp: CMP_B, owner }), '宛先の終了（未回答）');
  await refused(f, f.board.mutate('close', { id: control.id, cmp: CMP_B, owner }), '宛先の終了（回答済み）');
  await refused(f, f.board.mutate('close', { id: control.id, cmp: CMP_C, owner }), '第三者の終了');
  await refused(f, f.board.mutate('answer', { id: `R-${randomUUID()}`, cmp: CMP_B, owner, text }), '存在しない依頼');
  assert.deepEqual((await f.files()).filter(p => p.startsWith('requests/')).sort(),
    [control, target].map(r => `requests/${r.id}.json`).sort());
});

// ---- AC-6 ----

test('AC-6: セッションが替わっても同じCMPで依頼を受け取り、回答できる', async t => {
  const f = await fixture(t);
  const { id } = await ask(f.board, randomUUID());
  const [before, after] = [randomUUID(), randomUUID()];
  assert.deepEqual((await f.board.brief({ cmp: CMP_B, owner: before })).inbox.map(r => r.id), [id]);
  assert.deepEqual((await f.boardB.brief({ cmp: CMP_B, owner: after })).inbox.map(r => r.id), [id]);
  await f.boardB.mutate('answer', { id, cmp: CMP_B, owner: after, text: '後任が回答' });
  assert.equal((await f.show(`requests/${id}.json`)).answer, '後任が回答');
});

// ---- AC-7 ----

test('AC-7: 0件なら空を示して正常終了する', async t => {
  const f = await fixture(t);
  const zero = { conflicts: 0, inbox: 0, outbox: 0, mine: 0, sharedPaths: 0 };
  assert.deepEqual(parseOk(await cli(f.a, 'brief', '--cmp', CMP_A, '--owner', randomUUID(), '--paths', FILE)), {
    head: await f.head(), cmp: CMP_A, counts: zero, omitted: zero,
    conflicts: [], inbox: [], outbox: [], mine: [], sharedPaths: [],
  });
});

test('AC-7: ブランチ未作成は0件と区別して失敗し、勝手に作らない', async t => {
  const f = await fixture(t, { initialize: false });
  await assert.rejects(f.board.brief({ cmp: CMP_A }));
  assertCliFailure(await cli(f.a, 'brief', '--cmp', CMP_A), '未作成のbrief');
  await assert.rejects(claim(f.board, randomUUID(), [FILE]));
  assert.equal(await f.head(), null);
  // 対照: 初期化すれば同じ呼び出しが通る
  await f.board.init();
  await claim(f.board, randomUUID(), [FILE]);
  assert.equal((await f.board.brief({ cmp: CMP_A })).counts.conflicts, 0);
  // 読んだ後にブランチが消えても、手元の古い写しで答えない
  await raw(f.bare, 'update-ref', '-d', BOARD_REF);
  await assert.rejects(f.board.brief({ cmp: CMP_A }));
});

// ---- AC-8 ----

test('AC-8: 担当は50パスまで', async t => {
  const f = await fixture(t);
  const paths = (prefix, n) => Array.from({ length: n }, (_, i) => `docs/features/${prefix}/file-${i}.md`);
  const { id } = await claim(f.board, randomUUID(), paths('ok', 50));
  assert.equal((await f.show(`claims/${id}.json`)).paths.length, 50);
  await refused(f, claim(f.board, randomUUID(), paths('over', 51)), '51パス');
  await refused(f, claim(f.board, randomUUID(), []), '0パス');
});

test('AC-8: 本文の上限はコードポイントで数え、空文字を拒否する', async t => {
  const f = await fixture(t);
  const owner = randomUUID();
  const wide = '\u{20BB7}'; // UTF-16 では2単位になる文字
  let n = 0;
  const summary = value => claim(f.board, owner, [`docs/features/s${++n}/`], { summary: value });
  const text = value => ask(f.board, owner, { text: value });
  for (const [label, operate, max] of [['summary', summary, 200], ['text', text, 500]]) {
    const { id } = await operate(wide.repeat(max));
    const folder = label === 'summary' ? 'claims' : 'requests';
    assert.equal((await f.show(`${folder}/${id}.json`))[label], wide.repeat(max), `${label}は欠けずに残る`);
    await refused(f, operate(wide.repeat(max + 1)), `${label} 上限+1`);
    await refused(f, operate('あ'.repeat(max + 1)), `${label} 上限+1（BMP）`);
    await refused(f, operate(''), `${label} 空文字`);
  }
  const [okay, target] = [await text('依頼1'), await text('依頼2')];
  const answer = (id, value) => f.board.mutate('answer', { id, cmp: CMP_B, owner, text: value });
  await answer(okay.id, wide.repeat(500));
  await refused(f, answer(target.id, wide.repeat(501)), 'answer 上限+1');
  await refused(f, answer(target.id, ''), 'answer 空文字');
});

test('AC-8: 本文の制御文字を拒否する', async t => {
  const f = await fixture(t);
  const owner = randomUUID();
  const request = await ask(f.board, owner, { text: '一行目 二行目' });
  for (const bad of ['\n', '\r', '\t', '\0', '\u001b', '\u007f']) {
    const value = `一行目${bad}二行目`;
    const label = JSON.stringify(bad);
    await refused(f, claim(f.board, owner, [FILE], { summary: value }), `summary ${label}`);
    await refused(f, ask(f.board, owner, { text: value }), `text ${label}`);
    await refused(f, f.board.mutate('answer', { id: request.id, cmp: CMP_B, owner, text: value }), `answer ${label}`);
  }
  await claim(f.board, owner, [FILE], { summary: '一行目 二行目' }); // 対照
});

test('AC-8: review-hoursは1〜168の整数だけを受ける', async t => {
  const f = await fixture(t);
  const owner = randomUUID();
  let n = 0;
  const take = hours => cli(f.a, 'claim', '--cmp', CMP_A, '--owner', owner, '--summary', '期限', '--paths', `docs/features/h${++n}/`, '--review-hours', hours);
  let id;
  for (const hours of [1, 168]) {
    ({ id } = parseOk(await take(String(hours))));
    const { claimedAt, reviewAt } = await f.show(`claims/${id}.json`);
    assert.ok(Math.abs(Date.parse(reviewAt) - Date.parse(claimedAt) - hours * HOUR) < 60_000);
  }
  const before = await f.head();
  for (const bad of ['0', '169', '1.5', '-1', 'abc', '']) {
    assertCliFailure(await take(bad), `claim ${bad}`);
    assertCliFailure(await cli(f.a, 'renew', '--id', id, '--owner', owner, '--review-hours', bad), `renew ${bad}`);
  }
  assert.equal(await f.head(), before);
});

// ---- AC-9 ----

test('AC-9: 期限超過は要確認と示すが解放せず、延長で表示が消える', async t => {
  const f = await fixture(t);
  const doc = claimDoc({ overdue: true });
  await f.commit(claimFiles([doc]));
  const newcomer = randomUUID();
  const seen = async () => {
    const other = await f.board.brief({ cmp: CMP_A, owner: newcomer, paths: [FILE] });
    const own = await f.board.brief({ cmp: CMP_B, owner: doc.owner });
    return [other.conflicts.map(c => [c.id, c.overdue]), own.mine.map(c => [c.id, c.overdue])];
  };
  assert.deepEqual(await seen(), [[[doc.id, true]], [[doc.id, true]]]);
  await claim(f.board, newcomer, ['docs/features/control/']);
  await refused(f, claim(f.board, newcomer, [FILE]), '期限超過でも占有は続く', namesConflict(CMP_B, FILE));

  await f.boardB.mutate('renew', { id: doc.id, owner: doc.owner });
  assert.deepEqual(await seen(), [[[doc.id, false]], [[doc.id, false]]]);
  const { reviewAt, ...rest } = await f.show(`claims/${doc.id}.json`);
  assert.ok(Date.parse(reviewAt) > Date.now() + 23 * HOUR);
  const { reviewAt: _old, ...original } = doc;
  assert.deepEqual(rest, original, '期限以外は変えない');
  await refused(f, claim(f.board, newcomer, [FILE]), '延長後も拒否', namesConflict(CMP_B, FILE));
});

// ---- AC-10 ----

test('AC-10: push成功後に応答だけ失われたら、読み戻してrecoveredで成功する', async t => {
  const f = await fixture(t);
  let lose = 0;
  let rival = null;
  const board = new SessionBoard(f.a, async (repo, args, input) => {
    const result = await git(repo, args, input);
    if (!isPush(args) || lose === 0) return result;
    lose--;
    if (rival) await f.commit(claimFiles([rival]));
    throw new Error('応答喪失');
  });
  const owner = randomUUID();
  lose = 1;
  const taken = await claim(board, owner, [FILE]);
  assert.equal(taken.recovered, true);
  assert.deepEqual((await f.claims()).map(c => [c.id, c.owner]), [[taken.id, owner]], '二重に登録しない');

  // 自分のcommitの上に他者の更新が積まれていても、履歴から成立を確認する
  lose = 1;
  rival = claimDoc({ paths: ['docs/features/rival/'] });
  const released = await board.mutate('release', { id: taken.id, owner });
  assert.equal(released.recovered, true);
  assert.deepEqual(await f.claims(), [rival]);
  assert.equal((await claim(board, owner, [FILE])).recovered, false);
});

test('AC-10: 応答喪失後に読み戻しもできなければ、成功と言わない', async t => {
  const f = await fixture(t);
  let dead = false;
  const board = new SessionBoard(f.a, async (repo, args, input) => {
    if (dead) throw new Error('通信断');
    const result = await git(repo, args, input);
    if (isPush(args)) { dead = true; throw new Error('応答喪失'); }
    return result;
  });
  await assert.rejects(claim(board, randomUUID(), [FILE]));
  assert.equal(dead, true, 'pushまで到達している');
});

test('AC-10: 届かなかったpushを成功扱いしない', async t => {
  const f = await fixture(t);
  let pushes = 0;
  let rival = null;
  const board = new SessionBoard(f.a, async (repo, args, input) => {
    if (!isPush(args)) return git(repo, args, input);
    if (++pushes === 1 && rival) await f.commit(claimFiles([rival]));
    throw new Error('送信不能');
  });
  await refused(f, claim(board, randomUUID(), [FILE]), '送信不能');
  assert.ok(pushes >= 1);
  // 他者が同じパスを取った場合に、それを自分の成立と取り違えない
  pushes = 0;
  rival = claimDoc();
  await assert.rejects(claim(board, randomUUID(), [FILE]));
  assert.deepEqual(await f.claims(), [rival]);
});

test('AC-10: originへ届かなければ、直前に読めていても0件や古い内容を返さない', async t => {
  const f = await fixture(t);
  await claim(f.board, randomUUID(), [FILE]);
  assert.equal((await f.board.brief({ cmp: CMP_B, paths: [FILE] })).counts.conflicts, 1); // 対照
  const away = join(f.dir, 'away.git');
  await rename(f.bare, away);
  await assert.rejects(f.board.brief({ cmp: CMP_B, paths: [FILE] }));
  assertCliFailure(await cli(f.a, 'brief', '--cmp', CMP_B, '--paths', FILE), '通信不能のbrief');
  assertCliFailure(await cli(f.a, 'claim', '--cmp', CMP_B, '--owner', randomUUID(), '--paths', 'docs/features/x/', '--summary', '不通'), '通信不能のclaim');
  await assert.rejects(f.board.init());
  await rename(away, f.bare);
  assert.equal((await f.board.brief({ cmp: CMP_B, paths: [FILE] })).counts.conflicts, 1);
});

test('AC-10: 壊れたデータを0件や担当なしと扱わない', async t => {
  const f = await fixture(t);
  const good = claimDoc({ paths: ['docs/features/other/'] });
  await f.commit(claimFiles([good]));
  const path = `claims/${good.id}.json`;
  const { paths: _paths, ...withoutPaths } = good;
  let n = 0;
  for (const [label, target, broken, restored] of [
    ['担当が途中で切れたJSON', path, JSON.stringify(good).slice(0, 40), good],
    ['担当が空ファイル', path, '', good],
    ['担当がnull', path, 'null', good],
    ['担当が空オブジェクト', path, {}, good],
    ['担当にpathsが無い', path, withoutPaths, good],
    ['board.jsonが壊れている', 'board.json', '{"schema":', { schema: 1 }],
    ['board.jsonの版が違う', 'board.json', { schema: 2 }, { schema: 1 }],
    ['board.jsonが無い', 'board.json', null, { schema: 1 }],
  ]) {
    await f.board.brief({ cmp: CMP_A }); // 対照: 正常なら読める
    await claim(f.board, randomUUID(), [`docs/features/control-${++n}/`]);
    await f.commit({ [target]: broken });
    await refused(f, f.board.brief({ cmp: CMP_A }), `${label}: brief`);
    await refused(f, claim(f.board, randomUUID(), [FILE]), `${label}: claim`);
    assertCliFailure(await cli(f.a, 'brief', '--cmp', CMP_A), label);
    await f.commit({ [target]: restored });
  }
  const request = `requests/R-${randomUUID()}.json`;
  for (const broken of ['{broken', {}]) {
    await f.board.brief({ cmp: CMP_B });
    await f.commit({ [request]: broken });
    await refused(f, f.board.brief({ cmp: CMP_B }), '壊れた依頼: brief');
    await f.commit({ [request]: null });
  }
});

// ---- AC-11 ----

test('AC-11: 担当に指定できないパスを拒否し、境界のすぐ内側は認める', async t => {
  const f = await fixture(t);
  const app = 'com/mannschaft/app/';
  // 対照: 3階層のディレクトリ、広い根の1つ下、浅い単独ファイル、まだ無いファイルは通る
  for (const path of ['docs/features/shift/', 'frontend/app/utils/', 'frontend/app/pages/shift/', 'frontend/app/components/team/',
    'frontend/app/composables/shift/', `backend/src/main/java/${app}shift/`, `backend/src/test/java/${app}shift/`,
    'docs/architecture/new-plan/', 'CLAUDE.md', 'docs/new-file.md']) {
    await claim(f.board, randomUUID(), [path]);
  }
  // 対照の担当を消す。残すと、制限が無くても重なりで拒否されて緑になる
  await f.commit(Object.fromEntries((await f.claims()).map(c => [`claims/${c.id}.json`, null])));
  const groups = {
    絶対パス: ['/etc/app/config/', '/docs/features/x.md', 'C:/Claude/mannschaft/x/', 'C:\\Claude\\mannschaft\\x.md'],
    上位参照: ['../outside.md', 'docs/features/../secret.md', 'docs/features/x/../y/', 'docs/features/x/..'],
    ルート: ['/', '.', './', ''],
    '2階層以下': ['scripts/', 'backend/src/', 'docs/campaigns/'],
    広い根: ['main', 'test'].flatMap(set => [`backend/src/${set}/`, `backend/src/${set}/java/`, `backend/src/${set}/java/com/`,
      `backend/src/${set}/java/com/mannschaft/`, `backend/src/${set}/java/${app}`])
      .concat(['pages', 'components', 'composables'].map(name => `frontend/app/${name}/`), 'Frontend/App/Components/'),
    共有ファイル: ['docs/task-list.md', 'docs/task-list/2026-12.md', 'docs/task-list/legacy.md', 'docs/openapi.json',
      'frontend/app/types/generated/index.ts', 'frontend/app/locales/ja/common.json', 'docs/architecture/er/README.md', 'docs/OpenAPI.json'],
    共有ファイルを含むディレクトリ: ['frontend/app/types/', 'frontend/app/types/generated/', 'frontend/app/locales/',
      'frontend/app/locales/ja/', 'docs/architecture/er/'],
    実在するディレクトリを末尾スラッシュなしで指定: ['frontend/app/components/shift'],
  };
  for (const [group, paths] of Object.entries(groups)) {
    for (const path of paths) {
      await refused(f, claim(f.board, randomUUID(), [path]), `${group}: ${path}`);
    }
  }
  await refused(f, claim(f.board, randomUUID(), ['docs/features/mixed/', 'docs/openapi.json']), '一部だけ不正でも全体を拒否');
});

test('AC-11: briefは広いパスと共有ファイルを受け、絶対パスと..は拒否する', async t => {
  const f = await fixture(t);
  const held = await claim(f.board, randomUUID(), [FILE]);
  const brief = await f.board.brief({ cmp: CMP_B, paths: ['frontend/', 'docs/openapi.json', 'docs/features/x.md'] });
  assert.deepEqual(brief.conflicts.map(c => [c.id, c.requested]), [[held.id, 'frontend/']]);
  assert.ok(JSON.stringify(brief.sharedPaths).includes('docs/openapi.json'));
  assert.ok(!JSON.stringify(brief.sharedPaths).includes('docs/features/x.md'));
  for (const path of ['/etc/passwd', 'C:/Claude/mannschaft/README.md', '../x.md', 'docs/../x.md']) {
    await assert.rejects(f.board.brief({ cmp: CMP_B, paths: [path] }), undefined, path);
  }
});

test('AC-11: CLIは不正な引数と値をstdout空・終了コード1で拒否する', async t => {
  const f = await fixture(t);
  const owner = randomUUID();
  const args = (path, changes = {}) => Object.entries({ '--cmp': CMP_A, '--owner': owner, '--paths': path, '--summary': '引数の試験', ...changes })
    .filter(([, value]) => value !== null).flat();
  parseOk(await cli(f.a, 'claim', ...args('docs/features/control/')));
  parseOk(await cli(f.a, 'claim', ...args('docs/features/legacy/', { '--cmp': CMP_C })));
  const before = await f.head();
  const base = args(FILE);
  for (const [label, list] of [
    ['操作なし', []],
    ['未知の操作', ['steal', ...base]],
    ['未知の引数', ['claim', ...base, '--force', 'yes']],
    ['余分な位置引数', ['claim', ...base, 'extra']],
    ['重複', ['claim', ...base, '--summary', '別の要約']],
    ['同値の重複', ['claim', ...base, '--cmp', CMP_A]],
    ...['--cmp', '--owner', '--paths', '--summary'].map(name => [`${name}なし`, ['claim', ...args(FILE, { [name]: null })]]),
    ...['CMP-26122-2306', 'CMP-', 'cmp-261222-2306', 'REQ-261222-2306', `${CMP_A}x`].map(cmp => [`CMP ${cmp}`, ['claim', ...args(FILE, { '--cmp': cmp })]]),
    ...['me', '00000000-0000-1000-8000-000000000000', `${owner}0`].map(id => [`owner ${id}`, ['claim', ...args(FILE, { '--owner': id })]]),
  ]) {
    assertCliFailure(await cli(f.a, ...list), label);
  }
  // 値なしは末尾に置く必要があるため --repo を付けず cwd で指定する
  assertCliFailure(await run(process.execPath, [CLI, 'claim', ...args(FILE, { '--summary': null }), '--summary'], { cwd: f.a }), '値なし');
  assertCliFailure(await run(process.execPath, [CLI, 'brief', '--cmp', CMP_A, '--repo'], { cwd: f.a }), '--repoの値なし');
  assert.equal(await f.head(), before);
  parseOk(await cli(f.a, 'claim', ...base)); // 対照: 正しければ同じパスが通る
});

test('AC-11: 依頼のlinkはhttpsだけ、handoffの宛先はUUIDv4だけを認める', async t => {
  const f = await fixture(t);
  const owner = randomUUID();
  await ask(f.board, owner, { link: EVIDENCE });
  await ask(f.board, owner); // 省略可
  for (const link of ['http://example.com/1', 'javascript:alert(1)', 'example.com/1']) {
    await refused(f, ask(f.board, owner, { link }), link);
  }
  await refused(f, ask(f.board, owner, { to: 'someone' }), '宛先CMPの形式');
  const { id } = await claim(f.board, owner, [FILE]);
  await refused(f, f.board.mutate('handoff', { id, owner, to: 'next-session' }), '後任の形式');
  await f.board.mutate('handoff', { id, owner, to: randomUUID() });
});

// ---- AC-12 ----

/** 大量件数の連絡板。依頼は実装が書いた1件をひな形にし、§3.2 の項目だけを差し替える。 */
async function crowd(f, { conflicts, mine, inbox, outbox }, owner) {
  const template = await ask(f.board, randomUUID(), { text: 'ひな形' });
  const open = await f.show(`requests/${template.id}.json`);
  const long = '"'.repeat(250) + 'あ'.repeat(250); // JSON では引用符が2字に膨らむ
  const files = { [`requests/${template.id}.json`]: null };
  const claims = [
    ...Array.from({ length: conflicts }, (_, i) => claimDoc({ paths: [`${DIR}Part${i}.vue`], summary: 'い'.repeat(200) })),
    ...Array.from({ length: mine }, (_, i) => claimDoc({ cmp: CMP_A, owner, paths: [`docs/features/mine-${i}/`], summary: 'う'.repeat(200) })),
  ];
  const add = changes => {
    const id = `R-${randomUUID()}`;
    files[`requests/${id}.json`] = { ...open, id, text: long, ...changes };
  };
  for (let i = 0; i < inbox; i++) add({ from: { cmp: CMP_B, owner: randomUUID() }, to: CMP_A });
  for (let i = 0; i < outbox; i++) add({ from: { cmp: CMP_A, owner }, to: CMP_B, state: 'answered', answer: long });
  await f.commit({ ...files, ...claimFiles(claims) });
}
async function cliBrief(f, owner) {
  const result = await cli(f.a, 'brief', '--cmp', CMP_A, '--owner', owner, '--paths', DIR);
  const brief = parseOk(result);
  assert.ok([...result.stdout].length <= 8000, `stdout ${[...result.stdout].length}字`);
  for (const kind of KINDS) {
    assert.equal(brief.counts[kind] - brief.omitted[kind], brief[kind].length, `${kind}: 総数 − 省略 = 掲載数`);
  }
  return brief;
}

test('AC-12: 担当200件・依頼200件でも8,000字以内で、総数と省略件数を示す', async t => {
  const f = await fixture(t);
  const owner = randomUUID();
  const expected = { conflicts: 120, mine: 80, inbox: 110, outbox: 90 };
  await crowd(f, expected, owner);
  const brief = await cliBrief(f, owner);
  assert.deepEqual(brief.counts, { ...expected, sharedPaths: 0 });
  assert.ok(brief.conflicts.length > 0, '最優先の重なる担当は必ず載る');
  assert.ok(brief.omitted.inbox > 0 && brief.omitted.outbox > 0 && brief.omitted.mine > 0);
});

test('AC-12: 入り切らないときは優先度の低い種類から省く', async t => {
  const f = await fixture(t);
  const owner = randomUUID();
  await crowd(f, { conflicts: 1, inbox: 1, outbox: 1, mine: 199 }, owner);
  let brief = await cliBrief(f, owner);
  assert.deepEqual(KINDS.slice(0, 3).map(kind => brief.omitted[kind]), [0, 0, 0]);
  assert.equal(brief.counts.mine, 199);
  assert.ok(brief.omitted.mine > 0);

  await crowd(f, { conflicts: 0, inbox: 1, outbox: 150, mine: 0 }, owner);
  brief = await cliBrief(f, owner);
  assert.deepEqual([brief.omitted.conflicts, brief.omitted.inbox], [0, 0]);
  assert.ok(brief.omitted.outbox > 0);
});

test('AC-12: Gitの呼び出し回数は件数に比例しない', async t => {
  const f = await fixture(t);
  const owner = randomUUID();
  let calls = 0;
  const board = new SessionBoard(f.a, (repo, args, input) => { calls++; return git(repo, args, input); });
  const measure = async operation => { calls = 0; await operation(); return calls; };
  const both = async suffix => [
    await measure(() => board.brief({ cmp: CMP_A, owner, paths: [DIR] })),
    await measure(() => claim(board, randomUUID(), [`docs/features/count-${suffix}/`])),
  ];
  await crowd(f, { conflicts: 1, mine: 1, inbox: 1, outbox: 1 }, owner);
  const few = await both('few');
  await crowd(f, { conflicts: 100, mine: 98, inbox: 100, outbox: 98 }, owner);
  const many = await both('many');
  assert.ok(few.every(n => n > 0), 'runnerを経由している');
  many.forEach((n, i) => assert.ok(n <= few[i] + 5, `${['brief', 'claim'][i]}: ${few[i]}回 → ${n}回`));
});

// ---- AC-13 ----

test('AC-13: 未コミットの変更がある作業木で全操作をしても手元と他のrefを変えない', async t => {
  const f = await fixture(t, { initialize: false });
  await writeFile(join(f.a, 'README.md'), '未ステージの変更\n');
  await writeFile(join(f.a, 'staged.txt'), 'ステージ済み\n');
  await raw(f.a, 'add', 'staged.txt');
  await writeFile(join(f.a, 'staged.txt'), 'ステージ後の変更\n');
  await writeFile(join(f.a, 'untracked.txt'), '未追跡\n');
  await raw(f.a, 'branch', 'keep');
  await raw(f.a, 'status', '--porcelain'); // index の統計更新を先に済ませる
  const index = join(f.a, '.git', 'index');
  const refs = async repo => (await raw(repo, 'for-each-ref', '--format=%(objectname) %(refname)'))
    .split('\n').filter(line => !line.endsWith(BRANCH));
  const snapshot = async () => ({
    index: (await readFile(index)).toString('base64'), // status より先に読む
    refs: await refs(f.a), remoteRefs: await refs(f.bare),
    head: await raw(f.a, 'rev-parse', 'HEAD'), symbolic: await raw(f.a, 'symbolic-ref', 'HEAD'),
    status: await raw(f.a, 'status', '--porcelain', '--untracked-files=all'),
    files: await Promise.all(['README.md', 'staged.txt', 'untracked.txt'].map(name => readFile(join(f.a, name), 'utf8'))),
  });
  const before = await snapshot();
  const pushes = [];
  const board = new SessionBoard(f.a, (repo, args, input) => { if (isPush(args)) pushes.push(args); return git(repo, args, input); });
  const heads = [];
  const step = async operation => {
    const result = await operation;
    heads.push(await f.head());
    assert.deepEqual(await snapshot(), before);
    return result;
  };
  const [one, two, three] = [randomUUID(), randomUUID(), randomUUID()];
  await step(board.init());
  const { id } = await step(claim(board, one, [FILE]));
  await step(assert.rejects(claim(board, two, [FILE])));
  await step(board.mutate('renew', { id, owner: one }));
  await step(board.mutate('handoff', { id, owner: one, to: two }));
  await step(board.mutate('takeover', { id, owner: three, evidence: EVIDENCE }));
  const request = await step(ask(board, one));
  await step(board.brief({ cmp: CMP_B, paths: [FILE] }));
  await step(board.mutate('answer', { id: request.id, cmp: CMP_B, owner: two, text: '回答' }));
  await step(board.mutate('close', { id: request.id, cmp: CMP_A, owner: one }));
  await step(board.mutate('release', { id, owner: three }));

  // 履歴は積み重なるだけで、main とは共有しない。force push も使わない
  for (let i = 1; i < heads.length; i++) await raw(f.bare, 'merge-base', '--is-ancestor', heads[i - 1], heads[i]);
  assert.equal((await run('git', ['merge-base', 'main', BOARD_REF], { cwd: f.bare })).code, 1, 'mainと共通の祖先を持たない');
  assert.ok(pushes.length >= 9);
  for (const args of pushes) assert.ok(!args.some(arg => /^(?:\+|-f$|--force|--mirror)/.test(arg)), args.join(' '));
});

// ---- 契約: 後から確定した点（設計書 §3.3 の後半） ----

test('契約: countsとomittedはsharedPathsも数え、優先順位は最後とする', async t => {
  const f = await fixture(t);
  const shared = ['docs/openapi.json', 'Docs/Task-List/2026-12.md', 'frontend/app/locales/ja/common.json'];
  const few = await f.board.brief({ cmp: CMP_A, paths: ['docs/features/x.md', ...shared] });
  assert.deepEqual(few.sharedPaths, shared);
  assert.deepEqual([few.counts.sharedPaths, few.omitted.sharedPaths], [3, 0]);

  const owner = randomUUID();
  await f.commit(claimFiles([claimDoc({ cmp: CMP_A, owner, paths: ['docs/features/own/'] })]));
  const many = Array.from({ length: 300 }, (_, i) => `frontend/app/locales/ja/part-${i}.json`);
  const result = await cli(f.a, 'brief', '--cmp', CMP_A, '--owner', owner, '--paths', many.join(','));
  const brief = parseOk(result);
  assert.ok([...result.stdout].length <= 8000);
  assert.equal(brief.mine.length, 1, 'sharedPathsより担当を優先する');
  assert.equal(brief.counts.sharedPaths, 300);
  assert.ok(brief.omitted.sharedPaths > 0);
  assert.equal(brief.counts.sharedPaths - brief.omitted.sharedPaths, brief.sharedPaths.length);
});

test('契約: パス1本は300字まで', async t => {
  const f = await fixture(t);
  const path = length => `docs/features/${'\u{20BB7}'.repeat(length - 14)}`;
  const { id } = await claim(f.board, randomUUID(), [path(300)]);
  assert.deepEqual((await f.show(`claims/${id}.json`)).paths, [path(300)]);
  await refused(f, claim(f.board, randomUUID(), [path(301)]), '301字');
  await assert.rejects(f.board.brief({ cmp: CMP_A, paths: [path(301)] }));
});

test('契約: conflictsは担当1件につき1要素で、最初の組とoverlapCountを示す', async t => {
  const f = await fixture(t);
  const paths = ['docs/features/free/', `${DIR}One.vue`, `${DIR}Two.vue`];
  const { id } = await claim(f.board, randomUUID(), paths);
  const { conflicts, counts } = await f.board.brief({ cmp: CMP_B, paths: ['docs/x.md', DIR, `${DIR}Two.vue`] });
  assert.deepEqual(conflicts.map(c => [c.id, c.path, c.requested, c.overlapCount]), [[id, `${DIR}One.vue`, DIR, 3]]);
  assert.equal(counts.conflicts, 1);
});

test('契約: ownerを省いたbriefのmineは、その戦役の担当すべて', async t => {
  const f = await fixture(t);
  const [one, two] = [randomUUID(), randomUUID()];
  const first = await claim(f.board, one, ['docs/features/one/']);
  const second = await claim(f.board, two, ['docs/features/two/']);
  await claim(f.board, randomUUID(), ['docs/features/three/'], { cmp: CMP_B });
  const mine = async options => (await f.board.brief({ cmp: CMP_A, ...options })).mine.map(c => c.id).sort();
  assert.deepEqual(await mine({}), [first.id, second.id].sort());
  assert.deepEqual(await mine({ owner: one }), [first.id]);
});

test('契約: 自分の既存の担当と重なるclaimも拒否する', async t => {
  const f = await fixture(t);
  const owner = randomUUID();
  await claim(f.board, owner, [DIR]);
  await refused(f, claim(f.board, owner, [FILE]), '自分の担当', namesConflict(CMP_A, DIR));
});

test('契約: takeoverは期限前でも認め、記録を残してreviewAtを取り直す', async t => {
  const f = await fixture(t);
  const doc = claimDoc();
  await f.commit(claimFiles([doc]));
  const owner = randomUUID();
  const evidence = '証'.repeat(500);
  await refused(f, f.board.mutate('takeover', { id: doc.id, owner, evidence: `${evidence}拠` }), '証拠501字');
  await refused(f, f.board.mutate('takeover', { id: doc.id, owner, evidence: '  ' }), '空白だけの証拠');
  const remaining = async () => (Date.parse((await f.show(`claims/${doc.id}.json`)).reviewAt) - Date.now()) / HOUR;
  await f.board.mutate('takeover', { id: doc.id, owner, evidence, reviewHours: 72 });
  assert.ok(Math.abs(await remaining() - 72) < 0.1);
  const { takeover, reviewAt: _reviewAt, ...rest } = await f.show(`claims/${doc.id}.json`);
  const { reviewAt: _old, ...original } = doc;
  assert.deepEqual(rest, { ...original, owner });
  assert.deepEqual([takeover.from, takeover.evidence], [doc.owner, evidence]);
  assert.ok(Math.abs(Date.now() - Date.parse(takeover.at)) < 60_000);

  // 記録付きの担当も続けて読み書きできる
  await f.board.mutate('takeover', { id: doc.id, owner: randomUUID(), evidence: EVIDENCE });
  assert.ok(Math.abs(await remaining() - 24) < 0.1, '既定は24時間');
  assert.equal((await f.board.brief({ cmp: CMP_B })).mine[0].takeover.from, owner);
});

test('契約: 再回答と空白だけの本文を拒否し、無い項目はキーごと省く', async t => {
  const f = await fixture(t);
  const owner = randomUUID();
  const { id } = await ask(f.board, owner);
  assert.deepEqual(Object.keys(await f.show(`requests/${id}.json`)).sort(), ['createdAt', 'from', 'id', 'state', 'text', 'to']);
  const answer = text => f.board.mutate('answer', { id, cmp: CMP_B, owner, text });
  for (const blank of [' ', '\u3000']) {
    await refused(f, claim(f.board, owner, [FILE], { summary: blank }), '空白だけのsummary');
    await refused(f, ask(f.board, owner, { text: blank }), '空白だけのtext');
    await refused(f, answer(blank), '空白だけのanswer');
  }
  await answer('一度目');
  await refused(f, answer('二度目'), '再回答');
  assert.equal((await f.show(`requests/${id}.json`)).answer, '一度目');
});

test('契約: initは冪等で、既にあれば何も変えない', async t => {
  const f = await fixture(t, { initialize: false });
  const first = await f.board.init();
  assert.deepEqual(first, { action: 'init', created: true, head: await f.head() });
  const { head } = await claim(f.board, randomUUID(), [FILE]);
  assert.deepEqual(parseOk(await cli(f.b, 'init')), { action: 'init', created: false, head });
  assert.equal(await f.head(), head);
});

test('契約: pushは初回を含めて最大8回', async t => {
  const f = await fixture(t);
  let pushes = 0;
  const failUntil = limit => new SessionBoard(f.a, beforePush(async n => {
    pushes = n;
    if (n < limit) throw new Error('送信不能');
  }));
  await refused(f, claim(failUntil(Infinity), randomUUID(), [FILE]), '送信不能が続く');
  assert.equal(pushes, 8);
  const { id } = await claim(failUntil(8), randomUUID(), [FILE]);
  assert.equal(pushes, 8);
  assert.deepEqual((await f.claims()).map(c => c.id), [id]);
});

test('契約: 末尾/の無いパスに配下は無く、同名のディレクトリとは重なる', async t => {
  const f = await fixture(t);
  await claim(f.board, randomUUID(), ['docs/features/bar']);
  await claim(f.board, randomUUID(), ['docs/features/bar/baz']);
  assert.equal((await f.claims()).length, 2);
  const { conflicts } = await f.board.brief({ cmp: CMP_B, paths: ['docs/features/bar/'] });
  assert.equal(conflicts.length, 2);
});

test('契約: 想定外のファイルがあれば壊れたデータとして失敗する', async t => {
  const f = await fixture(t);
  const misplaced = claimDoc();
  for (const [path, value] of [['memo.txt', 'x\n'], ['claims/memo.json', {}], [`claims/C-${randomUUID()}.json`, misplaced]]) {
    await f.commit({ [path]: value });
    await refused(f, f.board.brief({ cmp: CMP_A }), path);
    await refused(f, claim(f.board, randomUUID(), ['docs/features/x/']), path);
    await f.commit({ [path]: null });
  }
  await f.board.brief({ cmp: CMP_A }); // 対照
});
