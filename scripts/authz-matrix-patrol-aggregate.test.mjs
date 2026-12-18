// 認可の機械巡回試験の集計スクリプト（authz-matrix-patrol-aggregate.mjs）の異常系の試験（戦役 CMP-261216-0851 AC-21）。
// 報告0件・shard 欠落・同じ shard の重複（旧報告の混入）・runid の空と混在・shard 番号の不一致・巡回途中失敗・件数の不一致・
// （--ledger）報告の違反集合と台帳の行の不一致のいずれでも非0で終わり、正常な報告だけが 0 で終わる。
import assert from 'node:assert/strict';
import { mkdtemp, rm, writeFile, readdir } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import test from 'node:test';

const execFileAsync = promisify(execFile);
const script = fileURLToPath(new URL('./authz-matrix-patrol-aggregate.mjs', import.meta.url));

const VIOLATION = ['GET', '/api/v1/x', 'OUTSIDER', 'OUTSIDER_2XX'];

// 検算がすべて通る 1 shard 分の報告
function report(shard, runid, { violations = [VIOLATION], end = true, endShard = shard, extra = [] } = {}) {
  const lines = [
    `meta\tshard\t${shard}`,
    `runid\t${runid}\t${shard}`,
    'meta\trowsPatrolled\t10',
    'meta\tcalls\t4',
    'coverage\tAUTH_REQUIRED\t10\t8',
    'skip\tAUTH_REQUIRED\tNO_URL\t2',
    'census\tADMIN\tSUCCESS\t3',
    'census\tADMIN\tDENIED\t1',
    'subject\tADMIN\tSUCCESS\t3',
    'subject\tOUTSIDER\tDENIED\t1',
    'reach\tADMIN\t4\t3',
    'unreached\tADMIN\tGET\t/api/v1/y\tNOT_FOUND',
    'uncontrolled\tGET\t/api/v1/y\tADMIN\tDENIED\t404',
    'observe\tSUPPORTER\tPUBLIC\tSUCCESS\t1',
    'observe2xx\tGET\t/api/v1/z',
    ...violations.map((v) => `violation\t${v.join('\t')}\tevidence`),
    ...extra,
  ];
  if (end) lines.push(`end\t${endShard}`);
  return lines.join('\n') + '\n';
}

async function fixture(t, build = {}) {
  const dir = await mkdtemp(join(tmpdir(), 'authz-aggregate-'));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const shards = build.shards ?? [0, 1, 2, 3];
  for (const s of shards) {
    // 台帳との照合は 1 件の違反を全 shard が同じ内容で持つ形（重複は一意化して比べる）だと違反の重複になるので shard 0 だけに置く
    const own = s === 0 ? [VIOLATION] : [];
    const opts = { violations: own, ...(build.opts?.[s] ?? {}) };
    const eol = (text) => (build.crlf ? text.replaceAll('\n', '\r\n') : text);
    await writeFile(join(dir, `report-shard${s}.tsv`), eol(report(s, build.runids?.[s] ?? 'run-1', opts)));
    // 再生成モードの台帳（--ledger の入力）。runid は報告と同じ（ledgerRunids で個別に変えられる）
    const lid = build.ledgerRunids?.[s] ?? build.runids?.[s] ?? 'run-1';
    if (!(build.ledgerShards && !build.ledgerShards.includes(s))) {
      // ledgerRows で shard ごとの台帳の行（理由列まで含む文字列の配列）を差し替えられる（報告の違反集合との不一致の試験）
      const rows = build.ledgerRows?.[s] ?? own.map((v) => `${v.join('\t')}\t理由`);
      await writeFile(join(dir, `ledger-shard${s}.tsv`), eol(`#runid\t${lid}\t${s}\n${rows.join('\n')}\n`));
    }
  }
  // 追加の報告（旧報告の写しの混入など）: { name, shard, runid, opts }
  for (const x of build.extraReports ?? []) {
    await writeFile(join(dir, x.name), report(x.shard, x.runid ?? 'run-1', { violations: [], ...(x.opts ?? {}) }));
  }
  const ledger = join(dir, 'known_violations.tsv');
  const ledgerText = build.ledger ?? `# header\n${VIOLATION.join('\t')}\t理由\n`;
  await writeFile(ledger, build.crlf ? ledgerText.replaceAll('\n', '\r\n') : ledgerText);
  return { dir, ledger };
}

async function run({ dir, ledger }, extra = []) {
  try {
    const r = await execFileAsync(process.execPath, [script, '--dir', dir, '--ledger-file', ledger, ...extra]);
    return { code: 0, out: r.stdout, err: r.stderr };
  } catch (e) {
    return { code: e.code, out: e.stdout, err: e.stderr };
  }
}

test('正常: 4 shard が揃い検算が通れば 0', async (t) => {
  const f = await fixture(t);
  const r = await run(f);
  assert.equal(r.code, 0, r.err);
  assert.match(r.out, /集計の検算: 全件一致/);
});

test('報告が 0 件なら非0', async (t) => {
  const f = await fixture(t, { shards: [] });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /report-shard\*\.tsv が無い/);
});

test('1 組（shard）が欠けたら非0。生成済みの報告は消さない', async (t) => {
  const f = await fixture(t, { shards: [0, 1, 3] });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /shard 0〜3 が揃っていない/);
  assert.deepEqual((await readdir(f.dir)).filter((n) => n.startsWith('report-shard')).sort(), ['report-shard0.tsv', 'report-shard1.tsv', 'report-shard3.tsv']);
});

test('runid が混在したら非0', async (t) => {
  const f = await fixture(t, { runids: { 2: 'run-OLD' } });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /runid が混在/);
});

test('同じ shard の旧報告（写し）が混入したら非0（ファイル名が規定の形でない）', async (t) => {
  const f = await fixture(t, { extraReports: [{ name: 'report-shard1.old.tsv', shard: 1, runid: 'run-1' }] });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /report-shard1\.old\.tsv のファイル名が規定の形/);
});

test('同じ shard 番号の報告が 2 本あれば非0（後勝ちの上書きで重複を見落とさない）', async (t) => {
  // 同じ runid の写しでも、shard 1 が 2 本あることを検出する
  const f = await fixture(t, { extraReports: [{ name: 'report-shard01.tsv', shard: '01', runid: 'run-1' }] });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /shard 1 の報告が 2 本以上ある/);
});

test('全報告の runid が空なら非0', async (t) => {
  const f = await fixture(t, { runids: { 0: '', 1: '', 2: '', 3: '' } });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /runid が空/);
});

test('end 行の shard 番号がファイル名と一致しなければ非0', async (t) => {
  const f = await fixture(t, { opts: { 2: { endShard: 3 } } });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /report-shard2\.tsv の end 行の shard 番号（3）がファイル名の shard 番号（2）と一致しない/);
});

test('ヘッダーの shard 番号がファイル名と一致しなければ非0', async (t) => {
  const f = await fixture(t, { shards: [0, 1, 2], extraReports: [{ name: 'report-shard3.tsv', shard: 2, runid: 'run-1' }] });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /report-shard3\.tsv のヘッダーの shard 番号（2）がファイル名の shard 番号（3）と一致しない/);
});

test('巡回の途中で落ちた shard（end 行なし）があれば非0', async (t) => {
  const f = await fixture(t, { opts: { 1: { end: false } } });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /report-shard1\.tsv に end 行が無い/);
});

test('件数の不一致（応答の分類の区分別と主体別）なら非0', async (t) => {
  const f = await fixture(t, { opts: { 2: { extra: ['subject\tADMIN\tSUCCESS\t5'] } } });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /応答の分類の合計/);
});

test('件数の不一致（未到達の件数と到達率）なら非0', async (t) => {
  const f = await fixture(t, { opts: { 3: { extra: ['unreached\tADMIN\tGET\t/api/v1/w\tNOT_FOUND'] } } });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /未到達の件数/);
});

test('件数の不一致（観測の 2xx と observe2xx 行）なら非0', async (t) => {
  const f = await fixture(t, { opts: { 0: { extra: ['observe\tGUEST\tPUBLIC\tSUCCESS\t2'] } } });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /観測の 2xx 件数/);
});

test('飛ばした行の件数が理由の合計と合わなければ非0', async (t) => {
  const f = await fixture(t, { opts: { 1: { extra: ['skip\tAUTH_REQUIRED\tOTHER\t1'] } } });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /飛ばした行/);
});

test('台帳に無い新しい違反・台帳にあって出なかった違反は非0', async (t) => {
  const fresh = await fixture(t, { ledger: '# header\n' });
  const r1 = await run(fresh);
  assert.notEqual(r1.code, 0);
  assert.match(r1.err, /新しい違反/);
  const gone = await fixture(t, { ledger: `${VIOLATION.join('\t')}\t理由\nGET\t/api/v1/gone\tOUTSIDER\tOUTSIDER_2XX\t理由\n` });
  const r2 = await run(gone);
  assert.notEqual(r2.code, 0);
  assert.match(r2.err, /台帳にあるが出なかった違反/);
});

// ---- 台帳の再生成（--ledger）も、報告の完全性を確かめてから書き出す（Codex 2回目の検分の指摘1） ----

test('--ledger: 4 shard が揃えば 0 で台帳の本文を出す', async (t) => {
  const f = await fixture(t);
  const r = await run(f, ['--ledger']);
  assert.equal(r.code, 0, r.err);
  assert.match(r.out, new RegExp(`^${VIOLATION.join('\t')}\t理由$`, 'm'));
});

test('--ledger: end 行の無い報告（途中で落ちた shard）があれば非0で、台帳を出さない', async (t) => {
  const f = await fixture(t, { opts: { 2: { end: false } } });
  const r = await run(f, ['--ledger']);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /report-shard2\.tsv に end 行が無い/);
  assert.doesNotMatch(r.out, /OUTSIDER_2XX/);
});

test('--ledger: 報告の shard が欠けたら非0', async (t) => {
  const f = await fixture(t, { shards: [0, 1, 2], ledgerShards: [0, 1, 2] });
  const r = await run(f, ['--ledger']);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /shard 0〜3 が揃っていない/);
});

test('--ledger: 台帳の shard が欠けたら非0', async (t) => {
  const f = await fixture(t, { ledgerShards: [0, 1, 3] });
  const r = await run(f, ['--ledger']);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /台帳: shard 0〜3 が揃っていない/);
});

test('--ledger: runid が混在したら非0（報告の中・台帳と報告の間）', async (t) => {
  const mixed = await fixture(t, { runids: { 1: 'run-OLD' } });
  const r1 = await run(mixed, ['--ledger']);
  assert.notEqual(r1.code, 0);
  assert.match(r1.err, /runid が混在/);
  const crossed = await fixture(t, { ledgerRunids: { 0: 'run-2', 1: 'run-2', 2: 'run-2', 3: 'run-2' } });
  const r2 = await run(crossed, ['--ledger']);
  assert.notEqual(r2.code, 0);
  assert.match(r2.err, /台帳と報告の runid が違う/);
});

test('--ledger: runid が空・同じ shard の重複・end 行の番号違いは非0', async (t) => {
  const empty = await fixture(t, { runids: { 0: '', 1: '', 2: '', 3: '' } });
  assert.match((await run(empty, ['--ledger'])).err, /runid が空/);
  const dup = await fixture(t, { extraReports: [{ name: 'report-shard01.tsv', shard: '01' }] });
  assert.match((await run(dup, ['--ledger'])).err, /shard 1 の報告が 2 本以上ある/);
  const endNo = await fixture(t, { opts: { 3: { endShard: 0 } } });
  const r = await run(endNo, ['--ledger']);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /report-shard3\.tsv の end 行の shard 番号（0）/);
});

// ---- 台帳の行は報告の違反集合と完全一致しなければ書き出さない（Codex 3回目の検分の指摘3） ----

test('--ledger: 報告に違反 1 件・対応する台帳がヘッダーのみなら非0で、台帳を出さない（Codex の再現）', async (t) => {
  const f = await fixture(t, { ledgerRows: { 0: [] } });
  const r = await run(f, ['--ledger']);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /報告の違反集合（1 件）と台帳の行（0 件）が一致しない/);
  assert.match(r.err, /報告にあって台帳に無い: GET \/api\/v1\/x OUTSIDER OUTSIDER_2XX/);
  assert.equal(r.out, '');
});

test('--ledger: 報告に無い違反が台帳にあれば非0（別の実行・手で足した行の混入）', async (t) => {
  const f = await fixture(t, { ledgerRows: { 1: ['POST\t/api/v1/other\tMEMBER\tMEMBER_ON_ADMIN_2XX\t理由'] } });
  const r = await run(f, ['--ledger']);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /台帳にあって報告に無い: POST \/api\/v1\/other MEMBER MEMBER_ON_ADMIN_2XX/);
  assert.equal(r.out, '');
});

test('--ledger: 台帳の行の列が足りない・同じ違反が理由違いで 2 行なら非0', async (t) => {
  const short = await fixture(t, { ledgerRows: { 0: [VIOLATION.join('\t')] } });
  const r1 = await run(short, ['--ledger']);
  assert.notEqual(r1.code, 0);
  assert.match(r1.err, /列が足りない/);
  const twice = await fixture(t, { ledgerRows: { 0: [`${VIOLATION.join('\t')}\t理由`], 2: [`${VIOLATION.join('\t')}\t別の理由`] } });
  const r2 = await run(twice, ['--ledger']);
  assert.notEqual(r2.code, 0);
  assert.match(r2.err, /理由違いで 2 行以上/);
});

// ---- 行末が CRLF の報告・台帳（Windows で Files.write した出力・autocrlf の写し）も読める（Codex 2回目の検分の指摘2） ----

test('CRLF: 報告と例外台帳が CRLF でも、集計は 0 で検算が通る', async (t) => {
  const f = await fixture(t, { crlf: true });
  const r = await run(f);
  assert.equal(r.code, 0, r.err);
  assert.match(r.out, /集計の検算: 全件一致/);
});

test('CRLF: --ledger も 0 で、書き出す台帳の行に \\r が残らない', async (t) => {
  const f = await fixture(t, { crlf: true });
  const r = await run(f, ['--ledger']);
  assert.equal(r.code, 0, r.err);
  assert.doesNotMatch(r.out, /\r/);
  assert.match(r.out, new RegExp(`^${VIOLATION.join('\t')}\t理由$`, 'm'));
});

test('CRLF: 異常（end 行の欠落）は CRLF でも検出する', async (t) => {
  const f = await fixture(t, { crlf: true, opts: { 1: { end: false } } });
  const r = await run(f, ['--ledger']);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /report-shard1\.tsv に end 行が無い/);
});
