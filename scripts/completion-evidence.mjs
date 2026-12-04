#!/usr/bin/env node
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { gitLedgerReader, readLedger } from './task-list-ledger.mjs';

const MARKDOWN_LINK_PATTERN = /\[[^\]]*\]\(([^)\s]+)(?:\s+[^)]*)?\)/g;

function splitRow(line) {
  const result = [];
  let current = '';
  let escaped = false;
  for (let index = 0; index < line.length; index += 1) {
    const char = line[index];
    if (escaped) {
      current += char;
      escaped = false;
    } else if (char === '\\') {
      if (line[index + 1] === '|') escaped = true;
      else current += char;
    } else if (char === '|') {
      result.push(current.trim());
      current = '';
    } else {
      current += char;
    }
  }
  if (escaped) current += '\\';
  result.push(current.trim());
  if (result[0] === '') result.shift();
  if (result.at(-1) === '') result.pop();
  return result;
}

/**
 * 台帳を解析する。input は旧配置の docs/task-list.md の本文（文字列）か、scripts/task-list-ledger.mjs の readLedger の結果
 * （旧配置・新配置のどちらでもよい。新配置は索引・月別・legacy の全ファイルを横断し、ファイル跨ぎの重複も拒否する）。
 */
export function parseTaskList(input) {
  if (input && typeof input === 'object' && Array.isArray(input.files)) {
    const rows = [];
    const byId = new Map();
    const files = input.layout === 'split' ? input.files : input.files.filter(file => file.path === 'docs/task-list.md');
    for (const file of files) {
      if (typeof file.content !== 'string') throw new Error(`${file.path} が文字列ではありません`);
      for (const row of parseTaskList(file.content).rows) {
        if (byId.has(row.id)) throw new Error(`台帳に ${row.id} の重複があります（${byId.get(row.id).file}, ${file.path}）`);
        const located = { ...row, file: file.path };
        byId.set(row.id, located);
        rows.push(located);
      }
    }
    return { rows, byId, layout: input.layout };
  }
  const markdown = input;
  if (typeof markdown !== 'string') throw new Error('docs/task-list.md が文字列ではありません');
  const rows = [];
  const byId = new Map();
  for (const [lineNumber, line] of markdown.split(/\r?\n/).entries()) {
    if (!/^\s*\|/.test(line)) continue;
    const cells = splitRow(line);
    const id = cells[0];
    if (!/^CMP-(?:\d{6}-\d{4}|\d{3})$/.test(id ?? '')) continue;
    if (cells.length !== 7) throw new Error(`${id} の台帳行は7列ではありません（${lineNumber + 1}行目: ${cells.length}列）`);
    if (byId.has(id)) throw new Error(`docs/task-list.md に ${id} の重複があります`);
    // 状態セル先頭の優先度 P1〜P5（CMP-261106-0049）は state から分離して priority へ持つ（`**P1 保留**` 形も `**` 除去後に処理）。
    const rawState = cells[2].replaceAll('**', '').trim();
    const priorityMatch = /^(P[1-5])\s+/.exec(rawState);
    const row = { id, cells, state: priorityMatch ? rawState.slice(priorityMatch[0].length) : rawState, priority: priorityMatch ? priorityMatch[1] : null, evidence: cells[5], lineNumber, file: 'docs/task-list.md' };
    byId.set(id, row);
    rows.push(row);
  }
  return { rows, byId, layout: 'single' };
}

export function isComplete(state) {
  return /^完了(?:$|[\s（(])/.test(state);
}

function evidenceJsonLink(cell, cmpId) {
  const matches = [...cell.matchAll(MARKDOWN_LINK_PATTERN)].flatMap(([, destination]) => {
    // 索引（docs/task-list.md）から見た evidence/X と、新配置の月別ファイル（docs/task-list/*.md）から見た ../evidence/X は同じ証拠。
    const match = /^(?:\.\/|\.\.\/)?(?:evidence|docs\/evidence)\/(CMP-(?:\d{6}-\d{4}|\d{3}))([^/]*)\.json$/.exec(destination);
    if (!match) return [];
    return [{ path: `docs/evidence/${match[1]}.json`, cmp: match[1], suffix: match[2] }];
  });
  if (matches.length > 1) throw new Error(`${cmpId} の証拠欄に証拠JSONリンクが複数あります`);
  if (matches.length === 1 && (matches[0].path !== `docs/evidence/${cmpId}.json` || matches[0].cmp !== cmpId || matches[0].suffix)) {
    throw new Error(`${cmpId} の証拠JSONリンクがCMP IDと一致しません`);
  }
  return matches[0]?.path ?? null;
}

const TOOLING_PATH = /^(?:scripts\/|\.github\/|\.claude\/|\.agents\/|docs\/|backend\/scripts\/|CLAUDE\.md$|AGENTS\.md$|README\.md$|TEST_CONVENTION\.md$|backend\/\.claudecode\.md$)/;

/** テストコードだけの変更と認めるpath。大文字小文字を区別し、テスト設定（vitest/playwright設定・package.json・build.gradle）は含めない。 */
const TEST_PATH = /^(?:backend\/src\/test\/|frontend\/tests\/|frontend\/(?:app|server|scripts|eslint-rules)\/.+\.(?:spec|test)\.(?:ts|mjs)$)/;
const SCOPES = ['app', 'tooling', 'test-only'];
const NOT_APPLICABLE_SCOPES = new Set(['tooling', 'test-only']);

/** 1pathを app / tooling / test に分類する（先勝ち）。正規形でないpathは常に app とする。 */
function classifyPath(filePath) {
  if (typeof filePath !== 'string' || filePath === '') return 'app';
  if (filePath.startsWith('/') || filePath.startsWith('\\') || filePath.includes('\\')) return 'app';
  if (filePath.split('/').includes('..') || path.posix.normalize(filePath) !== filePath) return 'app';
  // .gitattributes は階層を問わず、docs/ 等の一般規則より先に app とする（台帳限定のルートの変更だけを classifyFile が例外 tooling にする）。
  if (path.posix.basename(filePath) === '.gitattributes') return 'app';
  if (TOOLING_PATH.test(filePath)) return 'tooling';
  if (TEST_PATH.test(filePath)) return 'test';
  return 'app';
}

/** .gitattributes の属性行のパターンが台帳パス（docs/task-list.md・docs/task-list/ 配下）だけを指すか。 */
function isLedgerAttributePattern(pattern) {
  const normalized = pattern.startsWith('/') ? pattern.slice(1) : pattern;
  if (normalized.includes('..') || normalized.startsWith('!')) return false;
  return normalized === 'docs/task-list.md' || normalized.startsWith('docs/task-list/');
}

/**
 * ルートの .gitattributes の変更が、台帳パスに作用する属性行の追加・削除・変更だけか。
 * 差分（patch）が無い・属性行の変更が無い・台帳パス以外の行を含む場合は false（安全側で app）。
 * アプリ素材に作用する属性（例: PNG の eol や binary）の変更を tooling にしないため。
 */
function isLedgerOnlyGitattributesChange(file) {
  if (file.filename !== '.gitattributes' || typeof file.patch !== 'string') return false;
  if (file.previous_filename !== undefined && file.previous_filename !== null) return false;
  let changed = 0;
  let additions = 0;
  let deletions = 0;
  for (const line of file.patch.split(/\r?\n/)) {
    if (!/^[+-]/.test(line)) continue;
    if (line[0] === '+') additions += 1; else deletions += 1;
    const body = line.slice(1).trim();
    if (body === '' || body.startsWith('#')) continue;
    changed += 1;
    if (!isLedgerAttributePattern(body.split(/\s+/)[0])) return false;
  }
  // patch は大きい差分で切り詰められる。ハンクから数えた追加・削除行数が additions・deletions と一致する場合だけ全行を確認できたとみなす。
  if (!Number.isSafeInteger(file.additions) || !Number.isSafeInteger(file.deletions)) return false;
  if (additions !== file.additions || deletions !== file.deletions) return false;
  return changed > 0;
}

function classifyFile(file) {
  if (typeof file === 'string') return [classifyPath(file)];
  if (!file || typeof file !== 'object' || Array.isArray(file)) return ['app'];
  if (isLedgerOnlyGitattributesChange(file)) return ['tooling'];
  const kinds = [classifyPath(file.filename)];
  if (file.previous_filename !== undefined && file.previous_filename !== null) kinds.push(classifyPath(file.previous_filename));
  return kinds;
}

/** 実装PRの変更ファイル（文字列または {filename, previous_filename, status}）から scope を推定する。 */
export function inferImplementationScope(files) {
  if (!Array.isArray(files) || files.length === 0) throw new Error('実装PRの変更ファイル一覧を取得できません');
  let hasTest = false;
  for (const file of files) {
    for (const kind of classifyFile(file)) {
      if (kind === 'app') return 'app';
      if (kind === 'test') hasTest = true;
    }
  }
  return hasTest ? 'test-only' : 'tooling';
}

function parseTimestamp(value, label) {
  if (typeof value !== 'string' || !value.trim()) return null;
  const time = Date.parse(value);
  if (Number.isNaN(time)) throw new Error(`${label} の時刻が不正です: ${value}`);
  return time;
}

/**
 * 実装PRのマージ時点の世代だけで check/status を要約する。
 * 同じhead SHAから後で開かれた別PRのcheck（マージ後に開始）は無視する。
 * マージ時点で実行中だったcheck（マージ前に開始し、マージ後に完了）は実装PRの世代なので最終結果で判定し、
 * まだ未完了なら拒否する（merge queue ではPR自身のcheckの完了前にマージされうる。CMP-261204-1619）。
 */
export function summarizeImplementationChecks({ checkRuns, statuses, mergedAt } = {}) {
  const mergedTime = typeof mergedAt === 'string' ? Date.parse(mergedAt) : Number.NaN;
  if (Number.isNaN(mergedTime)) throw new Error(`実装PRのmergedAtが欠落または不正です: ${mergedAt}`);
  if (!Array.isArray(checkRuns) || !Array.isArray(statuses)) throw new Error('実装PRのcheck/status一覧を取得できません');
  const latestChecks = new Map();
  const inFlightChecks = [];
  for (const check of checkRuns) {
    const name = check?.name;
    const started = parseTimestamp(check?.started_at, `check ${name}`);
    const completed = parseTimestamp(check?.completed_at, `check ${name}`);
    if (completed !== null && completed <= mergedTime) {
      const current = latestChecks.get(name);
      if (!current || completed > current.completed || (completed === current.completed && (check.id ?? 0) > (current.id ?? 0))) {
        latestChecks.set(name, { completed, id: check.id, conclusion: check.conclusion });
      }
    } else if (started !== null && started > mergedTime) {
      // マージ後に開始したcheckは、同じhead SHAから後で開かれた別PRのものでありうるため採らない。
      continue;
    } else if (started === null) {
      throw new Error(`check ${name} は開始時刻が無く、マージ時点の世代か判定できません（started_at=${check?.started_at}, completed_at=${check?.completed_at}）`);
    } else if (completed === null) {
      throw new Error(`check ${name} はマージ時点で実行中で、まだ完了していません。完了後にゲートを再実行すれば最終結果で判定します（started_at=${check?.started_at}）`);
    } else {
      // マージ前に開始しマージ後に完了したcheckは、最終結果（conclusion）をそのまま判定に加える。失敗なら呼び出し側が拒否する。
      inFlightChecks.push({ name, conclusion: check.conclusion });
    }
  }
  const latestStatuses = new Map();
  for (const status of statuses) {
    const created = parseTimestamp(status?.created_at, `status ${status?.context}`);
    if (created === null || created > mergedTime) continue;
    const current = latestStatuses.get(status.context);
    if (!current || created > current.created || (created === current.created && (status.id ?? 0) > (current.id ?? 0))) {
      latestStatuses.set(status.context, { created, id: status.id, state: status.state });
    }
  }
  const summary = [
    ...[...latestChecks.values()].map(check => String(check.conclusion)),
    ...inFlightChecks.map(check => String(check.conclusion)),
    ...[...latestStatuses.values()].map(status => status.state === 'success' ? 'success' : String(status.state)),
  ];
  if (summary.length === 0) throw new Error('実装PRのマージ時点の世代のcheck/statusがありません');
  return summary;
}

/** 証拠JSONへの相対リンクの書き方（evidence/ ./evidence/ ../evidence/ docs/evidence/）を揃えたセル。配置の移行で行が同一と判定されるようにする。 */
function canonicalCell(cell) {
  return cell.replace(/\]\((?:\.\/|\.\.\/)?(?:docs\/)?evidence\/(CMP-(?:\d{6}-\d{4}|\d{3})\.json)/g, '](evidence/$1');
}

/** 行の位置（所在ファイルを含む）を除いた内容が祖先と同一で、参照JSONにもPR差分が無い場合だけmain側の前進と認める。 */
function unchangedFromAncestor(id, baseRow, headRow, ancestor, changed) {
  if (!ancestor) return false;
  const ancestorRow = ancestor.byId.get(id);
  const sameRow = !headRow && !ancestorRow
    || headRow && ancestorRow && headRow.cells.every((cell, index) => canonicalCell(cell) === canonicalCell(ancestorRow.cells[index]));
  if (!sameRow) return false;
  const links = [baseRow, ancestorRow].filter(Boolean).map(row => evidenceJsonLink(row.evidence, id));
  return !links.some(link => link && changed.has(link));
}

/** 完了遷移または変更された完了証拠だけを返す。未変更の過去証拠はAPI取得対象にしない。 */
export function selectEvidencePaths(baseText, headText, changedEvidencePaths = [], options = {}) {
  const base = parseTaskList(baseText);
  const head = parseTaskList(headText);
  const ancestor = options.ancestorTaskList === undefined ? null : parseTaskList(options.ancestorTaskList);
  const changed = changedEvidencePaths instanceof Set ? changedEvidencePaths : new Set(changedEvidencePaths);
  const candidates = new Set();
  for (const [id, oldRow] of base.byId) {
    if (!isComplete(oldRow.state)) continue;
    const newRow = head.byId.get(id);
    if (unchangedFromAncestor(id, oldRow, newRow, ancestor, changed)) continue;
    if (!newRow) throw new Error(`${id}: 過去完了行・証拠を削除できません`);
    const oldLink = evidenceJsonLink(oldRow.evidence, id);
    const newLink = evidenceJsonLink(newRow.evidence, id);
    if (oldLink && !newLink) throw new Error(`${id}: 過去完了の証拠リンクを削除できません`);
    if (oldLink && newLink !== oldLink) throw new Error(`${id}: 過去完了の証拠リンクを差替えできません`);
    if (!oldLink && newLink) candidates.add(newLink);
    if (oldLink && changed.has(oldLink)) candidates.add(oldLink);
  }
  for (const [id, newRow] of head.byId) {
    if (!isComplete(newRow.state)) continue;
    const oldRow = (ancestor ?? base).byId.get(id);
    const link = evidenceJsonLink(newRow.evidence, id);
    if (!oldRow || !isComplete(oldRow.state) || link && !evidenceJsonLink(oldRow.evidence, id)) {
      if (link) candidates.add(link);
    }
  }
  return [...candidates];
}

function evidenceReferences(evidence) {
  const refs = [];
  for (const ac of evidence.acceptanceCriteria ?? []) {
    for (const item of ac.tests ?? []) refs.push(item.evidence);
  }
  for (const stage of Object.values(evidence.stages ?? {})) {
    if (stage?.status === 'passed') refs.push(stage.evidence);
  }
  for (const regression of evidence.regressions ?? []) refs.push(regression.redEvidence, regression.greenEvidence);
  return refs;
}

// リポジトリ移管（kenta-0420/mannschaft から Mannschaft2026/mannschaft）後の名前。旧名は GitHub がリダイレクトするため、
// 過去の証拠URLも同一リポジトリとみなす。名前を増やすときはここだけを直す。GitHub の仕様どおり大文字小文字は区別しない。
const CURRENT_REPOSITORY = 'mannschaft2026/mannschaft';
const REPOSITORY_FORMER_NAMES = ['kenta-0420/mannschaft'];

function repositoryIdentity(name) {
  const lower = String(name).toLowerCase();
  return REPOSITORY_FORMER_NAMES.includes(lower) ? CURRENT_REPOSITORY : lower;
}

export function isSameRepository(actual, expected) {
  if (typeof actual !== 'string' || typeof expected !== 'string') return false;
  return repositoryIdentity(actual) === repositoryIdentity(expected);
}

function validateReference(reference, cmpId, options) {
  if (typeof reference !== 'string' || !reference.trim()) throw new Error(`${cmpId}: 証拠参照が空です`);
  if (/^https:\/\//i.test(reference)) {
    let url;
    try { url = new URL(reference); } catch { throw new Error(`${cmpId}: 証拠URLが不正です`); }
    if (url.hostname !== 'github.com' || !isSameRepository(url.pathname.split('/').slice(1, 3).join('/'), options.repository)) {
      throw new Error(`${cmpId}: 証拠URLは同一GitHubリポジトリを指す必要があります`);
    }
    return;
  }
  if (/^[a-z][a-z\d+.-]*:/i.test(reference) || reference.startsWith('/') || reference.startsWith('\\') || reference.includes('\\') || /^[A-Za-z]:/.test(reference)) {
    throw new Error(`${cmpId}: 証拠パスに絶対パス・URL schemeは使えません`);
  }
  const normalized = path.posix.normalize(reference);
  if (normalized === '..' || normalized.startsWith('../') || normalized !== reference) {
    throw new Error(`${cmpId}: 証拠パスにパストラバーサルまたは正規化差があります`);
  }
  if (options.fileExists && !options.fileExists(normalized)) throw new Error(`${cmpId}: 証拠ファイルがheadに存在しません: ${normalized}`);
}

export function validateEvidence(evidence, cmpId, options = {}) {
  if (!evidence || typeof evidence !== 'object' || Array.isArray(evidence)) throw new Error(`${cmpId}: 証拠JSONが空または不正です`);
  if (evidence.schemaVersion !== 1) throw new Error(`${cmpId}: schemaVersion は1でなければなりません`);
  if (evidence.cmpId !== cmpId) throw new Error(`${cmpId}: cmpId が一致しません`);
  if (!SCOPES.includes(evidence.scope)) throw new Error(`${cmpId}: scope はapp/tooling/test-onlyのいずれかが必要です`);
  if (!evidence.implementation || !Number.isSafeInteger(evidence.implementation.pr) || evidence.implementation.pr < 1 || !/^[0-9a-f]{40}$/i.test(evidence.implementation.sha ?? '')) {
    throw new Error(`${cmpId}: implementation PR/head SHAが不正です`);
  }
  if (!Array.isArray(evidence.acceptanceCriteria) || evidence.acceptanceCriteria.length === 0) throw new Error(`${cmpId}: acceptanceCriteriaは空にできません`);
  const acIds = new Set();
  for (const ac of evidence.acceptanceCriteria) {
    if (!ac || typeof ac.id !== 'string' || !ac.id.trim() || acIds.has(ac.id)) throw new Error(`${cmpId}: AC IDが空または重複しています`);
    acIds.add(ac.id);
    if (typeof ac.description !== 'string' || !ac.description.trim() || !Array.isArray(ac.tests) || ac.tests.length === 0) throw new Error(`${cmpId}: 各ACに説明とテスト証拠が必要です`);
    for (const item of ac.tests) {
      if (typeof item?.name !== 'string' || !item.name.trim()) throw new Error(`${cmpId}: テスト名が空です`);
      validateReference(item.evidence, cmpId, options);
    }
  }
  if (!Array.isArray(evidence.ci) || evidence.ci.length === 0) throw new Error(`${cmpId}: CI runが必要です`);
  for (const ci of evidence.ci) {
    if (!Number.isSafeInteger(ci?.runId) || ci.runId <= 0) throw new Error(`${cmpId}: CI runIdが不正です`);
  }
  const stages = evidence.stages;
  if (!stages || typeof stages !== 'object' || !['review', 'real', 'exploratory'].every(key => stages[key])) throw new Error(`${cmpId}: review/real/exploratoryのstageが必要です`);
  if (stages.review.status !== 'passed') throw new Error(`${cmpId}: reviewはpassed必須です`);
  for (const [name, stage] of Object.entries(stages)) {
    if (!stage || typeof stage !== 'object' || !['passed', 'not-applicable'].includes(stage.status)) throw new Error(`${cmpId}: ${name} statusはpassedまたはnot-applicableが必要です`);
    if (stage.status === 'passed') validateReference(stage.evidence, cmpId, options);
    if (stage.status === 'not-applicable') {
      if (typeof stage.reason !== 'string' || !stage.reason.trim()) throw new Error(`${cmpId}: ${name} not-applicableにreasonが必要です`);
      if ((name === 'real' || name === 'exploratory') && (!NOT_APPLICABLE_SCOPES.has(evidence.scope) || stage.scope !== evidence.scope)) {
        throw new Error(`${cmpId}: 実機・探索のnot-applicableはtooling/test-onlyで、stage.scopeが証拠のscopeと一致する場合だけです`);
      }
    }
  }
  if (evidence.scope === 'app' && (stages.real.status !== 'passed' || stages.exploratory.status !== 'passed')) throw new Error(`${cmpId}: appはrealとexploratoryがpassed必須です`);
  if (!Array.isArray(evidence.regressions)) throw new Error(`${cmpId}: regressionsは配列が必要です`);
  for (const regression of evidence.regressions) {
    if (![regression?.description, regression?.test].every(value => typeof value === 'string' && value.trim())) throw new Error(`${cmpId}: 回帰証跡にdescription/testが必要です`);
    validateReference(regression.redEvidence, cmpId, options);
    validateReference(regression.greenEvidence, cmpId, options);
  }
  const implementationMeta = options.implementations instanceof Map
    ? options.implementations.get(evidence.implementation.pr)
    : options.implementations?.[evidence.implementation.pr] ?? options.implementation;
  if (options.implementations && !implementationMeta) throw new Error(`${cmpId}: 実装PR ${evidence.implementation.pr} のGitHub照合情報がありません`);
  if (implementationMeta) {
    const implementation = implementationMeta;
    if (!isSameRepository(implementation.repository, options.repository) || implementation.merged !== true) throw new Error(`${cmpId}: 実装PRが同一repoでmergedではありません`);
    if (implementation.sha !== evidence.implementation.sha) throw new Error(`${cmpId}: 実装PR head SHAが証拠JSONと一致しません`);
    const acceptableChecks = new Set(['success', 'skipped', 'neutral']);
    if (!Array.isArray(implementation.checks) || implementation.checks.length === 0 || !implementation.checks.includes('success') || implementation.checks.some(conclusion => !acceptableChecks.has(conclusion))) {
      throw new Error(`${cmpId}: 実装PR head SHAに失敗・未完了checkがあるか成功checkがありません`);
    }
    const inferredScope = inferImplementationScope(implementation.files);
    if (inferredScope !== evidence.scope && evidence.scope !== 'app') throw new Error(`${cmpId}: scopeが実装PRの変更ファイル範囲と一致しません`);
  }
  if (options.runs) {
    for (const ci of evidence.ci) {
      const run = options.runs instanceof Map ? options.runs.get(ci.runId) : options.runs[ci.runId];
      if (!run || !isSameRepository(run.repository, options.repository) || run.sha !== evidence.implementation.sha || run.conclusion !== 'success') {
        throw new Error(`${cmpId}: CI run ${ci.runId} が同一repo・実装SHAのsuccessではありません`);
      }
    }
  }
  return true;
}

export function validateCompletionChanges(baseText, headText, evidenceByPath = {}, options = {}) {
  const base = parseTaskList(baseText);
  const head = parseTaskList(headText);
  const ancestor = options.ancestorTaskList === undefined ? null : parseTaskList(options.ancestorTaskList);
  const changed = new Set([...(options.evidenceChanged ?? []), ...(options.evidenceDeleted ?? [])]);
  const validateRowEvidence = (id, row) => {
    const evidencePath = evidenceJsonLink(row.evidence, id);
    if (!evidencePath) throw new Error(`${id}: 完了行に証拠JSONリンクが必要です`);
    const evidence = evidenceByPath[evidencePath];
    validateEvidence(evidence, id, options);
  };
  for (const [id, oldRow] of base.byId) {
    if (!isComplete(oldRow.state)) continue;
    const newRow = head.byId.get(id);
    if (unchangedFromAncestor(id, oldRow, newRow, ancestor, changed)) continue;
    if (!newRow) throw new Error(`${id}: 過去完了行・証拠を削除できません`);
    const oldLink = evidenceJsonLink(oldRow.evidence, id);
    const newLink = evidenceJsonLink(newRow.evidence, id);
    if (oldLink && !newLink) throw new Error(`${id}: 過去完了の証拠リンクを削除できません`);
    if (oldLink && newLink !== oldLink) throw new Error(`${id}: 過去完了の証拠リンクを差替えできません`);
    if (oldLink && options.evidenceDeleted?.has(oldLink)) throw new Error(`${id}: 過去完了の証拠JSONを削除できません`);
    if (oldLink && options.evidenceChanged?.has(oldLink)) validateRowEvidence(id, newRow);
    if (!oldLink && newLink) validateRowEvidence(id, newRow);
  }
  for (const [id, newRow] of head.byId) {
    if (!isComplete(newRow.state)) continue;
    const oldRow = (ancestor ?? base).byId.get(id);
    const link = evidenceJsonLink(newRow.evidence, id);
    const becameComplete = !oldRow || !isComplete(oldRow.state) || link && !evidenceJsonLink(oldRow.evidence, id);
    const jsonChanged = link && options.evidenceChanged?.has(link);
    if (becameComplete || jsonChanged) validateRowEvidence(id, newRow);
  }
  return true;
}

function gitShow(ref, file) {
  return execFileSync('git', ['show', `${ref}:${file}`], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'], maxBuffer: 16 * 1024 * 1024 });
}

async function cli() {
  const args = process.argv.slice(2);
  if (args[0] === '--input' && args[1]) {
    const input = JSON.parse(readFileSync(args[1], 'utf8'));
    validateCompletionChanges(input.baseTaskList, input.headTaskList, input.evidenceByPath, {
      repository: input.repository,
      fileExists: path => input.existingFiles.includes(path),
      implementations: input.implementations,
      runs: new Map(input.runs.map(run => [run.runId, run])),
      evidenceChanged: new Set(input.evidenceChanged),
      evidenceDeleted: new Set(input.evidenceDeleted),
    });
    console.log('完了証拠の遷移・JSON・提供されたGitHub実装PR/CIメタデータを照合しました');
    return;
  }
  const baseIndex = args.indexOf('--base');
  const headIndex = args.indexOf('--head');
  if (baseIndex < 0 || headIndex < 0 || !args[baseIndex + 1] || !args[headIndex + 1]) throw new Error('使い方: node scripts/completion-evidence.mjs --base <ref> --head <ref>');
  const baseRef = args[baseIndex + 1];
  const headRef = args[headIndex + 1];
  // base・head それぞれの配置（旧: docs/task-list.md 1ファイル / 新: 索引＋docs/task-list/*.md）を判別して読む。
  const baseTaskList = await readLedger(gitLedgerReader(baseRef, { maxBuffer: 16 * 1024 * 1024 }));
  const headTaskList = await readLedger(gitLedgerReader(headRef, { maxBuffer: 16 * 1024 * 1024 }));
  const before = parseTaskList(baseTaskList);
  const after = parseTaskList(headTaskList);
  const evidenceByPath = {};
  const evidenceChanged = new Set();
  const evidenceDeleted = new Set();
  const evidencePaths = new Set();
  for (const [id, row] of before.byId) if (isComplete(row.state)) {
    const evidencePath = evidenceJsonLink(row.evidence, id);
    if (evidencePath) evidencePaths.add(evidencePath);
  }
  for (const [id, row] of after.byId) if (isComplete(row.state)) {
    const evidencePath = evidenceJsonLink(row.evidence, id);
    if (evidencePath) evidencePaths.add(evidencePath);
  }
  for (const evidencePath of evidencePaths) {
    let baseEvidence = null;
    let headEvidence = null;
    try { baseEvidence = gitShow(baseRef, evidencePath); } catch { /* no base evidence */ }
    try { headEvidence = gitShow(headRef, evidencePath); } catch { /* missing head evidence */ }
    if (baseEvidence !== headEvidence) evidenceChanged.add(evidencePath);
    if (baseEvidence !== null && headEvidence === null) evidenceDeleted.add(evidencePath);
    if (headEvidence === null) evidenceByPath[evidencePath] = null;
    else {
      try { evidenceByPath[evidencePath] = JSON.parse(headEvidence); } catch { evidenceByPath[evidencePath] = null; }
    }
  }
  const existingFiles = new Set();
  for (const value of Object.values(evidenceByPath)) {
    for (const ref of value ? evidenceReferences(value) : []) {
      if (typeof ref === 'string' && !ref.startsWith('https://')) {
        try { gitShow(headRef, ref); existingFiles.add(ref); } catch { /* validateEvidence reports absent refs */ }
      }
    }
  }
  validateCompletionChanges(baseTaskList, headTaskList, evidenceByPath, {
    repository: process.env.GITHUB_REPOSITORY ?? 'local/local',
    fileExists: ref => existingFiles.has(ref),
    evidenceChanged,
    evidenceDeleted,
  });
  console.log(`完了証拠の構造を確認しました (${baseRef}...${headRef})。注意: このCLI実行ではGitHub API上のPR/CI状態を検証していません。`);
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  cli().catch((error) => { console.error(error.message); process.exitCode = 1; });
}
