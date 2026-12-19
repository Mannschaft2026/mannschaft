// 認可の機械巡回試験の集計スクリプト（authz-matrix-patrol-aggregate.mjs）の異常系の試験（戦役 CMP-261216-0851 AC-21）。
// 報告0件・shard 欠落・同じ shard の重複（旧報告の混入）・runid の空と混在・shard 番号の不一致・巡回途中失敗・件数の不一致・
// （--ledger）報告の違反集合と台帳の行の不一致・1 ファイル内の別の実行の連結のいずれでも非0で終わり、正常な報告だけが 0 で終わる。
import assert from 'node:assert/strict';
import { mkdtemp, rm, writeFile, readdir } from 'node:fs/promises';
import { readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import test from 'node:test';

const execFileAsync = promisify(execFile);
const script = fileURLToPath(new URL('./authz-matrix-patrol-aggregate.mjs', import.meta.url));

const VIOLATION = ['GET', '/api/v1/x', 'OUTSIDER', 'OUTSIDER_2XX'];

// 到達率の目標判定の分母（集計スクリプトと同じく、分類台帳の正常対照の対象 GET を区分ごとに数える）。各区分の分母を 4 shard に割り振る
const classificationFile = fileURLToPath(new URL('../docs/security/authz_scope_in_classification.tsv', import.meta.url));
const DENOMINATOR = {};
for (const l of readFileSync(classificationFile, 'utf8').split(/\r?\n/)) {
  if (!l || l.startsWith('#')) continue;
  const c = l.split('\t');
  if (c[0] !== 'GET' || c[3] === 'UNDETERMINED' || (c[3] === 'ADMIN' && c[6].startsWith('SYSTEM_ADMIN:'))) continue;
  DENOMINATOR[c[3]] = (DENOMINATOR[c[3]] || 0) + 1;
}
const GOAL_CLASSES = ['SCOPE_MEMBER', 'PUBLIC', 'ADMIN', 'SELF', 'DELEGATED'];
const shareOf = (total, shard) => Math.floor(total / 4) + (Number(shard) < total % 4 ? 1 : 0);
// 既定の到達率の行: 各区分の分母を割り振り、ADMIN だけ各 shard 1 件を未到達（unreached・uncontrolled 1 件ずつ）にする
function defaultReach(shard) {
  return GOAL_CLASSES.map((cls) => {
    const n = shareOf(DENOMINATOR[cls] || 0, shard);
    return `reach\t${cls}\t${n}\t${cls === 'ADMIN' ? n - 1 : n}`;
  });
}

// 検算がすべて通る 1 shard 分の報告（巡回 AuthzMatrixPatrolBase#report が必ず書く行をすべて持つ）
function report(shard, runid, { violations = [VIOLATION], end = true, endShard = shard, extra = [], prepend = '', append = '', reach, bare = false } = {}) {
  // bare: meta shard・runid・end の 3 行だけ（集計データが欠けた報告。Codex 5回目の検分の指摘1の再現）
  const body = bare ? [] : [
    'meta\trowsInShard\t10',
    'meta\trowsPatrolled\t10',
    'meta\trowsUnmapped\t0',
    'meta\tcalls\t4',
    'meta\twritesCalled\t0',
    'meta\twritesNotCalled\t0',
    'meta\texistenceTargets\t0',
    'meta\texistenceMatched\t0',
    'meta\tconfusionTargets\t0',
    'meta\tconfusionCalls\t0',
    'meta\tconfusionSkippedMixed\t0',
    'meta\tmillis\t100',
    'timing\tjvmUptimeAtStart\t1\t1000',
    'meta\tclientCalls\t4',
    'meta\twriteRestores\t0',
    'meta\twriteControlsCalled\t0',
    'meta\twriteControlsSucceeded\t0',
    `runinfo\t${shard}\tserial=1\tpid=1\tteamA=1`,
    'coverage\tAUTH_REQUIRED\t10\t8',
    'skip\tAUTH_REQUIRED\tNO_URL\t2',
    'census\tADMIN\tSUCCESS\t3',
    'census\tADMIN\tDENIED\t1',
    'subject\tADMIN\tSUCCESS\t3',
    'subject\tOUTSIDER\tDENIED\t1',
    ...(reach ?? defaultReach(shard)),
    'unreached\tADMIN\tGET\t/api/v1/y\tNOT_FOUND',
    'uncontrolled\tGET\t/api/v1/y\tADMIN\tDENIED\t404',
    'observe\tSUPPORTER\tPUBLIC\tSUCCESS\t1',
    'observe2xx\tGET\t/api/v1/z',
    ...violations.map((v) => `violation\t${v.join('\t')}\tevidence`),
    ...extra,
  ];
  const lines = [`meta\tshard\t${shard}`, `runid\t${runid}\t${shard}`, ...body];
  if (end) lines.push(`end\t${endShard}`);
  // prepend・append: ファイルの前後に連結する生の文字列（別の実行の報告の連結・混入の試験。Codex 4回目の検分の指摘）
  return prepend + lines.join('\n') + '\n' + append;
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
      await writeFile(join(dir, `ledger-shard${s}.tsv`), eol(`#runid\t${lid}\t${s}\n${rows.join('\n')}\n${build.ledgerAppend?.[s] ?? ''}`));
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
  const f = await fixture(t, { opts: { 2: { extra: ['subject\tGUEST\tSUCCESS\t5'] } } });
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

// ---- 1 ファイルの中の構造（別の実行の報告・台帳の連結）も検査する（Codex 4回目の検分の指摘） ----

// 別の実行（run-OLD）の、途中で落ちた（end 行の無い）shard 1 の報告
const OLD_PARTIAL = report(1, 'run-OLD', { violations: [['GET', '/api/v1/old', 'MEMBER', 'MEMBER_ON_ADMIN_2XX']], end: false });

test('正常な報告の末尾に別の実行の途中報告が連結されたら非0（Codex の再現・通常の集計）', async (t) => {
  const f = await fixture(t, { opts: { 1: { append: OLD_PARTIAL } } });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /report-shard1\.tsv の end 行が最後の行でない|report-shard1\.tsv に runid 行が 2 件ある/);
});

test('--ledger: 正常な報告の末尾に別の実行の途中報告が連結されたら非0で、台帳を出さない（Codex の再現）', async (t) => {
  const f = await fixture(t, { opts: { 1: { append: OLD_PARTIAL } } });
  const r = await run(f, ['--ledger']);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /report-shard1\.tsv/);
  assert.equal(r.out, '');
});

test('runid 行が 2 件・end 行が 2 件・end 行の後ろに行がある報告は非0', async (t) => {
  // 同じ実行の報告どうしの連結（runid が同じでも 2 件は不可）
  const twice = await fixture(t, { opts: { 2: { append: report(2, 'run-1', { violations: [] }) } } });
  assert.match((await run(twice)).err, /report-shard2\.tsv に runid 行が 2 件ある/);
  const twoEnds = await fixture(t, { opts: { 2: { append: 'end\t2\n' } } });
  assert.match((await run(twoEnds)).err, /report-shard2\.tsv に end 行が 2 件ある/);
  const afterEnd = await fixture(t, { opts: { 3: { append: 'coverage\tOUTSIDER_2XX\t1\t1\n' } } });
  const r = await run(afterEnd, ['--ledger']);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /report-shard3\.tsv の end 行が最後の行でない/);
});

test('先頭が meta shard 行でない・2 行目が runid 行でない報告は非0（前に別の内容が連結された）', async (t) => {
  const head = await fixture(t, { opts: { 0: { prepend: 'violation\tGET\t/api/v1/old\tMEMBER\tMEMBER_ON_ADMIN_2XX\tevidence\n' } } });
  assert.match((await run(head)).err, /report-shard0\.tsv の先頭行が/);
});

test('集計の値を持つ行（meta 等）が同じキーで 2 件ある報告・知らない種類の行がある報告は非0', async (t) => {
  const dupMeta = await fixture(t, { opts: { 1: { extra: ['meta\tcalls\t9'] } } });
  const r1 = await run(dupMeta);
  assert.notEqual(r1.code, 0);
  assert.match(r1.err, /report-shard1\.tsv に同じキーの行が 2 件ある（.*meta calls）/);
  const dupCoverage = await fixture(t, { opts: { 1: { extra: ['coverage\tAUTH_REQUIRED\t10\t10'] } } });
  assert.match((await run(dupCoverage, ['--ledger'])).err, /同じキーの行が 2 件ある（.*coverage AUTH_REQUIRED）/);
  const unknown = await fixture(t, { opts: { 1: { extra: ['garbage\tx'] } } });
  assert.match((await run(unknown)).err, /種類 "garbage" を知らない/);
});

test('--ledger: 台帳（ledger-shard）に別の実行の台帳が連結されたら非0', async (t) => {
  const f = await fixture(t, { ledgerAppend: { 2: '#runid\trun-OLD\t2\nGET\t/api/v1/old\tMEMBER\tMEMBER_ON_ADMIN_2XX\t理由\n' } });
  const r = await run(f, ['--ledger']);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /ledger-shard2\.tsv に #runid 行が 2 件ある/);
  assert.equal(r.out, '');
});

// ---- 必須の集計行・組ごとの件数・--ledger での同じ検算（Codex 5回目の検分の指摘1） ----

test('集計データが欠けた報告（meta shard・runid・end の 3 行だけ）は非0（Codex の再現・通常の集計）', async (t) => {
  const f = await fixture(t, { opts: { 1: { bare: true, violations: [] } } });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /report-shard1\.tsv: 必須の meta 行が無い/);
  assert.match(r.err, /report-shard1\.tsv: 必須の coverage 行が 1 件も無い/);
  assert.match(r.err, /report-shard1\.tsv: 必須の runinfo 行が無い/);
});

test('--ledger: 集計データが欠けた報告からは台帳を出さない（Codex の再現）', async (t) => {
  const f = await fixture(t, { opts: { 1: { bare: true, violations: [] } } });
  const r = await run(f, ['--ledger']);
  assert.notEqual(r.code, 0);
  assert.match(r.err, /必須の meta 行が無い/);
  assert.match(r.err, /台帳を書き出さない/);
  assert.equal(r.out, '');
});

test('--ledger: 応答件数の不一致・未到達の件数の不一致は、通常の集計と同じ検算で非0になり台帳を出さない（Codex の再現）', async (t) => {
  const counts = await fixture(t, { opts: { 2: { extra: ['subject\tGUEST\tSUCCESS\t5'] } } });
  const r1 = await run(counts, ['--ledger']);
  assert.notEqual(r1.code, 0);
  assert.match(r1.err, /応答の分類の合計/);
  assert.equal(r1.out, '');
  const unreached = await fixture(t, { opts: { 3: { extra: ['unreached\tADMIN\tGET\t/api/v1/w\tNOT_FOUND'] } } });
  const r2 = await run(unreached, ['--ledger']);
  assert.notEqual(r2.code, 0);
  assert.match(r2.err, /未到達の件数/);
  assert.equal(r2.out, '');
});

test('組ごとの件数の不一致は、合算で打ち消し合っても非0（区分別・主体別・meta calls）', async (t) => {
  // shard 1 は区分別が 1 多く、shard 2 は主体別が 1 多い。合算では区分別＝主体別になる
  const f = await fixture(t, { opts: { 1: { extra: ['census\tSELF\tSUCCESS\t1'] }, 2: { extra: ['subject\tGUEST\tSUCCESS\t1'] } } });
  const r = await run(f);
  assert.notEqual(r.code, 0);
  assert.doesNotMatch(r.err, /応答の分類の合計が区分別/);
  assert.match(r.err, /report-shard1\.tsv: 応答の分類の区分別 5・主体別 4・meta calls 4 が一致しない/);
  assert.match(r.err, /report-shard2\.tsv: 応答の分類の区分別 4・主体別 5・meta calls 4 が一致しない/);
});

// ---- 到達率の目標判定は 5 区分すべて（DELEGATED を含む）80% 以上で、未達は非0（Codex 5回目の検分の指摘2） ----

// shard 0 の cls の到達率の行を、成立 ok に差し替える（未到達・入力生成不能の件数も合わせ、到達率の判定だけが落ちるようにする）
function reachWith(cls, ok) {
  const n = shareOf(DENOMINATOR[cls], 0);
  const lines = defaultReach(0).map((l) => (l.startsWith(`reach\t${cls}\t`) ? `reach\t${cls}\t${n}\t${ok}` : l));
  const missed = n - ok;
  return { reach: lines, extra: [...Array(missed)].flatMap((_, i) => [`uncontrolled\tGET\t/api/v1/m${i}\t${cls}\tDENIED\t404`,
    ...(cls.includes('/') ? [] : [`unreached\t${cls}\tGET\t/api/v1/m${i}\tNOT_FOUND`])]) };
}

test('DELEGATED の到達率が 80% 未満なら非0（通常の集計・--ledger）。80% 以上なら 0', async (t) => {
  const total = DENOMINATOR.DELEGATED;
  const n0 = shareOf(total, 0);
  // 全体の成立が 80% を割るよう、shard 0 の成立を減らす（他の shard は全件成立）
  const okLow = Math.max(0, n0 - (Math.floor(total * 0.2) + 1));
  const low = await fixture(t, { opts: { 0: reachWith('DELEGATED', okLow) } });
  const r1 = await run(low);
  assert.notEqual(r1.code, 0);
  assert.match(r1.err, /到達率の目標（80%）: DELEGATED が未達/);
  assert.doesNotMatch(r1.out, /別枠/);
  const r2 = await run(low, ['--ledger']);
  assert.notEqual(r2.code, 0);
  assert.match(r2.err, /DELEGATED が未達/);
  assert.equal(r2.out, '');
  // ちょうど 80% 以上（全体の 20% 未満の未到達）なら合格
  const okHigh = n0 - Math.floor(total * 0.2);
  const high = await fixture(t, { opts: { 0: reachWith('DELEGATED', okHigh) } });
  const r3 = await run(high);
  assert.equal(r3.code, 0, r3.err);
  assert.match(r3.out, /DELEGATED[^\n]*達成/);
});

test('ほかの区分の未達・分母が台帳と不一致・分母 0 も非0', async (t) => {
  const total = DENOMINATOR.SCOPE_MEMBER;
  const low = await fixture(t, { opts: { 0: reachWith('SCOPE_MEMBER', Math.max(0, shareOf(total, 0) - (Math.floor(total * 0.2) + 1))) } });
  assert.match((await run(low)).err, /SCOPE_MEMBER が未達/);
  const denom = await fixture(t, { opts: { 3: { reach: defaultReach(3).filter((l) => !l.startsWith('reach\tPUBLIC\t')).concat('reach\tPUBLIC\t1\t1') } } });
  assert.match((await run(denom)).err, /PUBLIC が分母が台帳\(\d+\)と不一致/);
  const zero = await fixture(t, { opts: Object.fromEntries([0, 1, 2, 3].map((s) => [s, { reach: defaultReach(s).filter((l) => !l.startsWith('reach\tSELF\t')) }])) });
  assert.match((await run(zero)).err, /SELF が分母0件/);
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
