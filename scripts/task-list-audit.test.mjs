import test from 'node:test';
import assert from 'node:assert/strict';
import { auditExitCode, auditRows, loadOpenPulls, unpackPages, parseArgs } from './task-list-audit.mjs';

const id = 'CMP-261229-1255';
const row = (id, state = 'P3 実装中') => ({
  id,
  line: `| ${id} | 題 | ${state} | — | 条件 | [実装 #43](../evidence/${id}.json) | — |`,
});
const pulls = [
  { number: 1, title: id, body: null, paths: [] },
  {
    number: 2,
    title: 'まとめて申告',
    body: '',
    paths: [`docs/task-list/changes/${id}--20261229T035522Z--035727.md`, `docs/evidence/${id}.json`],
  },
  { number: 3, title: '関連', body: 'CMP-0100', paths: [] },
];

test('本文の言及と申告ファイルを区別し、同じ案件の分担を全件残す', () => {
  const claims = ['a', 'b'].map((owner) => ({ cmp: id, owner, paths: [owner] }));
  const [result, legacy] = auditRows({
    rows: [row(id), row('CMP-010')],
    claims,
    pulls,
    paths: new Set([`docs/evidence/${id}-real.md`]),
    ids: [id, 'CMP-010'],
  });
  assert.deepEqual(result.mentions, [1]);
  assert.deepEqual(result.updates, [2]);
  assert.deepEqual(
    result.claims.map((c) => c.owner),
    ['a', 'b'],
  );
  assert.deepEqual(result.records, [`docs/evidence/${id}-real.md`]);
  assert.deepEqual(result.references, [43]);
  assert.deepEqual(legacy.mentions, []);
});

test('実効台帳の状態で抽出。明示した完了行は照合でき、未知のIDは未登録', () => {
  const opts = { rows: [row(id, '完了'), row('CMP-010', 'P1 実機検証待ち')], claims: [], pulls: [], paths: new Set() };
  assert.deepEqual(
    auditRows(opts).map((r) => r.id),
    ['CMP-010'],
  );
  assert.equal(auditRows({ ...opts, ids: [id] })[0].state, '完了');
  assert.equal(auditRows({ ...opts, ids: ['CMP-999'] })[0].state, '未登録');
});

test('改名前の証拠も照合し、ファイル一覧の欠落や取得失敗を空にしない', async () => {
  const open = [{ number: 1, title: '変更', changedFiles: 1 }];
  const get = async () => [{ filename: 'new', previous_filename: 'old' }];
  assert.deepEqual((await loadOpenPulls(get, open))[0].paths, ['new', 'old']);
  await assert.rejects(loadOpenPulls(async () => [], open));
  await assert.rejects(
    loadOpenPulls(async () => {
      throw new Error('取得失敗');
    }, open),
    /取得失敗/,
  );
});

test('全ページをまとめ、総件数の不一致を拒否する', () => {
  const pages = [1, 2].map((id) => ({ total_count: 2, check_runs: [{ id }] }));
  assert.deepEqual(unpackPages(pages), { check_runs: [{ id: 1 }, { id: 2 }] });
  assert.throws(() => unpackPages(pages.slice(0, 1)));
  assert.deepEqual(unpackPages([{ total_count: 1, workflow_runs: [{ id: 2 }] }]), [{ id: 2 }]);
  assert.deepEqual(unpackPages([[], [{ id: 1 }]]), [{ id: 1 }]);
});

test('PRとIDを一意に指定しない入力は照合しない', () => {
  assert.deepEqual(parseArgs([id, '--pr', '43']), { ids: [id], pr: 43 });
  for (const args of [[], ['--active', id], ['--pr', '2'], [id, '--pr', '-1'], [id, 'CMP-010', '--pr', '3']]) {
    assert.throws(() => parseArgs(args));
  }
});

test('通常の PR は一覧を使い、改名と件数超過だけ REST で補完する', async () => {
  const files = (path, changeType) => ({ nodes: [{ path, changeType }], pageInfo: { hasNextPage: false } });
  const open = [
    { number: 1, changedFiles: 1, files: files('a', 'MODIFIED') },
    { number: 2, changedFiles: 1, files: files('b', 'RENAMED') },
    { number: 3, changedFiles: 2, files: files('c', 'MODIFIED') },
  ];
  const calls = [];
  const result = await loadOpenPulls(async (path) => {
    calls.push(path);
    return path.startsWith('pulls/2/')
      ? [{ filename: 'b', previous_filename: 'e' }]
      : [{ filename: 'c' }, { filename: 'd' }];
  }, open);
  assert.equal(calls.length, 2);
  assert.deepEqual(
    result.map((p) => p.paths),
    [['a'], ['b', 'e'], ['c', 'd']],
  );
  await assert.rejects(loadOpenPulls(async () => [{ filename: 'c' }], open.slice(2)));
});

test('未登録でも公開中の申告・担当を捨てず、登録済みと区別する', () => {
  const claims = [{ cmp: id, owner: 'a' }];
  const items = auditRows({ rows: [], claims, pulls, paths: [], ids: [id] });
  assert.deepEqual(items[0].updates, [2]);
  assert.deepEqual(items[0].claims, claims);
  assert.equal(items[0].state, '未登録');
  assert.equal(auditExitCode({ items }), 2);
  assert.equal(auditExitCode({ items: [{ state: '未登録', updates: [] }] }), 1);
});

test('PR候補だけでは成功しない。担当の分担だけでは競合しない', () => {
  const items = [{ claims: [{ cmp: id }], updates: [], state: 'P1 実装中' }];
  assert.equal(auditExitCode({ items }), 0);
  assert.equal(auditExitCode({ items, implementation: { evidenceValidated: false } }), 3);
  assert.equal(auditExitCode({ items, implementation: { evidenceValidated: true } }), 0);
});

test('小文字・下線付きの証跡を照合し、IDの部分一致を除外', () => {
  const paths = ['docs/evidence/cmp-261229-1255_note.md', 'docs/evidence/CMP-261229-1255-real.md'];
  const [item] = auditRows({
    rows: [row(id)],
    claims: [],
    paths,
    pulls: [
      { number: 4, title: id + '0', paths },
      { number: 5, title: 'cmp-261229-1255_確認', paths: [] },
    ],
  });
  assert.deepEqual(item.mentions, [5]);
  assert.deepEqual(item.records, paths);
  assert.deepEqual(item.updates, [4]);
});

test('改名前のパス欠落、同一ファイルの重複取得を拒否', async () => {
  const open = [{ number: 1, changedFiles: 1 }];
  await assert.rejects(loadOpenPulls(async () => [{ filename: 'new', status: 'renamed' }], open));
  await assert.rejects(
    loadOpenPulls(async () => [{ filename: 'x' }, { filename: 'x' }], [{ number: 1, changedFiles: 2 }]),
  );
});

test('重複行と適用できない申告を正常な実効台帳として報告しない', async () => {
  const { singleFileLedger } = await import('./task-list-ledger.mjs');
  const { checkedRows } = await import('./task-list-audit.mjs');
  const ledger = singleFileLedger(row(id).line);
  assert.equal(checkedRows(ledger).length, 1);
  assert.throws(() => checkedRows(singleFileLedger([row(id).line, row(id).line].join('\n'))), /重複/);
  assert.throws(() => checkedRows({ ...ledger, changes: { problems: [{ message: '不正な申告' }] } }), /不正な申告/);
});
