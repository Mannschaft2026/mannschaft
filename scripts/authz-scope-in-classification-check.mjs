#!/usr/bin/env node
// 認可の5区分 分類台帳 docs/security/authz_scope_in_classification.tsv の検査器（戦役 CMP-261216-0851）。
//
// 検査する内容:
//   1. 台帳のキー（method + path）の集合が、元 TSV（docs/features/early_release/scope-in-screen-apis.tsv）の
//      scope=in の行のキー集合と完全一致する（欠落・余剰・重複なし）
//   2. 区分・スコープの取得元・判定方法が許された値で、handler と根拠が空でない
//   3. UNDETERMINED（区分が未確定）と UNRESOLVED（対応する Controller のハンドラが見つからない）の件数を出す
//   4. 区分ごと・判定方法ごと・取得元ごとの件数を出す
//
// 使い方: node scripts/authz-scope-in-classification-check.mjs [--strict] [--ledger <台帳.tsv>] [--source <元.tsv>]
//   既定では、構造の違反（1・2）だけが exit 1。未確定の残りは件数を出すだけで exit 0。
//   --strict を付けると、UNDETERMINED・UNRESOLVED が1件でもあれば exit 1（受け入れ条件 AC-2 の確認用）。
// 依存パッケージなし。CI は backend-ci.yml の detect ジョブが全 PR・merge group で走らせ、gate（Compile & Test）が判定する。

import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

export const DEFAULT_LEDGER = 'docs/security/authz_scope_in_classification.tsv';
export const DEFAULT_SOURCE = 'docs/features/early_release/scope-in-screen-apis.tsv';

export const CLASSIFICATIONS = ['PUBLIC', 'SELF', 'SCOPE_MEMBER', 'ADMIN', 'DELEGATED', 'UNDETERMINED'];
export const SCOPE_SOURCES = ['PATH', 'QUERY', 'BODY', 'MULTIPART', 'RESOURCE_LOOKUP', 'NONE'];
export const DECISION_METHODS = ['MARKER', 'CODE_READ', 'MAP'];
export const UNRESOLVED = 'UNRESOLVED';
const COLUMNS = ['method', 'path', 'handler', 'classification', 'scope_source', 'decision_method', 'rationale'];
const HTTP_METHODS = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE'];

/** コメント行（# 始まり）と空行を除いた行を、タブで割った配列にする。 */
export function parseTsv(text) {
  return text
    .split(/\r?\n/)
    .map((line, i) => ({ line, no: i + 1 }))
    .filter(({ line }) => line.trim() !== '' && !line.startsWith('#'))
    .map(({ line, no }) => ({ no, cells: line.split('\t') }));
}

const keyOf = (method, path) => method + ' ' + path;

/** 元 TSV の scope=in の行のキー（method path）。列は method, path, scope, ... */
export function readSourceKeys(text) {
  const keys = [];
  for (const { cells } of parseTsv(text)) {
    if (cells[2] === 'in') keys.push(keyOf(cells[0], cells[1]));
  }
  return keys;
}

/** 台帳の検査。違反の文言と統計を返す（ファイルは読まない純関数）。 */
export function checkLedger(ledgerText, sourceKeys) {
  const errors = [];
  const rows = parseTsv(ledgerText);
  const seen = new Map();
  const stats = {
    rows: rows.length,
    byClassification: {},
    byDecisionMethod: {},
    byScopeSource: {},
    undetermined: 0,
    unresolved: 0,
  };
  const bump = (bucket, name) => {
    bucket[name] = (bucket[name] ?? 0) + 1;
  };

  for (const { no, cells } of rows) {
    const where = '行 ' + no;
    if (cells.length !== COLUMNS.length) {
      errors.push(where + ': 列数が ' + cells.length + '（' + COLUMNS.length + ' 列が必要）');
      continue;
    }
    const [method, path, handler, classification, scopeSource, decisionMethod, rationale] = cells;
    if (!HTTP_METHODS.includes(method)) errors.push(where + ': method が不正: ' + method);
    if (!path.startsWith('/')) errors.push(where + ': path が / で始まらない: ' + path);
    const key = keyOf(method, path);
    if (seen.has(key)) errors.push(where + ': キーが重複（行 ' + seen.get(key) + ' と同じ）: ' + key);
    else seen.set(key, no);

    const handlers = handler.split(';').map((h) => h.trim());
    if (handler.trim() === '') errors.push(where + ': handler が空');
    else if (handlers.some((h) => h === '')) errors.push(where + ': handler に空の要素がある（; の前後）: ' + handler);
    if (!CLASSIFICATIONS.includes(classification)) errors.push(where + ': 区分が不正: ' + classification);
    const sources = scopeSource.split('+');
    for (const s of sources) {
      if (!SCOPE_SOURCES.includes(s)) errors.push(where + ': スコープの取得元が不正: ' + s);
    }
    if (sources.includes('NONE') && sources.length > 1) errors.push(where + ': NONE は他の取得元と併記できない: ' + scopeSource);
    if (new Set(sources).size !== sources.length) errors.push(where + ': スコープの取得元が重複: ' + scopeSource);
    if (!DECISION_METHODS.includes(decisionMethod)) errors.push(where + ': 判定方法が不正: ' + decisionMethod);
    if (rationale.trim() === '') errors.push(where + ': 根拠が空');
    if (classification === 'UNDETERMINED' && !rationale.startsWith('UNDETERMINED')) {
      errors.push(where + ': UNDETERMINED の根拠は理由を UNDETERMINED: で始めて書く');
    }

    bump(stats.byClassification, classification);
    bump(stats.byDecisionMethod, decisionMethod);
    for (const s of sources) bump(stats.byScopeSource, s);
    if (classification === 'UNDETERMINED') stats.undetermined += 1;
    if (handlers.includes(UNRESOLVED)) stats.unresolved += 1;
  }

  const sourceSet = new Set(sourceKeys);
  if (sourceSet.size !== sourceKeys.length) errors.push('元 TSV の scope=in の行にキーの重複がある');
  const missing = [...sourceSet].filter((k) => !seen.has(k));
  const extra = [...seen.keys()].filter((k) => !sourceSet.has(k));
  for (const k of missing) errors.push('台帳に欠落（元 TSV にあるが台帳に無い）: ' + k);
  for (const k of extra) errors.push('台帳に余剰（元 TSV に無い）: ' + k);
  stats.sourceRows = sourceSet.size;
  return { errors, stats };
}

function formatBucket(bucket) {
  return Object.entries(bucket)
    .sort((a, b) => b[1] - a[1])
    .map(([k, v]) => k + '=' + v)
    .join(' ');
}

export function main(argv) {
  const opts = { strict: false, ledger: DEFAULT_LEDGER, source: DEFAULT_SOURCE };
  for (let i = 0; i < argv.length; i += 1) {
    if (argv[i] === '--strict') opts.strict = true;
    else if (argv[i] === '--ledger') opts.ledger = argv[++i];
    else if (argv[i] === '--source') opts.source = argv[++i];
    else {
      console.error('不明な引数: ' + argv[i]);
      return 2;
    }
  }
  let ledgerText;
  let sourceText;
  try {
    ledgerText = readFileSync(opts.ledger, 'utf8');
    sourceText = readFileSync(opts.source, 'utf8');
  } catch (error) {
    console.error('ファイルを読めなかった: ' + error.message);
    return 1;
  }
  const sourceKeys = readSourceKeys(sourceText);
  if (sourceKeys.length === 0) {
    console.error('元 TSV から scope=in の行を1件も読めなかった（' + opts.source + '）');
    return 1;
  }
  const { errors, stats } = checkLedger(ledgerText, sourceKeys);

  console.log('分類台帳: ' + stats.rows + ' 行 / 元 TSV の scope=in: ' + stats.sourceRows + ' 行');
  console.log('区分: ' + formatBucket(stats.byClassification));
  console.log('判定方法: ' + formatBucket(stats.byDecisionMethod));
  console.log('スコープの取得元: ' + formatBucket(stats.byScopeSource));
  console.log('UNDETERMINED: ' + stats.undetermined + ' 件 / UNRESOLVED: ' + stats.unresolved + ' 件');

  if (errors.length > 0) {
    console.error('分類台帳検査: NG（構造の違反 ' + errors.length + ' 件）');
    for (const message of errors) console.error('  ✗ ' + message);
    return 1;
  }
  if (opts.strict && (stats.undetermined > 0 || stats.unresolved > 0)) {
    console.error('分類台帳検査: NG（--strict。UNDETERMINED ' + stats.undetermined + ' 件・UNRESOLVED ' + stats.unresolved + ' 件が残っている）');
    return 1;
  }
  console.log('分類台帳検査: OK（キー集合は元 TSV と完全一致。値の検査も通った）');
  return 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main(process.argv.slice(2));
}
