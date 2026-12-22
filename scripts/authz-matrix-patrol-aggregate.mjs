#!/usr/bin/env node
// 認可の機械巡回試験（戦役 CMP-261216-0851）の 4 shard の報告を合算して表示する。
// 使い方: node scripts/authz-matrix-patrol-aggregate.mjs [--ledger]
//   既定: backend/build/authz-patrol/report-shard*.tsv を合算し、応答の分類・認可到達率・違反件数を出力する。
//   --ledger: 再生成モード（環境変数 AUTHZ_PATROL_REGENERATE=1）で書き出された ledger-shard*.tsv を 1 本にまとめ、
//             例外台帳の本文（ヘッダつき）として標準出力へ出す。リダイレクトで src/test/resources/authz_patrol/known_violations.tsv へ置く。
// 説明: docs/security/authz_matrix_patrol.md
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
// --dir <報告のあるディレクトリ> で別の場所（例: 検証コピーから写した証跡）を読める。既定は backend/build/authz-patrol
const dirArg = process.argv.indexOf('--dir');
const dir = dirArg >= 0 ? path.resolve(process.argv[dirArg + 1]) : path.join(root, 'backend', 'build', 'authz-patrol');
// 行末は \r\n（Windows の Files.write・autocrlf の写し）と \n の両方を受ける。\n だけで分けると shard 番号や列の末尾に \r が残り、
// 正常な報告が「番号の不一致」「台帳との不一致」で赤になる（Codex 2回目の検分の指摘2）
const readLines = (f) => fs.readFileSync(f, 'utf8').split(/\r?\n/);
const files = (prefix) => (fs.existsSync(dir) ? fs.readdirSync(dir) : []).filter((f) => f.startsWith(prefix)).sort().map((f) => path.join(dir, f));

// shard 0〜3 のファイルが同一実行（runid が一致）で、各 shard ちょうど 1 本ずつ揃っているか確かめる。不足・重複・混在なら失敗させる（AC-21）。
// 同じ shard 番号の報告が 2 本（旧報告の写しなど）あると、後から読んだ方で上書きされて重複が見えなくなるので、shard ごとに数える。
// ファイル名・ヘッダー・（報告なら）end 行の shard 番号が一致しないもの、runid が空のものも失敗にする。
// failOnMissingEnd: end 行の無い報告をここで失敗にする（--ledger。書き出してから気づいても遅い）。
//
// 1 ファイルの中の構造も検査する（Codex 4回目の検分の指摘。以前は runid 行・end 行を find() で最初の 1 件だけ見たので、
// 正常な報告の末尾に別の実行の途中報告を連結しても通った）:
//   報告: 先頭の非空行が `meta\tshard\t<N>`、2 行目が `runid` 行。runid 行・end 行はそれぞれちょうど 1 件（end 行は無いことはあり得るが
//         2 件以上は不可）で、end 行は最後の非空行。行の種類は既知のものだけ。集計の値を持つ行（meta・coverage・skip 等）は、
//         同じキーの行が 1 ファイルに 2 件以上あってはならない（巡回は種類ごとに Map から 1 回ずつ書くので、重なりは連結・混入の印）。
//   台帳: 先頭の非空行が `#runid` 行で、`#runid` 行はちょうど 1 件。
// 行の種類 → 一意であるべきキーの列数（種類の列を含む）。null は一覧の行（同じ内容が複数あり得る。例: uncontrolled は同じ行が 2 件出る）。
const REPORT_KINDS = {
  meta: 2, runid: 1, end: 1, timing: 2, runinfo: 1, coverage: 2, skip: 3, census: 3, subject: 3, reach: 2,
  resource: 2, rowchange: 2, observe: 4, childExcluded: 3, seed: 2, violation: 5,
  uncontrolled: null, unreached: null, unsupported: null, observe2xx: null, adminDelegated: null,
};
function requireReportStructure(name, lines, shard, fail) {
  const body = lines.filter((l) => l.trim() !== '');
  if (body[0] !== `meta\tshard\t${shard}`) fail(`${name} の先頭行が \`meta<TAB>shard<TAB>${shard}\` でない（${JSON.stringify(body[0] ?? '')}）。報告の先頭が欠けた・別のファイルと連結された恐れ。`);
  if (!(body[1] ?? '').startsWith('runid\t')) fail(`${name} の 2 行目が runid 行でない。`);
  const runids = body.filter((l) => l.startsWith('runid\t')).length;
  if (runids !== 1) fail(`${name} に runid 行が ${runids} 件ある（ちょうど 1 件であるべき。別の実行の報告が連結された恐れ）。`);
  const ends = body.filter((l) => l.startsWith('end\t')).length;
  if (ends > 1) fail(`${name} に end 行が ${ends} 件ある（ちょうど 1 件であるべき。別の実行の報告が連結された恐れ）。`);
  if (ends === 1 && !body[body.length - 1].startsWith('end\t')) fail(`${name} の end 行が最後の行でない（end 行の後ろに ${body.length - 1 - body.findIndex((l) => l.startsWith('end\t'))} 行ある。別の実行の報告が連結された恐れ）。`);
  const seen = new Map();
  body.forEach((l, i) => {
    const c = l.split('\t');
    if (!(c[0] in REPORT_KINDS)) fail(`${name} の ${i + 1} 行目の種類 ${JSON.stringify(c[0])} を知らない（壊れた・別形式の報告の恐れ）。`);
    const n = REPORT_KINDS[c[0]];
    if (n === null) return;
    const key = c.slice(0, n).join('\t');
    if (seen.has(key)) fail(`${name} に同じキーの行が 2 件ある（${seen.get(key)} 行目と ${i + 1} 行目: ${key.replaceAll('\t', ' ')}）。別の実行の報告が連結された恐れ。`);
    seen.set(key, i + 1);
  });
}
function requireLedgerStructure(name, lines, fail) {
  const body = lines.filter((l) => l.trim() !== '');
  if (!(body[0] ?? '').startsWith('#runid\t')) fail(`${name} の先頭行が #runid 行でない。`);
  const heads = body.filter((l) => l.startsWith('#runid\t')).length;
  if (heads !== 1) fail(`${name} に #runid 行が ${heads} 件ある（ちょうど 1 件であるべき。別の実行の台帳が連結された恐れ）。`);
}
function requireSameRun(list, kind, headerPrefix, fileRe, needEnd, failOnMissingEnd = false) {
  const byShard = new Map();
  const fail = (msg) => { console.error(`${kind}: ${msg}`); process.exit(1); };
  for (const f of list) {
    const name = path.basename(f);
    const m = name.match(fileRe);
    if (!m) fail(`${name} のファイル名が規定の形（${fileRe.source}）でない（旧報告の写し・残骸の恐れ）。消してから全 shard を同じ実行で走らせること。`);
    const lines = readLines(f);
    const head = lines.find((l) => l.startsWith(headerPrefix));
    if (!head) fail(`${name} に runid が無い（古い形式の残骸）。巡回をやり直すこと。`);
    const [, id = '', shard = ''] = head.split('\t');
    if (id.trim() === '') fail(`${name} の runid が空（同じ実行かを確かめられない）。巡回をやり直すこと。`);
    if (shard !== m[1]) fail(`${name} のヘッダーの shard 番号（${shard}）がファイル名の shard 番号（${m[1]}）と一致しない。`);
    if (needEnd) {
      const end = lines.find((l) => l.startsWith('end\t'));
      // end 行が無いもの（途中で落ちた報告）は、通常の集計では表を出し切ってから赤にし（後段の problems）、--ledger では書き出す前に赤にする
      if (!end && failOnMissingEnd) fail(`${name} に end 行が無い（巡回の途中で失敗した不完全な報告）。台帳を書き出さない。`);
      if (end && end.split('\t')[1] !== m[1]) fail(`${name} の end 行の shard 番号（${end.split('\t')[1]}）がファイル名の shard 番号（${m[1]}）と一致しない。`);
    }
    if (needEnd) requireReportStructure(name, lines, m[1], fail);
    else requireLedgerStructure(name, lines, fail);
    const n = Number(m[1]);
    if (byShard.has(n)) fail(`shard ${n} の報告が 2 本以上ある（${byShard.get(n).name} と ${name}）。旧報告の混入の恐れ。各 shard ちょうど 1 本にすること。`);
    byShard.set(n, { id, name });
  }
  const shards = [...byShard.keys()].sort();
  if (shards.join(',') !== '0,1,2,3') fail(`shard 0〜3 が揃っていない（あるもの: ${shards.join(',') || 'なし'}）。全 shard を同じ実行で走らせること。`);
  const ids = new Set([...byShard.values()].map((v) => v.id));
  if (ids.size !== 1) fail('shard の runid が混在している（別の実行の結果が混ざっている）。残骸を消して全 shard を同じ実行で走らせること。');
  return [...ids][0];
}
const REPORT_FILE = /^report-shard(\d+)\.tsv$/;
const LEDGER_FILE = /^ledger-shard(\d+)\.tsv$/;

// --ledger: 台帳の行は書き出す前に、下の通常の集計と同じ検算（必須の集計行・件数の一致・到達率の判定など）を同じコードで通す。
// 以前は台帳の照合だけで 0 で終わり、件数が合わない報告・集計行の欠けた報告からも台帳を作れた（Codex 5回目の検分の指摘1）。
// 表は標準エラーへ出し、標準出力には台帳の本文だけを、検算がすべて通ったときにだけ書く。
const LEDGER_MODE = process.argv.includes('--ledger');
let ledgerOutput = null;
if (LEDGER_MODE) {
  const toErr = new console.Console(process.stderr);
  console.log = (...a) => toErr.log(...a);
  console.table = (...a) => toErr.table(...a);
}
if (LEDGER_MODE) {
  const ledgerFiles = files('ledger-shard');
  if (ledgerFiles.length === 0) {
    console.error('ledger-shard*.tsv が無い。AUTHZ_PATROL_REGENERATE=1 で巡回を走らせること。');
    process.exit(1);
  }
  const ledgerRun = requireSameRun(ledgerFiles, '台帳', '#runid\t', LEDGER_FILE, false);
  // 台帳の書き出しでも、報告の完全性（各 shard ちょうど 1 本・runid 非空・shard 番号の一致・end 行あり）を確かめてから書く。
  // 以前は end 行の検査より前に exit(0) で終わり、途中で落ちた shard を含む実行から台帳を作れてしまった（Codex 2回目の検分の指摘1）
  const reportRun = requireSameRun(files('report-shard'), '報告', 'runid\t', REPORT_FILE, true, true);
  if (ledgerRun !== reportRun) { console.error('台帳と報告の runid が違う（別の実行）。'); process.exit(1); }
  const lines = ledgerFiles.flatMap((f) => readLines(f).filter((l) => l && !l.startsWith('#')));
  // 台帳の行（キー 4 列）は、報告の違反集合と完全一致しなければ書き出さない。生成元の ledger-shard が欠けた・差し替わった
  // （例: 報告に違反 1 件・台帳はヘッダーのみ）まま、違反の抜けた台帳を正常に作れてしまった（Codex 3回目の検分の指摘3）
  const keyOf = (c) => c.slice(0, 4).join('\t');
  const reported = files('report-shard').flatMap((f) => readLines(f).filter((l) => l.startsWith('violation\t')))
    .map((l) => keyOf(l.split('\t').slice(1)));
  const reportedSet = new Set(reported);
  const ledgerKeys = lines.map((l) => l.split('\t'));
  const malformed = ledgerKeys.filter((c) => c.length < 5 || c.slice(0, 5).some((v) => v.trim() === ''));
  if (malformed.length) {
    console.error(`台帳の行の列が足りない・空の列がある（${malformed.length} 行。例: ${malformed[0].join(' ')}）。台帳を書き出さない。`);
    process.exit(1);
  }
  const ledgerSet = new Set(ledgerKeys.map(keyOf));
  if (ledgerSet.size !== new Set(lines).size) {
    console.error('台帳に同じ違反（キー 4 列）が理由違いで 2 行以上ある。台帳を書き出さない。');
    process.exit(1);
  }
  const onlyReport = [...reportedSet].filter((k) => !ledgerSet.has(k));
  const onlyLedger = [...ledgerSet].filter((k) => !reportedSet.has(k));
  if (onlyReport.length || onlyLedger.length) {
    console.error(`報告の違反集合（${reportedSet.size} 件）と台帳の行（${ledgerSet.size} 件）が一致しない。台帳を書き出さない。`);
    for (const k of onlyReport.slice(0, 20)) console.error(`  - 報告にあって台帳に無い: ${k.replaceAll('\t', ' ')}`);
    for (const k of onlyLedger.slice(0, 20)) console.error(`  - 台帳にあって報告に無い: ${k.replaceAll('\t', ' ')}`);
    process.exit(1);
  }
  ledgerOutput = ['# 認可の機械巡回試験の例外台帳（戦役 CMP-261216-0851）。実測の違反集合と完全一致で緑にする（AC-11）。説明と更新手順: docs/security/authz_matrix_patrol.md',
    '# 列（タブ区切り）: method\tpath\tsubject\tinvariant\treason', ...[...new Set(lines)].sort()];
}

const reports = files('report-shard');
if (reports.length === 0) {
  console.error('report-shard*.tsv が無い。先に ./gradlew authzPatrolTest を走らせること。');
  process.exit(1);
}
if (!LEDGER_MODE) requireSameRun(reports, '報告', 'runid\t', REPORT_FILE, true);
// 検算の失敗は problems に貯め、表を出し切ったあとで非0終了にする（生成済みの報告は消さない。不完全な集計を正常扱いしない）
const problems = [];
// 巡回の途中で落ちた shard の報告（最後の end 行が無い）は不完全なので赤にする（AC-21）
for (const f of reports) {
  const lines = readLines(f).filter(Boolean);
  if (!lines.some((l) => l.startsWith('end\t'))) problems.push(`${path.basename(f)} に end 行が無い（巡回の途中で失敗した不完全な報告）`);
}
// 必須の集計行（AC-21。Codex 5回目の検分の指摘1）: 巡回（AuthzMatrixPatrolBase#report）が各組で必ず書く行が欠けた報告は不完全。
// 「meta shard・runid・end の 3 行だけ」の報告が、合算すると件数の検算をすべて素通りして 0 で終わった。
// 各組で、必須の meta のキー・timing の jvmUptimeAtStart・runinfo がちょうど揃い、coverage・census・subject・reach が 1 件以上あり、
// 応答の分類の区分別合計＝主体別合計＝meta calls（組ごとの件数の一致。合算だけだと組どうしの過不足が打ち消し合う）であることを確かめる。
const REQUIRED_META = ['shard', 'rowsInShard', 'rowsPatrolled', 'rowsUnmapped', 'calls', 'writesCalled', 'writesNotCalled',
  'existenceTargets', 'existenceMatched', 'confusionTargets', 'confusionCalls', 'confusionSkippedMixed', 'millis', 'clientCalls',
  'writeRestores', 'writeControlsCalled', 'writeControlsSucceeded'];
const REQUIRED_KINDS = ['coverage', 'census', 'subject', 'reach'];
for (const f of reports) {
  const name = path.basename(f);
  const rows = readLines(f).filter(Boolean).map((l) => l.split('\t'));
  const metaOf = new Map(rows.filter((c) => c[0] === 'meta').map((c) => [c[1], c[2]]));
  const missingMeta = REQUIRED_META.filter((k) => !metaOf.has(k));
  if (missingMeta.length) problems.push(`${name}: 必須の meta 行が無い（${missingMeta.join(', ')}）`);
  for (const [k, v] of metaOf) if (k !== 'shard' && !/^\d+$/.test(v ?? '')) problems.push(`${name}: meta ${k} の値が非負の整数でない（${JSON.stringify(v)}）`);
  if (!rows.some((c) => c[0] === 'timing' && c[1] === 'jvmUptimeAtStart')) problems.push(`${name}: 必須の timing jvmUptimeAtStart 行が無い`);
  if (!rows.some((c) => c[0] === 'runinfo')) problems.push(`${name}: 必須の runinfo 行が無い`);
  for (const k of REQUIRED_KINDS) if (!rows.some((c) => c[0] === k)) problems.push(`${name}: 必須の ${k} 行が 1 件も無い（集計データが欠けた報告）`);
  const sum = (kind, col) => rows.filter((c) => c[0] === kind).reduce((a, c) => a + Number(c[col]), 0);
  const byClass = sum('census', 3);
  const bySubj = sum('subject', 3);
  const calls = Number(metaOf.get('calls'));
  if (byClass !== bySubj || byClass !== calls) problems.push(`${name}: 応答の分類の区分別 ${byClass}・主体別 ${bySubj}・meta calls ${metaOf.get('calls')} が一致しない`);
  for (const c of rows.filter((r) => ['coverage', 'reach'].includes(r[0]))) {
    const [n, ok] = [Number(c[2]), Number(c[3])];
    if (!Number.isInteger(n) || !Number.isInteger(ok) || ok < 0 || ok > n) problems.push(`${name}: ${c[0]} ${c[1]} の件数が不正（対象 ${c[2]} / 成立・検査 ${c[3]}）`);
  }
}
const meta = {};
const coverage = {};
const skips = {};
const census = {};
const bySubject = {};
const reach = {};
const violations = [];
const uncontrolled = [];
const unreached = [];
const unsupportedKinds = [];
const resourcesMade = {};
const rowchange = {};
const observe = {};
const observed2xx = [];
const childExcluded = {};
const adminDelegated = {};
const seed = {};
const add = (o, k, n) => { o[k] = (o[k] || 0) + n; };
for (const f of reports) {
  for (const line of readLines(f).filter(Boolean)) {
    const c = line.split('\t');
    switch (c[0]) {
      case 'meta': if (c[1] !== 'shard') add(meta, c[1], Number(c[2])); break;
      case 'coverage': { const r = (coverage[c[1]] ??= [0, 0]); r[0] += Number(c[2]); r[1] += Number(c[3]); break; }
      case 'skip': add((skips[c[1]] ??= {}), c[2], Number(c[3])); break;
      case 'census': add(census[c[1]] ??= {}, c[2], Number(c[3])); break;
      case 'subject': add(bySubject[c[1]] ??= {}, c[2], Number(c[3])); break;
      case 'reach': { const r = (reach[c[1]] ??= [0, 0]); r[0] += Number(c[2]); r[1] += Number(c[3]); break; }
      case 'uncontrolled': uncontrolled.push(c.slice(1)); break;
      case 'unreached': unreached.push(c.slice(1)); break;
      case 'unsupported': unsupportedKinds.push(c.slice(1)); break;
      case 'resource': add(resourcesMade, c[1], Number(c[2])); break;
      case 'violation': violations.push(c.slice(1)); break;
      case 'rowchange': add(rowchange, c[1], Number(c[2])); break;
      // 第2段・主体隊: SUPPORTER・GUEST の観測、子資源の検査から外した行、DELEGATED 行の ADMIN の応答、権限の seed の件数
      case 'observe': add(observe[`${c[1]} ${c[2]}`] ??= {}, c[3], Number(c[4])); break;
      case 'observe2xx': observed2xx.push(c.slice(1)); break;
      case 'childExcluded': add(childExcluded, `${c[1]} ${c[2]}`, Number(c[3])); break;
      case 'adminDelegated': add(adminDelegated, c[3], 1); break;
      case 'seed': seed[c[1]] = c.slice(2).join(' → '); break;
      default: break;
    }
  }
}
const kinds = ['SUCCESS', 'DENIED', 'INVALID_INPUT', 'UNRESOLVED', 'SERVER_ERROR', 'GATE_BLOCKED'];
const sumKinds = (m) => Object.fromEntries(kinds.map((k) => [k, Object.values(m).reduce((a, x) => a + (x[k] || 0), 0)]));
console.log(`shard 報告 ${reports.length} 本 / 巡回した行 ${meta.rowsPatrolled} / 要求 ${meta.calls} 件 / 書き込み要求 ${meta.writesCalled} 件（期待拒否主体なしで叩かなかった書き込み行 ${meta.writesNotCalled}）/ 各 shard の所要 ms 合計 ${meta.millis}`);
console.log('\n[応答の分類（全体）]');
console.table(sumKinds(census));
console.log('[応答の分類（区分別）]');
console.table(census);
console.log('[応答の分類（主体別）]');
console.table(bySubject);
console.log('[認可到達率（GET の対象で ADMIN（SELF は本人）が 2xx を受けた割合。運営専用は除く）]');
const reachRows = {};
for (const [k, [n, ok]] of Object.entries(reach)) reachRows[k] = { 対象: n, 成立: ok, 入力生成不能: n - ok, 到達率: `${n ? ((100 * ok) / n).toFixed(1) : '-'}%` };
console.table(reachRows);
// 到達率の分母は、分類台帳上の正常対照の対象 GET 全件（URL を作れない・未対応・未解決も含む。運営専用・UNDETERMINED は除く）に固定する。
// 分母が 0 件の区分は達成扱いにしない。目標は SCOPE_MEMBER・PUBLIC・ADMIN・SELF・DELEGATED の 5 区分すべてが 80% 以上（AC-10）。
// 未達・分母 0・分母が台帳と不一致はいずれも検算の失敗（非0）にする。以前は表に「未達」と出すだけで終了コードに効かず、
// DELEGATED は無条件に「別枠」と表示して判定から外していた（Codex 5回目の検分の指摘2）。
const classificationFile = path.join(root, 'docs', 'security', 'authz_scope_in_classification.tsv');
const expectedDenominator = {};
for (const l of readLines(classificationFile)) {
  if (!l || l.startsWith('#')) continue;
  const c = l.split('\t');
  if (c[0] !== 'GET' || c[3] === 'UNDETERMINED' || (c[3] === 'ADMIN' && c[6].startsWith('SYSTEM_ADMIN:'))) continue;
  add(expectedDenominator, c[3], 1);
}
const TARGET = 80;
const goalRows = {};
for (const cls of ['SCOPE_MEMBER', 'PUBLIC', 'ADMIN', 'SELF', 'DELEGATED']) {
  const [n, ok] = reach[cls] || [0, 0];
  const denom = expectedDenominator[cls] || 0;
  const rate = n ? (100 * ok) / n : 0;
  const note = n === 0 ? '分母0件（達成扱いにしない）' : n !== denom ? `分母が台帳(${denom})と不一致（達成扱いにしない）` : rate >= TARGET ? '達成' : '未達';
  if (note !== '達成') problems.push(`到達率の目標（${TARGET}%）: ${cls} が${note}（分母 台帳 ${denom} / 巡回 ${n}、成立 ${ok}、${rate.toFixed(1)}%）`);
  goalRows[cls] = { 分母_台帳: denom, 分母_巡回: n, 成立: ok, 到達率: `${rate.toFixed(1)}%`, 目標80: note };
}
console.log('[到達率の目標判定（分母は分類台帳の正常対照対象 GET 全件に固定）]');
console.table(goalRows);
const reasonTable = {};
for (const u of unreached) { const cls = u[0]; const reason = u[3]; ((reasonTable[cls] ??= {})[reason] = (reasonTable[cls][reason] || 0) + 1); }
console.log('[未到達の GET の理由区分（推定）]');
console.table(reasonTable);
if (Object.keys(resourcesMade).length) { console.log('[作った実在資源（種別ごとの件数。保持者×テナント×shard）]'); console.table(resourcesMade); }
const uns = {};
for (const u of unsupportedKinds) (uns[u[0]] ??= new Set()).add(u[1]);
if (Object.keys(uns).length) { console.log('[資源の種別で作れなかったもの（未対応）]'); console.table(Object.fromEntries(Object.entries(uns).map(([k, v]) => [k, [...v][0]]))); }
else console.log('[資源の種別で作れなかったもの（未対応）] なし');
if (process.argv.includes('--unreached')) { for (const u of unreached) console.log(['unreached', ...u].join('\t')); }
const byInv = {};
for (const v of violations) add(byInv, v[3], 1);
console.log('[不変条件ごとの違反件数]');
console.table(byInv);
console.log('[不変条件ごとの網羅（対象行／検査した行／飛ばした行。飛ばした行は合格に数えない）]');
const cov = {};
for (const [inv, [t, ch]] of Object.entries(coverage)) cov[inv] = { 対象: t, 検査: ch, 飛ばした: t - ch, 理由: JSON.stringify(skips[inv] || {}) };
console.table(cov);
console.log(`存在秘匿: 対象 ${meta.existenceTargets} / 一致 ${meta.existenceMatched}。種別取り違え: 対象 ${meta.confusionTargets} / 要求 ${meta.confusionCalls} / 混在で対象外 ${meta.confusionSkippedMixed}`);
console.log(`ハンドラを引けなかった行: ${meta.rowsUnmapped}`);
console.log(`実際に発行した要求（MockMvc）: ${meta.clientCalls ?? '-'} 件（判定エンジンの集計 ${meta.calls} 件と一致するのは、行単位の未解決が無いとき）。書き込みで状態が変わって復元した回数: ${meta.writeRestores ?? '-'}。書き込みの正常対照: 要求 ${meta.writeControlsCalled ?? 0} / 成立 ${meta.writeControlsSucceeded ?? 0}`);
if (Object.keys(rowchange).length) { console.log('[書き込み巡回で行数が変わったテーブル]'); console.table(rowchange); }
console.log(`\n違反 ${violations.length} 件。5xx = ${byInv.SERVER_5XX || 0} 件。入力生成不能 ${uncontrolled.length} 件。`);
if (Object.keys(observe).length) {
  console.log('\n[観測: SCOPE_MEMBER・PUBLIC の GET を SUPPORTER・GUEST で叩いた応答（違反にしない。AC-18）]');
  console.table(observe);
  console.log(`  うち 2xx: ${observed2xx.length} 件（報告の observe2xx 行）`);
}
if (Object.keys(childExcluded).length) { console.log('[子資源の検査から外した行（要否・資源種別。AC-12）]'); console.table(childExcluded); }
if (Object.keys(adminDelegated).length) { console.log('[DELEGATED 行で ADMIN が受けた status（権限の seed の効き目）]'); console.table(adminDelegated); }
if (Object.keys(seed).length) { console.log('[権限の seed（最初の組。前 → 後）]'); console.table(seed); }

// ---- 検算（AC-21）: 件数が各組の合計と一致することを確かめる ----
// ① 各報告ごと: 不変条件の「対象 − 検査 = 飛ばした理由の合計」
for (const f of reports) {
  const cov = {}; const sk = {};
  for (const line of readLines(f).filter(Boolean)) {
    const c = line.split('\t');
    if (c[0] === 'coverage') { cov[c[1]] = Number(c[2]) - Number(c[3]); }
    if (c[0] === 'skip') sk[c[1]] = (sk[c[1]] || 0) + Number(c[3]);
  }
  for (const inv of new Set([...Object.keys(cov), ...Object.keys(sk)])) {
    if ((cov[inv] || 0) !== (sk[inv] || 0)) problems.push(`${path.basename(f)}: 不変条件 ${inv} の飛ばした行 ${cov[inv] || 0} と理由の合計 ${sk[inv] || 0} が一致しない`);
  }
}
// ② 応答の分類は、区分別の合計と主体別の合計が一致する
const totalOf = (m) => Object.values(m).reduce((a, x) => a + Object.values(x).reduce((b, n) => b + n, 0), 0);
if (totalOf(census) !== totalOf(bySubject)) problems.push(`応答の分類の合計が区分別 ${totalOf(census)} と主体別 ${totalOf(bySubject)} で一致しない`);
// ③ 入力生成不能（uncontrolled）の件数は到達率の（対象 − 成立）の合計と、未到達の GET（unreached。区分名に / を含まない基本区分だけ）の件数は
//    基本区分の（対象 − 成立）の合計と一致し、理由区分の合計は未到達の件数と一致する
const missed = (pred) => Object.entries(reach).filter(([k]) => pred(k)).reduce((a, [, [n, ok]]) => a + n - ok, 0);
if (uncontrolled.length !== missed(() => true)) problems.push(`入力生成不能の件数 ${uncontrolled.length} が到達率の対象−成立の合計 ${missed(() => true)} と一致しない`);
if (unreached.length !== missed((k) => !k.includes('/'))) problems.push(`未到達の件数 ${unreached.length} が基本区分の到達率の対象−成立の合計 ${missed((k) => !k.includes('/'))} と一致しない`);
const reasonTotal = Object.values(reasonTable).reduce((a, m) => a + Object.values(m).reduce((b, n) => b + n, 0), 0);
if (reasonTotal !== unreached.length) problems.push(`未到達の理由区分の合計 ${reasonTotal} が未到達の件数 ${unreached.length} と一致しない`);
// ④ 主体別観測の 2xx 件数は observe2xx 行の件数と一致する
const observe2xxCounted = Object.values(observe).reduce((a, m) => a + (m.SUCCESS || 0), 0);
if (observe2xxCounted !== observed2xx.length) problems.push(`観測の 2xx 件数 ${observe2xxCounted} が observe2xx 行 ${observed2xx.length} 件と一致しない`);
// ⑤ 違反は例外台帳と完全一致（新しい違反も、台帳にあって出なくなった違反も赤）
const ledgerPath = path.join(root, 'backend', 'src', 'test', 'resources', 'authz_patrol', 'known_violations.tsv');
const ledgerArg = process.argv.indexOf('--ledger-file');
const ledgerFile = ledgerArg >= 0 ? path.resolve(process.argv[ledgerArg + 1]) : ledgerPath;
if (LEDGER_MODE) {
  // 台帳の再生成では、例外台帳（正本）との違いは想定内（新しい台帳を作る目的）。報告の違反集合と生成元の台帳の一致は上で確かめた
  const uniq = new Set(violations.map((c) => c.slice(0, 4).join('\t')));
  if (uniq.size !== violations.length) problems.push(`違反の重複: 行 ${violations.length} / 一意 ${uniq.size}`);
} else if (fs.existsSync(ledgerFile)) {
  const keyOf = (c) => c.slice(0, 4).join('\t');
  const known = new Set(readLines(ledgerFile).filter((l) => l && !l.startsWith('#')).map((l) => keyOf(l.split('\t'))));
  const actual = new Set(violations.map(keyOf));
  const fresh = [...actual].filter((k) => !known.has(k));
  const gone = [...known].filter((k) => !actual.has(k));
  console.log(`\n[例外台帳との照合] 違反 ${actual.size} / 台帳 ${known.size} / 新しい違反 ${fresh.length} / 台帳にあって出なかった ${gone.length}`);
  for (const k of fresh) problems.push(`新しい違反（台帳に無い）: ${k.replaceAll('\t', ' ')}`);
  for (const k of gone) problems.push(`台帳にあるが出なかった違反: ${k.replaceAll('\t', ' ')}`);
  if (actual.size !== violations.length) problems.push(`違反の重複: 行 ${violations.length} / 一意 ${actual.size}`);
} else problems.push(`例外台帳が無い: ${ledgerFile}`);
if (problems.length) {
  console.error(`\n集計の検算に失敗した（${problems.length} 件）。不完全な集計を正常結果として扱わない:`);
  for (const p of problems) console.error(`  - ${p}`);
  if (LEDGER_MODE) console.error('台帳を書き出さない。');
  process.exit(1);
}
console.log('\n集計の検算: 全件一致');
if (LEDGER_MODE) process.stdout.write(ledgerOutput.join('\n') + '\n');
