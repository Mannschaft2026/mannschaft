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
/** Flyway migration の SQL（rollback/ 等の下位ディレクトリを含む）。DB だけの変更（db-only）を判定する起点になる。 */
const MIGRATION_PATH = /^backend\/src\/main\/resources\/db\/migration\/.+\.sql$/;
/**
 * db-only で migration と同居を認める tooling は docs/ 配下（ER 図を含む）だけ。scripts/・.github/ 等が混じれば app。
 * docs/openapi.json は API 契約（FE の生成型の入力）なので、db-only の同居先から外す。
 */
const DOCS_PATH = /^docs\/(?!openapi\.json$)/;
const SCOPES = ['app', 'tooling', 'test-only', 'db-only'];
/** real の not-applicable を認める scope。db-only は実 MySQL への適用記録が要るので含めない。 */
const REAL_NOT_APPLICABLE_SCOPES = new Set(['tooling', 'test-only']);
/** exploratory の not-applicable を認める scope。db-only は画面・API に触れないので理由付きで認める。 */
const EXPLORATORY_NOT_APPLICABLE_SCOPES = new Set(['tooling', 'test-only', 'db-only']);

/** 1pathを app / migration / docs / tooling / test に分類する（先勝ち）。正規形でないpathは常に app とする。docs は tooling の一種。 */
function classifyPath(filePath) {
  if (typeof filePath !== 'string' || filePath === '') return 'app';
  if (filePath.startsWith('/') || filePath.startsWith('\\') || filePath.includes('\\')) return 'app';
  if (filePath.split('/').includes('..') || path.posix.normalize(filePath) !== filePath) return 'app';
  // .gitattributes は階層を問わず、docs/ 等の一般規則より先に app とする（台帳限定のルートの変更だけを classifyFile が例外 tooling にする）。
  if (path.posix.basename(filePath) === '.gitattributes') return 'app';
  if (MIGRATION_PATH.test(filePath)) return 'migration';
  if (TOOLING_PATH.test(filePath)) return DOCS_PATH.test(filePath) ? 'docs' : 'tooling';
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

function fileIsBackendTest(file) {
  const names = typeof file === 'string' ? [file] : [file.filename, file.previous_filename].filter(name => name !== undefined && name !== null);
  return names.every(name => typeof name !== 'string' || !TEST_PATH.test(name) || name.startsWith('backend/src/test/'));
}

/** 実装PRの変更ファイル（文字列または {filename, previous_filename, status}）から scope を推定する。 */
export function inferImplementationScope(files) {
  if (!Array.isArray(files) || files.length === 0) throw new Error('実装PRの変更ファイル一覧を取得できません');
  let hasTest = false;
  let hasMigration = false;
  let dbOnlyCompatible = true;
  for (const file of files) {
    for (const kind of classifyFile(file)) {
      if (kind === 'app') return 'app';
      if (kind === 'migration') hasMigration = true;
      if (kind === 'test') {
        hasTest = true;
        // db-only と同居できるテストは backend/src/test/ だけ（FE のテストは画面に関わる変更とみなす）。
        if (!fileIsBackendTest(file)) dbOnlyCompatible = false;
      }
      if (kind === 'tooling') dbOnlyCompatible = false;
    }
  }
  // migration を含み、ほかが backend/src/test/・docs/ だけなら db-only。それ以外のものと同居する migration は app。
  if (hasMigration) return dbOnlyCompatible ? 'db-only' : 'app';
  return hasTest ? 'test-only' : 'tooling';
}

function parseTimestamp(value, label) {
  if (typeof value !== 'string' || !value.trim()) return null;
  const time = Date.parse(value);
  if (Number.isNaN(time)) throw new Error(`${label} の時刻が不正です: ${value}`);
  return time;
}

function isNewerCompletedCheck(current, completed, id) {
  return !current || completed > current.completed || (completed === current.completed && (id ?? 0) > (current.id ?? 0));
}

const TASK_LIST_GATE_CHECK = 'Task-List PR Gate';
const TASK_LIST_GATE_WORKFLOW = '.github/workflows/task-list-pr-gate.yml';

/** 公式ゲート（GITHUB_TOKEN）が投稿した Task-List PR Gate の commit status か（CMP-261226-0135）。 */
function isOfficialGateStatus(status) {
  return status?.context === TASK_LIST_GATE_CHECK && status.creator?.login === 'github-actions[bot]' && status.creator.type === 'Bot';
}

/**
 * マージ時点の最新が pending だった公式ゲートの status を、最終結果に置き換える（CMP-261226-0135）。
 * status は更新されず1件ずつ積まれるので、同じ run（target_url）の pending より後の最初の終了 status を探す。
 * - 終了が無ければ、check run と同じく「マージ時点で実行中で、まだ完了していない」例外にする。
 * - error（取り消し）は、check run の cancelled の規則（CMP-261215-0523）と同じ2条件を満たすときだけ除き、直前の success を結果とする。
 *   1. その pending より前の最新の終了（status か、旧方式の同名 check run）が success。
 *   2. 直後に始まった別の run（別の target_url の最初の pending）が success で終わっている。さらに後の run の success では代えない。
 */
function resolvePendingGateStatus(pending, statuses, checkRuns) {
  const history = statuses.filter(isOfficialGateStatus)
    .map(status => ({ status, time: parseTimestamp(status.created_at, `status ${status.context}`) }))
    .filter(entry => entry.time !== null)
    .sort((a, b) => a.time - b.time || (a.status.id ?? 0) - (b.status.id ?? 0));
  const at = history.findIndex(entry => entry.status === pending);
  const isFinal = entry => entry.status.state !== 'pending';
  const finalStateFrom = index => history.slice(index + 1)
    .find(entry => isFinal(entry) && entry.status.target_url === history[index].status.target_url)?.status.state;

  const state = pending.target_url ? finalStateFrom(at) : undefined;
  if (state === undefined) {
    throw new Error(`status ${pending.context} はマージ時点で実行中で、まだ完了していません。完了後にゲートを再実行すれば最終結果で判定します（created_at=${pending.created_at}）`);
  }
  if (state !== 'error') return String(state);

  const finals = history.slice(0, at).filter(isFinal).map(entry => ({ time: entry.time, result: entry.status.state }));
  for (const check of checkRuns) {
    if (check?.name !== TASK_LIST_GATE_CHECK || check.app?.slug !== 'github-actions') continue;
    const completed = parseTimestamp(check.completed_at, `check ${check.name}`);
    if (completed !== null && completed <= history[at].time) finals.push({ time: completed, result: check.conclusion });
  }
  const latestTime = finals.reduce((latest, entry) => Math.max(latest, entry.time), Number.NEGATIVE_INFINITY);
  // 同時刻に並んだものは、すべて success でなければ根拠にしない。
  const succeededBefore = finals.length > 0 && finals.every(entry => entry.time !== latestTime || entry.result === 'success');
  const successor = history.findIndex((entry, index) => index > at && !isFinal(entry) && entry.status.target_url !== pending.target_url);
  const succeededAfter = successor !== -1 && Boolean(history[successor].status.target_url) && finalStateFrom(successor) === 'success';
  return succeededBefore && succeededAfter ? 'success' : state;
}

function gateJobStepContains(job, name, time) {
  return job.steps?.some(step => step.name === name && step.conclusion === 'success'
    && Date.parse(step.started_at) <= time && time <= Date.parse(step.completed_at));
}

/**
 * checks API で報告していた時期（CMP-261203-1110〜CMP-261226-0135）の履歴だけを対象にする。ステップ名も当時の workflow のもので、現行に合わせて変えない。
 * Actions の公式 run とジョブを再取得し、同一 PR・head・suite の後続成功で置き換わった未完了記録を特定する。
 * チェック名や成功メッセージ単体では公式 run とみなさず、チェックの作成・完了時刻を公式ジョブの各ステップに突き合わせる。
 */
export async function verifySupersededTaskListGateChecks({
  checkRuns, repository, prNumber, headSha, mergedAt, getRun, listJobs,
}) {
  const gateChecks = checkRuns.filter(check => check.name === TASK_LIST_GATE_CHECK);
  const mergeTime = Date.parse(mergedAt);
  // 要約が採る最新の完了記録だけを照合する。無関係な同名 success が後にあっても、
  // 先の公式 success を根拠に未完了記録を除いたうえで、その無関係な success を採ることはできない。
  const latest = gateChecks.reduce((current, check) => {
    const completed = Date.parse(check.completed_at);
    if (!(completed <= mergeTime)) return current;
    return isNewerCompletedCheck(current, completed, check.id) ? { check, completed, id: check.id } : current;
  }, null);
  const superseded = new Set();
  const success = latest?.check;
  const isGitHubActionsCheck = check => check.app?.slug === 'github-actions' && Number.isSafeInteger(check.app.id)
    && Number.isSafeInteger(check.id) && Number.isSafeInteger(check.check_suite?.id) && check.head_sha === headSha;
  if (!success || success.status !== 'completed' || success.conclusion !== 'success'
    || !isGitHubActionsCheck(success)) return superseded;

  const started = Date.parse(success.started_at);
  const completed = latest.completed;
  if (!(started <= completed)) return superseded;
  // 開始が後の不合格が先に完了する場合も、先に開始した合格で隠さない。
  if (gateChecks.some(check => isGitHubActionsCheck(check)
    && check.app.id === success.app.id && check.check_suite.id === success.check_suite.id
    && check.id > success.id && Date.parse(check.started_at) <= mergeTime
    && check.status === 'completed' && !['success', 'neutral', 'skipped'].includes(check.conclusion))) return superseded;
  const pendingSummary = `PR #${prNumber} の台帳登録・完了証拠を検査している。`;
  const predecessors = gateChecks.filter(check => isGitHubActionsCheck(check)
    && check.status === 'in_progress' && check.conclusion === null && check.completed_at == null
    && check.output?.summary === pendingSummary && check.app.id === success.app.id
    && check.check_suite.id === success.check_suite.id && check.id < success.id
    && Date.parse(check.started_at) < started);
  const runUrlPrefix = `https://github.com/${repository}/actions/runs/`;
  const successPrefix = `PR #${prNumber} の台帳登録・完了証拠の検査に合格した。\n\n詳細: ${runUrlPrefix}`;
  if (predecessors.length === 0 || !success.output?.summary?.startsWith(successPrefix)) return superseded;

  const runIdText = success.output.summary.slice(successPrefix.length);
  if (!/^[1-9]\d*$/.test(runIdText)) return superseded;
  const runId = Number(runIdText);
  if (!Number.isSafeInteger(runId)) return superseded;
  // Checks API は GitHub Actions の details_url をチェック自身の URL に正規化することがある。
  if (success.details_url !== runUrlPrefix + runIdText
    && success.details_url !== `https://github.com/${repository}/runs/${success.id}`) return superseded;
  const run = await getRun(runId);
  if (run.id !== runId || run.html_url !== runUrlPrefix + runIdText || run.repository?.full_name !== repository
    || run.head_repository?.full_name !== repository || run.path !== TASK_LIST_GATE_WORKFLOW
    || run.head_branch !== 'main' || run.event !== 'workflow_run' || !/^[a-f0-9]{40}$/.test(run.head_sha)
    || run.status !== 'completed' || run.conclusion !== 'success'
    || !(Date.parse(run.run_started_at) <= started && completed <= Date.parse(run.updated_at))) return superseded;
  const jobs = await listJobs(runId);
  if (!jobs.some(job => job.run_id === runId && job.run_attempt === run.run_attempt && job.head_sha === run.head_sha
    && job.name === 'Task-List PR Gate (evaluate)' && job.conclusion === 'success'
    && gateJobStepContains(job, 'Start check run', started)
    && gateJobStepContains(job, 'Report check run', completed)
    && job.steps?.some(step => step.name === 'Validate registration and completion evidence'
      && step.conclusion === 'success'))) return superseded;
  return new Set(predecessors.map(check => check.id));
}

/**
 * Task-List PR Gate の不合格のうち、例外で除いてよい唯一の理由（CMP-261229-2235）。workflow の
 * `fail(\`Code PR must contain exactly one CMP-ID in its title or body; found ${references.length}.\`)` の全文と一致させる。
 * 台帳の登録・構造・完了証拠そのものの不合格や、検査中の例外（「検査中に例外が起きた: …」）は一致しない。
 */
const TASK_LIST_GATE_BODY_REASON = /^Code PR must contain exactly one CMP-ID in its title or body; found (0|[2-9]|[1-9]\d+)\.$/;
/** 照合できた申告の failure に付ける結論。validateEvidence は、証拠JSONが申告しているときだけ受け付ける。 */
export const TASK_LIST_GATE_BODY_WAIVED = 'waived-task-list-gate-body';
const escapeRegExp = text => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

/** 証拠JSONの implementation.taskListGateBodyWaiver の形を検査する（API照合は verifyTaskListGateBodyWaiver）。 */
export function validateTaskListGateBodyWaiverShape(waiver, cmpId = '') {
  const fail = message => { throw new Error(`${cmpId ? `${cmpId}: ` : ''}implementation.taskListGateBodyWaiver ${message}`); };
  if (!waiver || typeof waiver !== 'object' || Array.isArray(waiver)) fail('はオブジェクトが必要です');
  const unknown = Object.keys(waiver).filter(key => !['reason', 'checkRunId', 'statusId'].includes(key));
  if (unknown.length) fail(`に未知のキーがあります（${unknown.join(', ')}）`);
  if (typeof waiver.reason !== 'string' || !waiver.reason.trim()) fail('の reason が空です');
  const ids = ['checkRunId', 'statusId'].filter(key => waiver[key] !== undefined);
  if (ids.length !== 1) fail('は checkRunId（旧方式の check run）か statusId（commit status）のどちらか1つが必要です');
  if (!Number.isSafeInteger(waiver[ids[0]]) || waiver[ids[0]] <= 0) fail(`の ${ids[0]} は正の整数が必要です`);
  return true;
}

/**
 * 理由が「PR の題・本文の CMP-ID の数」だけの Task-List PR Gate の failure を、証拠JSONの申告どおりに照合する（CMP-261229-2235）。
 * 照合できたら summarizeImplementationChecks の waivedTaskListGateFailure に渡す {checkRunId} か {statusId} を返す。
 * 照合できなければ例外にする（除かない）。申告した記録は次のすべてを満たす必要がある。
 * - 公式の記録: check run は app github-actions・実装PRの head SHA・completed・failure、commit status は作成者 github-actions[bot]・failure。
 * - マージ時点の最新: summarizeImplementationChecks が採る、マージ前に完了した同名（status は同じ context）の最新の1件そのもの。
 * - 理由: check run は output.summary、status は description が、ゲートの書式どおりで理由が TASK_LIST_GATE_BODY_REASON に全文一致する。
 * - 実装PRの記録: check run は summary の PR 番号、status は同じ run の公式 pending の説明の PR 番号が実装PRである。
 * - 直前の公式の結果: 申告した記録より前の公式ゲートの結果（check run と status。取り消しと、理由が CMP-ID の数だけの failure は飛ばす）の最新が success。
 *   CMP-ID の数は登録検査より前に判定されるので、先に出ていた登録の不合格を、本文の編集で CMP-ID の数の不合格に置き換えて隠させない。
 * - 公式 run: 詳細の run が task-list-pr-gate.yml の main からの workflow_run で failure。最新試行のジョブで検査ステップが failure し、
 *   記録の投稿ステップ（check run は開始と報告、status は結果の報告）が成功し、その時間内に記録が作られている。
 * - 公式ジョブの理由: そのジョブの failure の annotation（core.setFailed の文言）が1件以上あり、すべて記録の理由と全文一致する。
 *   記録（check run の output・status の説明）は別の workflow でも書けるが、公式ジョブの annotation は書けないので、理由をそこで確かめる。
 */
export async function verifyTaskListGateBodyWaiver({ waiver, checkRuns, statuses, repository, prNumber, headSha, mergedAt, getRun, listJobs, listAnnotations } = {}) {
  validateTaskListGateBodyWaiverShape(waiver);
  const fail = message => { throw new Error(`implementation.taskListGateBodyWaiver: ${message}`); };
  const mergeTime = Date.parse(mergedAt ?? '');
  if (Number.isNaN(mergeTime)) fail(`実装PRのmergedAtが欠落または不正です: ${mergedAt}`);
  if (!/^[0-9a-f]{40}$/i.test(headSha ?? '') || !Number.isSafeInteger(prNumber) || prNumber <= 0) fail('実装PRの番号・head SHAが不正です');
  if (!Array.isArray(checkRuns) || !Array.isArray(statuses)) fail('実装PRのcheck/status一覧を取得できません');
  const runUrlPrefix = `https://github.com/${repository}/actions/runs/`;
  const runIdPattern = '([1-9]\\d*)';
  let record;
  if (waiver.checkRunId !== undefined) {
    const check = checkRuns.find(item => item?.id === waiver.checkRunId);
    if (!check) fail(`check run ${waiver.checkRunId} が実装PRの head SHA にありません`);
    const started = Date.parse(check.started_at ?? '');
    const completed = Date.parse(check.completed_at ?? '');
    if (check.name !== TASK_LIST_GATE_CHECK || check.app?.slug !== 'github-actions' || !Number.isSafeInteger(check.app.id)
      || check.head_sha !== headSha || check.status !== 'completed' || check.conclusion !== 'failure'
      || Number.isNaN(started) || Number.isNaN(completed) || started > completed || completed > mergeTime) {
      fail(`check run ${waiver.checkRunId} が、実装PRの head SHA の公式 Task-List PR Gate のマージ前に完了した failure ではありません`);
    }
    let latest = null;
    for (const item of checkRuns) {
      if (item?.name !== TASK_LIST_GATE_CHECK) continue;
      const time = parseTimestamp(item.completed_at, `check ${item.name}`);
      if (time !== null && time <= mergeTime && isNewerCompletedCheck(latest, time, item.id)) latest = { completed: time, id: item.id };
    }
    if (latest?.id !== check.id) fail(`check run ${waiver.checkRunId} はマージ時点の最新の Task-List PR Gate ではありません`);
    const summary = new RegExp(`^PR #${prNumber} の検査に失敗した。\\n\\n(.*)\\n\\n詳細: ${escapeRegExp(runUrlPrefix)}${runIdPattern}$`).exec(check.output?.summary ?? '');
    if (!summary || !TASK_LIST_GATE_BODY_REASON.test(summary[1])) fail(`check run ${waiver.checkRunId} の不合格の理由が、PR の題・本文の CMP-ID の数だけではありません`);
    const runId = Number(summary[2]);
    if (check.details_url !== runUrlPrefix + summary[2] && check.details_url !== `https://github.com/${repository}/runs/${check.id}`) {
      fail(`check run ${waiver.checkRunId} の詳細 URL が公式 run ${runId} と一致しません`);
    }
    record = { runId, reason: summary[1], time: completed, from: started, to: completed, steps: [['Start check run', started], ['Report check run', completed]], result: { checkRunId: check.id } };
  } else {
    const status = statuses.find(item => item?.id === waiver.statusId);
    if (!status) fail(`status ${waiver.statusId} が実装PRの head SHA にありません`);
    const created = Date.parse(status.created_at ?? '');
    if (!isOfficialGateStatus(status) || status.state !== 'failure' || Number.isNaN(created) || created > mergeTime) {
      fail(`status ${waiver.statusId} が、公式 Task-List PR Gate のマージ前に作られた failure ではありません`);
    }
    let latest = null;
    for (const item of statuses) {
      if (item?.context !== status.context) continue;
      const time = parseTimestamp(item.created_at, `status ${item.context}`);
      if (time === null || time > mergeTime) continue;
      if (!latest || time > latest.time || (time === latest.time && (item.id ?? 0) > (latest.id ?? 0))) latest = { time, id: item.id };
    }
    if (latest?.id !== status.id) fail(`status ${waiver.statusId} はマージ時点の最新の Task-List PR Gate ではありません`);
    const reason = /^不合格: (.*)$/.exec(status.description ?? '');
    if (!reason || !TASK_LIST_GATE_BODY_REASON.test(reason[1])) fail(`status ${waiver.statusId} の不合格の理由が、PR の題・本文の CMP-ID の数だけではありません`);
    const target = new RegExp(`^${escapeRegExp(runUrlPrefix)}${runIdPattern}$`).exec(status.target_url ?? '');
    if (!target) fail(`status ${waiver.statusId} の target_url が公式 run を指していません`);
    // 不合格の説明には PR 番号が無いので、同じ run の公式 pending の説明で実装PRの検査であることを確かめる。
    const pendingDescription = `検査中: PR #${prNumber} の台帳登録・完了証拠を検査している`;
    if (!statuses.some(item => isOfficialGateStatus(item) && item.state === 'pending' && item.target_url === status.target_url && item.description === pendingDescription)) {
      fail(`status ${waiver.statusId} の run に、実装PR #${prNumber} を検査した公式 pending がありません`);
    }
    record = { runId: Number(target[1]), reason: reason[1], time: created, from: created, to: created, steps: [['Report result status', created]], result: { statusId: status.id } };
  }
  // 直前の公式の結果が success であること（取り消しと、理由が CMP-ID の数だけの failure は飛ばす）。同時刻に並んだものは、すべて success でなければ根拠にしない。
  // success は実装PRの番号を含む合格の文言のときだけ根拠にする（同じ head SHA で開き直した別PRの合格では代えない）。
  const checkReason = check => /^PR #\d+ の検査に失敗した。\n\n(.*)\n\n詳細: /.exec(check.output?.summary ?? '')?.[1];
  const passedText = `PR #${prNumber} の台帳登録・完了証拠の検査に合格した`;
  const attributed = (result, passed) => result === 'success' && !passed ? 'success-of-another-pr' : result;
  const prior = [];
  for (const item of checkRuns) {
    if (item?.name !== TASK_LIST_GATE_CHECK || item.app?.slug !== 'github-actions' || item.head_sha !== headSha || item.status !== 'completed' || item.id === record.result.checkRunId) continue;
    const time = parseTimestamp(item.completed_at, `check ${item.name}`);
    if (time !== null && time <= record.time) prior.push({ time, result: attributed(item.conclusion, (item.output?.summary ?? '').startsWith(`${passedText}。`)), reason: checkReason(item) });
  }
  for (const item of statuses) {
    if (!isOfficialGateStatus(item) || item.state === 'pending' || item.id === record.result.statusId) continue;
    const time = parseTimestamp(item.created_at, `status ${item.context}`);
    if (time !== null && time <= record.time) prior.push({ time, result: attributed(item.state, item.description === passedText), reason: /^不合格: (.*)$/.exec(item.description ?? '')?.[1] });
  }
  const basis = prior.filter(entry => !['cancelled', 'error'].includes(entry.result)
    && !(entry.result === 'failure' && TASK_LIST_GATE_BODY_REASON.test(entry.reason ?? '')));
  const basisTime = basis.reduce((latest, entry) => Math.max(latest, entry.time), Number.NEGATIVE_INFINITY);
  if (basis.length === 0 || !basis.every(entry => entry.time !== basisTime || entry.result === 'success')) {
    fail('申告した記録より前の公式 Task-List PR Gate の結果（取り消しと CMP-ID の数だけの不合格を除く）の最新が success ではありません');
  }
  if (typeof getRun !== 'function' || typeof listJobs !== 'function') fail('公式 run を取得できません');
  const run = await getRun(record.runId);
  if (run?.id !== record.runId || run.html_url !== runUrlPrefix + record.runId || run.repository?.full_name !== repository
    || run.head_repository?.full_name !== repository || run.path !== TASK_LIST_GATE_WORKFLOW || run.head_branch !== 'main'
    || run.event !== 'workflow_run' || !/^[a-f0-9]{40}$/.test(run.head_sha ?? '') || run.status !== 'completed' || run.conclusion !== 'failure'
    || !(Date.parse(run.run_started_at) <= record.from && record.to <= Date.parse(run.updated_at))) {
    fail(`run ${record.runId} が、記録の時間を含む main の公式 Task-List PR Gate の failure ではありません`);
  }
  if (typeof listAnnotations !== 'function') fail('公式ジョブの annotation を取得できません');
  const jobs = await listJobs(record.runId);
  const matched = Array.isArray(jobs) && jobs.find(job => job.run_id === record.runId && job.run_attempt === run.run_attempt && job.head_sha === run.head_sha
    && job.name === 'Task-List PR Gate (evaluate)' && job.conclusion === 'failure'
    && job.steps?.some(step => step.name === 'Validate registration and completion evidence' && step.conclusion === 'failure')
    && record.steps.every(([name, time]) => gateJobStepContains(job, name, time)));
  if (!matched) fail(`run ${record.runId} の最新試行に、検査ステップが failure し、記録を投稿したジョブがありません`);
  const annotations = await listAnnotations(matched.id);
  const failures = Array.isArray(annotations) ? annotations.filter(annotation => annotation?.annotation_level === 'failure') : [];
  if (failures.length === 0 || !failures.every(annotation => annotation.message === record.reason)) {
    fail(`run ${record.runId} の公式ジョブの failure の annotation が、記録の理由と一致しません`);
  }
  return record.result;
}

/**
 * 実装PRのマージ時点の世代だけで check/status を要約する。
 * 同じhead SHAから後で開かれた別PRのcheck（マージ後に開始）は無視する。
 * マージ時点で実行中だったcheck（マージ前に開始し、マージ後に完了）は実装PRの世代なので最終結果で判定し、
 * まだ未完了なら拒否する（merge queue ではPR自身のcheckの完了前にマージされうる。CMP-261204-1619）。
 * commit status は context ごとにマージ時点の最新1件を採る。公式の Task-List PR Gate がマージ時点で pending なら resolvePendingGateStatus で最終結果にする。
 */
export function summarizeImplementationChecks({ checkRuns, statuses, mergedAt, waivedFailures = [], supersededTaskListGateChecks = new Set(), waivedTaskListGateFailure = null, masterApprovedCheckWaivers = [] } = {}) {
  const mergedTime = typeof mergedAt === 'string' ? Date.parse(mergedAt) : Number.NaN;
  if (Number.isNaN(mergedTime)) throw new Error(`実装PRのmergedAtが欠落または不正です: ${mergedAt}`);
  if (!Array.isArray(checkRuns) || !Array.isArray(statuses)) throw new Error('実装PRのcheck/status一覧を取得できません');
  if (!Array.isArray(waivedFailures)) throw new Error('waivedFailures は配列が必要です');
  if (!Array.isArray(masterApprovedCheckWaivers)) throw new Error('masterApprovedCheckWaivers は配列が必要です');
  // verifyBaseFailureWaivers で照合済みの (check名, check suite) の failure だけを 'waived' に置き換える（CMP-261207-0917）。
  // 名前が同じでも別の check suite（別 run）の failure や、failure 以外の結論（cancelled など）は置き換えない。
  // verifyTaskListGateBodyWaiver で照合済みの Task-List PR Gate の failure（check run か status の ID 1件）だけを置き換える（CMP-261229-2235）。
  const waivedGateId = kind => Number.isSafeInteger(waivedTaskListGateFailure?.[kind]) ? waivedTaskListGateFailure[kind] : null;
  // verifyMasterApprovedCheckWaivers で照合済みの (check名, check run ID) の failure だけを置き換える（CMP-261126-2156）。
  const isMasterApproved = check => masterApprovedCheckWaivers.some(waiver => waiver?.check === check.name && Number.isSafeInteger(waiver?.checkRunId) && waiver.checkRunId === check.id);
  const conclusionOf = (check) => check.conclusion === 'failure' && isMasterApproved(check)
    ? MASTER_APPROVED_CHECK_WAIVED
    : check.conclusion === 'failure' && waivedFailures.some(waiver => waiver?.check === check.name && Number.isSafeInteger(waiver?.checkSuiteId) && check.check_suite?.id === waiver.checkSuiteId)
    ? 'waived'
    : check.conclusion === 'failure' && check.name === TASK_LIST_GATE_CHECK && check.id === waivedGateId('checkRunId')
      ? TASK_LIST_GATE_BODY_WAIVED
      : check.conclusion;
  const latestChecks = new Map();
  const inFlightChecks = [];
  for (const check of checkRuns) {
    const name = check?.name;
    const started = parseTimestamp(check?.started_at, `check ${name}`);
    const completed = parseTimestamp(check?.completed_at, `check ${name}`);
    if (completed !== null && completed <= mergedTime) {
      const current = latestChecks.get(name);
      if (isNewerCompletedCheck(current, completed, check.id)) {
        latestChecks.set(name, { completed, id: check.id, conclusion: conclusionOf(check) });
      }
    } else if (started !== null && started > mergedTime) {
      // マージ後に開始したcheckは、同じhead SHAから後で開かれた別PRのものでありうるため採らない。
      continue;
    } else if (started === null) {
      throw new Error(`check ${name} は開始時刻が無く、マージ時点の世代か判定できません（started_at=${check?.started_at}, completed_at=${check?.completed_at}）`);
    } else if (completed === null) {
      if (name === TASK_LIST_GATE_CHECK && supersededTaskListGateChecks.has(check.id)) continue;
      throw new Error(`check ${name} はマージ時点で実行中で、まだ完了していません。完了後にゲートを再実行すれば最終結果で判定します（started_at=${check?.started_at}）`);
    } else {
      // マージ前に開始しマージ後に完了したcheckは、最終結果（conclusion）をそのまま判定に加える。失敗なら呼び出し側が拒否する。
      inFlightChecks.push({ name, conclusion: conclusionOf(check), appId: check.app?.id, started, id: check.id });
    }
  }
  const latestStatuses = new Map();
  for (const status of statuses) {
    const created = parseTimestamp(status?.created_at, `status ${status?.context}`);
    if (created === null || created > mergedTime) continue;
    const current = latestStatuses.get(status.context);
    if (!current || created > current.created || (created === current.created && (status.id ?? 0) > (current.id ?? 0))) {
      latestStatuses.set(status.context, { created, id: status.id, state: status.state, status });
    }
  }
  // マージ時点で実行中だった Task-List PR Gate の cancelled は、次の両方を満たすときだけ判定から除く（CMP-261215-0523）。
  //  1. 同じ head SHA・同じ名前・同じ app で、マージ前に完了した最新の1件が success（別 app の同名 check は選ばない）。
  //  2. 同じ名前・同じ app で、その cancelled の直後に開始した起動（取り消しの原因になった後続の起動。マージ後でもよい）が success で完了している。
  //     後続の起動のうち最も早いものだけを見る（後で同じ head SHA から開かれた別PRの success で代えさせない）。
  // Task-List PR Gate は concurrency（cancel-in-progress。グループは head SHA 単位）で、同じ head の新しい起動が実行中の起動を取り消す
  // （現行は受付 workflow が pull_request の edited・synchronize などを受け、その完了で検査が起動する）。
  // 取り消された起動は結果を出しておらず、失敗の証拠ではない。後続の起動も success なので、取り消しで隠れた失敗も無い（実例: #3838）。
  // failure・timed_out や他の check の cancelled は対象にしない（根拠は docs/development/completion-evidence.md）。
  const sameGateApp = (check, appId) => check?.name === TASK_LIST_GATE_CHECK && Number.isSafeInteger(check.app?.id) && check.app.id === appId;
  const isGateCancelledAfterSuccess = (check) => {
    if (check.name !== TASK_LIST_GATE_CHECK || check.conclusion !== 'cancelled' || !Number.isSafeInteger(check.appId)) return false;
    let basis = null;
    for (const candidate of checkRuns) {
      if (!sameGateApp(candidate, check.appId)) continue;
      const completed = parseTimestamp(candidate.completed_at, `check ${candidate.name}`);
      if (completed === null || completed > mergedTime) continue;
      if (isNewerCompletedCheck(basis, completed, candidate.id)) basis = { completed, id: candidate.id, conclusion: candidate.conclusion };
    }
    if (basis?.conclusion !== 'success') return false;
    // 直後の起動（cancelled より後に開始したもののうち最も早いもの）だけを見る。後で開かれた別PRの起動は、それより後に開始するので選ばれない。
    let successor = null;
    for (const candidate of checkRuns) {
      if (!sameGateApp(candidate, check.appId) || candidate.id === check.id) continue;
      const started = parseTimestamp(candidate.started_at, `check ${candidate.name}`);
      if (started === null || started <= check.started) continue;
      if (!successor || started < successor.started || (started === successor.started && candidate.id < successor.check.id)) successor = { started, check: candidate };
    }
    return successor?.check.status === 'completed' && successor.check.conclusion === 'success';
  };
  const summary = [
    ...[...latestChecks.values()].map(check => String(check.conclusion)),
    ...inFlightChecks.filter(check => !isGateCancelledAfterSuccess(check)).map(check => String(check.conclusion)),
    ...[...latestStatuses.values()].map(({ state, status }) => state === 'pending' && isOfficialGateStatus(status)
      ? resolvePendingGateStatus(status, statuses, checkRuns)
      : state === 'failure' && isOfficialGateStatus(status) && status.id === waivedGateId('statusId') ? TASK_LIST_GATE_BODY_WAIVED : String(state)),
  ];
  if (summary.length === 0) throw new Error('実装PRのマージ時点の世代のcheck/statusがありません');
  return summary;
}

/**
 * main 側の故障に巻き込まれた失敗の許容で、失敗 run と比較 run の作成時刻（created_at。CMP-261210-0003）の差の上限（CMP-261207-0917）。
 * 根拠: 許容の対象は「数分で終わる検査が、同じ時間帯に main 由来で一斉に落ちた」場合である。実例（#5392）では
 * main の故障が検知（20:34Z の ledger-bot/fold）から修正（#5440、21:52Z）まで約1.3時間続いた。故障が気づかれず
 * 数時間残ることも見込み、1作業時間帯を覆う6時間を上限とする。これより離れた失敗は同じ原因と見なす根拠が弱い。
 */
export const BASE_FAILURE_WAIVER_WINDOW_MS = 6 * 60 * 60 * 1000;

const isPositiveInteger = value => Number.isSafeInteger(value) && value > 0;

/** 証拠JSONの implementation.baseFailureWaivers の形を検査する（API照合は verifyBaseFailureWaivers）。 */
export function validateBaseFailureWaiversShape(waivers, cmpId = '') {
  const fail = message => { throw new Error(`${cmpId ? `${cmpId}: ` : ''}implementation.baseFailureWaivers ${message}`); };
  if (!Array.isArray(waivers) || waivers.length === 0) fail('は1件以上の配列が必要です');
  const checks = new Set();
  for (const waiver of waivers) {
    if (!waiver || typeof waiver !== 'object' || Array.isArray(waiver)) fail('の要素がオブジェクトではありません');
    if (typeof waiver.check !== 'string' || !waiver.check.trim()) fail('の check（check名）が空です');
    if (checks.has(waiver.check)) fail(`で check ${waiver.check} が重複しています`);
    checks.add(waiver.check);
    if (!isPositiveInteger(waiver.failedRunId)) fail(`の failedRunId が不正です（${waiver.check}）`);
    const baseIds = waiver.baseEvidenceRunIds;
    if (!Array.isArray(baseIds) || baseIds.length === 0 || !baseIds.every(isPositiveInteger)) fail(`の baseEvidenceRunIds は正の整数の1件以上の配列が必要です（${waiver.check}）`);
    if (new Set(baseIds).size !== baseIds.length || baseIds.includes(waiver.failedRunId)) fail(`の baseEvidenceRunIds に重複か failedRunId が含まれています（${waiver.check}）`);
    if (!isPositiveInteger(waiver.fixPr)) fail(`の fixPr が不正です（${waiver.check}）`);
    if (typeof waiver.reason !== 'string' || !waiver.reason.trim()) fail(`の reason が空です（${waiver.check}）`);
  }
  return true;
}

/** run の当該 check 名のジョブの failure と、その失敗ステップ名（ソート済み）。無ければ null。 */
function failedJobSignature(run, check) {
  const jobs = Array.isArray(run?.jobs) ? run.jobs.filter(job => job?.name === check) : [];
  const failed = jobs.filter(job => job.conclusion === 'failure');
  if (failed.length !== 1) return null;
  const steps = (Array.isArray(failed[0].steps) ? failed[0].steps : []).filter(step => step?.conclusion === 'failure').map(step => String(step.name)).sort();
  return steps;
}

/**
 * main 側の故障に巻き込まれた失敗の許容宣言を、GitHub API から取得した run・ジョブ・修正PRの情報と機械照合する（CMP-261207-0917）。
 * 照合できたものだけを {check, failedRunId, checkSuiteId} の配列で返し、summarizeImplementationChecks の waivedFailures に渡す。
 * 取得できなかった run・PR（404・権限不足・APIエラーで未格納）や条件の欠落は例外にする（成功扱いにしない）。
 *
 * runs: runId → { id, repository, workflowId, headSha, headBranch, event, status, conclusion, createdAt, startedAt, checkSuiteId, pullRequests: number[], jobs: [{ name, conclusion, steps: [{ name, conclusion }] }] }
 * pulls: PR番号 → { number, repository, merged, mergedAt }
 *
 * 時刻の照合は、下の1つの例外を除いて run の作成時刻（createdAt＝API の created_at＝第1試行の開始）で行う（CMP-261210-0003）。
 * startedAt（API の run_started_at）は最新試行の開始で、再実行のたびに進む。pull_request の再実行は元のマージ ref、
 * push の再実行は同じ head SHA を使うため、run がチェックアウトするコミット（どの時点の main を含むか）は作成時に決まる。
 * ただし実行時に base ブランチを読む検査（例: api-drift-check は origin/<base_ref> を読む）や外部状態に依存する検査
 * （例: npm audit の脆弱性DB）は、再実行で結果が変わりうる。
 * 最新試行の開始で比べると、修正PRのマージ後に再実行した失敗 run（修正を含まないまま再び落ちる）を「修正後に開始」と誤って拒み、
 * 逆に昔作られた run を失敗 run の近くで再実行しただけで±窓に入れてしまう。createdAt が欠落・不正なら照合しない（startedAt で代用しない）。
 *
 * 唯一の例外は (1) 失敗 run の世代判定で、createdAt に加えて最新試行の開始 startedAt も実装PRのマージ以前であることを求める
 * （startedAt が欠落・不正なら拒否）。ゲートはジョブ・ステップを最新試行（listJobsForWorkflowRun の filter: 'latest'）で照合し、
 * summarizeImplementationChecks はマージ前に完了した同じ check suite の check run を免除する。マージ後に再実行されると、
 * 照合した最新試行（マージ後）と免除される試行（マージ前）が食い違うため、照合する試行がゲートの読むマージ前の世代に属することを保証する。
 */
export function verifyBaseFailureWaivers({ waivers, repository, implementation, runs, pulls } = {}) {
  validateBaseFailureWaiversShape(waivers);
  const lookup = (table, key) => table instanceof Map ? table.get(key) : table?.[key];
  const mergedTime = Date.parse(implementation?.mergedAt ?? '');
  if (Number.isNaN(mergedTime)) throw new Error(`実装PRのmergedAtが欠落または不正です: ${implementation?.mergedAt}`);
  if (!/^[0-9a-f]{40}$/i.test(implementation?.sha ?? '') || !isPositiveInteger(implementation?.pr)) throw new Error('実装PRの番号・head SHAが不正です');
  const verified = [];
  for (const waiver of waivers) {
    const label = `baseFailureWaivers（${waiver.check}）`;
    // (1) 失敗 run: 同一repo・実装head SHA・failure・当該check名のジョブが failure・マージ時点の世代（マージ前に作成）。
    // 「時刻はすべて作成時刻」の唯一の例外として、最新試行の開始（startedAt）もマージ以前であることを求める。
    // ジョブ・ステップは最新試行（filter: 'latest'）で照合し、免除はマージ前に完了した check run に効くため、
    // 照合した試行がゲートの読むマージ前の世代に属することをここで保証する（マージ後の再実行なら拒否）。
    const failed = lookup(runs, waiver.failedRunId);
    if (!failed) throw new Error(`${label}: failedRunId ${waiver.failedRunId} の run を取得できません`);
    const failedCreated = Date.parse(failed.createdAt ?? '');
    const failedLatestStarted = Date.parse(failed.startedAt ?? '');
    const failedSteps = failedJobSignature(failed, waiver.check);
    if (failed.id !== undefined && failed.id !== waiver.failedRunId
      || !isSameRepository(failed.repository, repository)
      || failed.headSha !== implementation.sha
      || failed.conclusion !== 'failure'
      || failedSteps === null
      || !isPositiveInteger(failed.checkSuiteId) || !isPositiveInteger(failed.workflowId)
      || Number.isNaN(failedCreated) || failedCreated > mergedTime
      || Number.isNaN(failedLatestStarted) || failedLatestStarted > mergedTime) {
      throw new Error(`${label}: failedRunId ${waiver.failedRunId} が同一repo・実装head SHA・当該check名のジョブの failure（マージ前に作成され、最新試行もマージ前に開始）ではありません`);
    }
    if (failedSteps.length === 0) throw new Error(`${label}: failedRunId ${waiver.failedRunId} の当該ジョブに失敗ステップが無く、失敗箇所を照合できません`);
    // (3) 修正PR: 同一repo・merged・merge 時刻が失敗 run の作成より後（失敗 run が検査した main は壊れていて、後で直された）
    if (waiver.fixPr === implementation.pr) throw new Error(`${label}: fixPr に実装PR自身は指定できません`);
    const fix = lookup(pulls, waiver.fixPr);
    const fixMerged = Date.parse(fix?.mergedAt ?? '');
    if (!fix || !isSameRepository(fix.repository, repository) || fix.merged !== true || Number.isNaN(fixMerged) || fixMerged <= failedCreated) {
      throw new Error(`${label}: fixPr #${waiver.fixPr} が同一repoで、失敗 run の作成より後に merged されていません`);
    }
    // (2)(4) 比較 run: 同じ workflow・実装PR以外・failure・作成時刻が±窓内かつ修正PRのマージ前・失敗ジョブ/ステップ名が一致。1件以上で足りる
    const key = JSON.stringify(failedSteps);
    let matched = false;
    for (const runId of waiver.baseEvidenceRunIds) {
      const run = lookup(runs, runId);
      if (!run) throw new Error(`${label}: baseEvidenceRunIds の run ${runId} を取得できません`);
      const created = Date.parse(run.createdAt ?? '');
      const steps = failedJobSignature(run, waiver.check);
      if (run.id !== undefined && run.id !== runId) continue;
      if (!isSameRepository(run.repository, repository) || run.workflowId !== failed.workflowId) continue;
      if (run.conclusion !== 'failure' || steps === null || JSON.stringify(steps) !== key) continue;
      if (run.headSha === implementation.sha || run.headBranch === implementation.headBranch) continue;
      if (Array.isArray(run.pullRequests) && run.pullRequests.includes(implementation.pr)) continue;
      if (Number.isNaN(created) || Math.abs(created - failedCreated) > BASE_FAILURE_WAIVER_WINDOW_MS || created >= fixMerged) continue;
      matched = true;
      break;
    }
    if (!matched) {
      throw new Error(`${label}: baseEvidenceRunIds に、同じ workflow・実装PR以外のブランチで、失敗 run の作成の前後${BASE_FAILURE_WAIVER_WINDOW_MS / 3600000}時間以内かつ修正PRのマージ前に作成され、同じジョブ・ステップで failure した run がありません`);
    }
    verified.push({ check: waiver.check, failedRunId: waiver.failedRunId, checkSuiteId: failed.checkSuiteId });
  }
  return verified;
}

/** 照合できたマスター裁可の例外の failure に付ける結論。validateEvidence は、証拠JSONが申告しているときだけ受け付ける（CMP-261126-2156）。 */
export const MASTER_APPROVED_CHECK_WAIVED = 'waived-master-approved';
const MASTER_APPROVED_WAIVER_KEYS = ['check', 'checkRunId', 'failedRunId', 'failedRunUrl', 'reason', 'fixPr', 'fixCommitSha', 'mainFailedRunId', 'mainSuccessRunId', 'approvedDate', 'approvalQuote'];
const JST_OFFSET_MS = 9 * 60 * 60 * 1000;
const jstDate = time => new Date(time + JST_OFFSET_MS).toISOString().slice(0, 10);

/** 証拠JSONの implementation.masterApprovedCheckWaivers の形を検査する（API照合は verifyMasterApprovedCheckWaivers）。 */
export function validateMasterApprovedCheckWaiversShape(waivers, cmpId = '') {
  const fail = message => { throw new Error(`${cmpId ? `${cmpId}: ` : ''}implementation.masterApprovedCheckWaivers ${message}`); };
  if (!Array.isArray(waivers) || waivers.length === 0) fail('は1件以上の配列が必要です');
  const ids = new Set();
  for (const waiver of waivers) {
    if (!waiver || typeof waiver !== 'object' || Array.isArray(waiver)) fail('の要素がオブジェクトではありません');
    const unknown = Object.keys(waiver).filter(key => !MASTER_APPROVED_WAIVER_KEYS.includes(key));
    if (unknown.length) fail(`に未知のキーがあります（${unknown.join(', ')}）`);
    const missing = MASTER_APPROVED_WAIVER_KEYS.filter(key => waiver[key] === undefined);
    if (missing.length) fail(`に必須の欄がありません（${missing.join(', ')}）`);
    const label = typeof waiver.check === 'string' ? waiver.check : '?';
    for (const key of ['check', 'reason', 'approvalQuote']) {
      if (typeof waiver[key] !== 'string' || !waiver[key].trim()) fail(`の ${key} が空です（${label}）`);
    }
    for (const key of ['checkRunId', 'failedRunId', 'fixPr', 'mainFailedRunId', 'mainSuccessRunId']) {
      if (!isPositiveInteger(waiver[key])) fail(`の ${key} は正の整数が必要です（${label}）`);
    }
    if (ids.has(waiver.checkRunId)) fail(`で checkRunId ${waiver.checkRunId} が重複しています`);
    ids.add(waiver.checkRunId);
    if (new Set([waiver.failedRunId, waiver.mainFailedRunId, waiver.mainSuccessRunId]).size !== 3) fail(`の failedRunId・mainFailedRunId・mainSuccessRunId は別々の run が必要です（${label}）`);
    const url = /^https:\/\/github\.com\/[^/]+\/[^/]+\/actions\/runs\/([1-9]\d*)$/.exec(typeof waiver.failedRunUrl === 'string' ? waiver.failedRunUrl : '');
    if (!url || Number(url[1]) !== waiver.failedRunId) fail(`の failedRunUrl は failedRunId の run の URL（https://github.com/<repo>/actions/runs/<id>）が必要です（${label}）`);
    if (typeof waiver.fixCommitSha !== 'string' || !/^[0-9a-f]{40}$/.test(waiver.fixCommitSha)) fail(`の fixCommitSha は40桁の小文字16進が必要です（${label}）`);
    const date = typeof waiver.approvedDate === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(waiver.approvedDate) ? Date.parse(`${waiver.approvedDate}T00:00:00Z`) : Number.NaN;
    if (Number.isNaN(date) || new Date(date).toISOString().slice(0, 10) !== waiver.approvedDate) fail(`の approvedDate は JST の日付（YYYY-MM-DD）が必要です（${label}）`);
  }
  return true;
}

/**
 * 比較 API（base...head）の結果から、base が head の祖先（同一を含む）かを判定する。
 * 含む: status が ahead か identical で behind_by が 0。含まない: status が behind か diverged で behind_by が正の整数。
 * それ以外（null・欠落・矛盾した形）は、どちらにもみなさず例外にする（否定側を祖先判定の否定で代えない）。
 */
function isAncestorComparison(comparison, label = '') {
  const status = comparison?.status;
  const behind = comparison?.behind_by;
  if ((status === 'ahead' || status === 'identical') && behind === 0) return true;
  if ((status === 'behind' || status === 'diverged') && Number.isSafeInteger(behind) && behind > 0) return false;
  throw new Error(`implementation.masterApprovedCheckWaivers: 比較の応答が不正です（${label}: ${JSON.stringify(comparison ?? null)}）`);
}

/**
 * マスターが個別に裁可した例外（CMP-261126-2156）を、GitHub API から取得した check run・run・ジョブ・修正PR・コミット比較と機械照合する。
 * 照合できたものだけを {check, checkRunId} の配列で返し、summarizeImplementationChecks の masterApprovedCheckWaivers に渡す。
 * 取得の失敗・欠落・条件の不一致は例外にする（外さない）。PR 自身の変更が原因の失敗にも使えるが、修正が main に入り、
 * 修正以降の main で同じ workflow・同名ジョブが success に戻っていることを求める。
 *  1. 外す check run: 実装PR head SHA・app github-actions・completed・failure・マージ前に完了・マージ時点の同名の最新・
 *     check suite が失敗 run のもの・details_url が失敗 run のジョブ（またはその check run 自身の URL）。
 *  2. 失敗 run: URL が failedRunUrl・同一repo・実装head SHA・completed・failure・作成も最新試行の開始もマージ前。
 *     最新試行のジョブに、その check run と同じ ID・同名の failure のジョブがある。
 *  3. 修正PR: 実装PR以外・同一repo・base main・merged（失敗 run の作成より後、かつ実装PRのマージより後）・merge commit が fixCommitSha。
 *     fixCommitSha が main の祖先（比較 fixCommitSha...main が ahead/identical かつ behind_by 0）。
 *  4. 修正前の main の run（mainFailedRunId）: 失敗 run と同じ workflow（ID・path）・同一repo・main への push・completed・failure・
 *     head が実装PRの merge commit を含み fixCommitSha を含まない・最新試行に同名の failure のジョブがある（実装が main で起こした故障）。
 *  5. 修正後の main の run（mainSuccessRunId）: 失敗 run と同じ workflow（ID・path）・同一repo・main への push・completed・success・
 *     作成が修正PRのマージ以降・head が実装PRの merge commit と fixCommitSha の両方を含む・最新試行に同名のジョブがあり、そのすべてが success。
 *  6. 裁可の日付（JST）: 外す check run の完了日（JST）以降で、今日（JST）以前。
 * 比較はすべて compareCommits(base, head)（API の base...head）で、base が head の祖先かを問う。
 */
export async function verifyMasterApprovedCheckWaivers({ waivers, checkRuns, repository, prNumber, headSha, mergedAt, implementationMergeSha, getRun, listJobs, getPull, compareCommits, now = Date.now() } = {}) {
  validateMasterApprovedCheckWaiversShape(waivers);
  const failAll = message => { throw new Error(`implementation.masterApprovedCheckWaivers: ${message}`); };
  const mergeTime = Date.parse(mergedAt ?? '');
  if (Number.isNaN(mergeTime)) failAll(`実装PRのmergedAtが欠落または不正です: ${mergedAt}`);
  if (!/^[0-9a-f]{40}$/i.test(headSha ?? '') || !isPositiveInteger(prNumber)) failAll('実装PRの番号・head SHAが不正です');
  if (typeof implementationMergeSha !== 'string' || !/^[0-9a-f]{40}$/.test(implementationMergeSha)) failAll(`実装PRの merge commit（implementationMergeSha）が欠落または不正です: ${implementationMergeSha}`);
  if (!Array.isArray(checkRuns)) failAll('実装PRのcheck一覧を取得できません');
  if (typeof repository !== 'string' || !repository.includes('/')) failAll('repository が不正です');
  if ([getRun, listJobs, getPull, compareCommits].some(fn => typeof fn !== 'function')) failAll('run・ジョブ・修正PR・コミット比較を取得できません');
  const runUrl = id => `https://github.com/${repository}/actions/runs/${id}`;
  const sameRepo = value => isSameRepository(value, repository);
  const verified = [];
  for (const waiver of waivers) {
    const fail = message => failAll(`${waiver.check}（check run ${waiver.checkRunId}）: ${message}`);
    // 1. 外す check run
    const check = checkRuns.find(item => item?.id === waiver.checkRunId);
    if (!check) fail('実装PRの head SHA にありません');
    const started = Date.parse(check.started_at ?? '');
    const completed = Date.parse(check.completed_at ?? '');
    if (check.name !== waiver.check || check.app?.slug !== 'github-actions' || check.head_sha !== headSha
      || check.status !== 'completed' || check.conclusion !== 'failure' || !isPositiveInteger(check.check_suite?.id)
      || Number.isNaN(started) || Number.isNaN(completed) || started > completed || completed > mergeTime) {
      fail('実装PRの head SHA の、マージ前に完了した同名の GitHub Actions の failure ではありません');
    }
    let latest = null;
    for (const item of checkRuns) {
      if (item?.name !== check.name) continue;
      const time = parseTimestamp(item.completed_at, `check ${item.name}`);
      if (time !== null && time <= mergeTime && isNewerCompletedCheck(latest, time, item.id)) latest = { completed: time, id: item.id };
    }
    if (latest?.id !== check.id) fail('マージ時点の同名の最新の check run ではありません');
    if (check.details_url !== `${runUrl(waiver.failedRunId)}/job/${check.id}` && check.details_url !== `https://github.com/${repository}/runs/${check.id}`) {
      fail(`details_url が失敗 run ${waiver.failedRunId} のジョブを指していません`);
    }
    // 2. 失敗 run と最新試行のジョブ
    const failed = await getRun(waiver.failedRunId);
    const failedCreated = Date.parse(failed?.created_at ?? '');
    const failedStarted = Date.parse(failed?.run_started_at ?? '');
    if (failed?.id !== waiver.failedRunId || failed.html_url !== waiver.failedRunUrl || waiver.failedRunUrl !== runUrl(waiver.failedRunId)
      || !sameRepo(failed.repository?.full_name) || failed.head_sha !== headSha
      || failed.status !== 'completed' || failed.conclusion !== 'failure' || failed.check_suite_id !== check.check_suite.id
      || !isPositiveInteger(failed.workflow_id) || typeof failed.path !== 'string' || !failed.path
      || Number.isNaN(failedCreated) || failedCreated > mergeTime || Number.isNaN(failedStarted) || failedStarted > mergeTime) {
      fail(`failedRunId ${waiver.failedRunId} が、同一repo・実装head SHA・マージ前に作成され最新試行もマージ前に開始した failure の run（check run の check suite）ではありません`);
    }
    const failedJobs = await listJobs(waiver.failedRunId);
    if (!Array.isArray(failedJobs) || !failedJobs.some(job => job?.id === check.id && job.run_id === failed.id && job.run_attempt === failed.run_attempt
      && job.head_sha === headSha && job.name === waiver.check && job.conclusion === 'failure')) {
      fail(`失敗 run ${waiver.failedRunId} の最新試行に、この check run の failure のジョブがありません`);
    }
    // 3. 修正PRと修正コミット
    if (waiver.fixPr === prNumber) fail('fixPr に実装PR自身は指定できません');
    const fix = await getPull(waiver.fixPr);
    const fixMerged = Date.parse(fix?.merged_at ?? '');
    if (fix?.number !== waiver.fixPr || !sameRepo(fix.base?.repo?.full_name) || fix.base?.ref !== 'main'
      || Number.isNaN(fixMerged) || fixMerged <= failedCreated || fixMerged <= mergeTime || fix.merge_commit_sha !== waiver.fixCommitSha) {
      fail(`fixPr #${waiver.fixPr} が、同一repoの main へ失敗 run の作成と実装PRのマージより後に merged され、merge commit が fixCommitSha の PR ではありません`);
    }
    if (!isAncestorComparison(await compareCommits(waiver.fixCommitSha, 'main'), `${waiver.fixCommitSha}...main`)) fail(`fixCommitSha ${waiver.fixCommitSha} が main の祖先ではありません`);
    const isMainPushRun = (run, id, conclusion) => run?.id === id && run.html_url === runUrl(id)
      && sameRepo(run.repository?.full_name) && sameRepo(run.head_repository?.full_name)
      && run.workflow_id === failed.workflow_id && run.path === failed.path
      && run.head_branch === 'main' && run.event === 'push' && /^[0-9a-f]{40}$/.test(run.head_sha ?? '')
      && run.status === 'completed' && run.conclusion === conclusion;
    const latestJobsNamed = async run => {
      const jobs = await listJobs(run.id);
      return (Array.isArray(jobs) ? jobs.filter(job => job?.name === waiver.check) : [])
        .map(job => ({ ...job, ofRun: job.run_id === run.id && job.run_attempt === run.run_attempt && job.head_sha === run.head_sha }));
    };
    // 4. 修正前の main の run: 実装の merge commit を含み修正を含まない main で、同名のジョブが failure だった
    const before = await getRun(waiver.mainFailedRunId);
    if (!isMainPushRun(before, waiver.mainFailedRunId, 'failure')) {
      fail(`mainFailedRunId ${waiver.mainFailedRunId} が、失敗 run と同じ workflow の main への push の failure ではありません`);
    }
    if (!isAncestorComparison(await compareCommits(implementationMergeSha, before.head_sha), `${implementationMergeSha}...${before.head_sha}`)) fail(`main の run ${waiver.mainFailedRunId} の head ${before.head_sha} が実装PRの merge commit ${implementationMergeSha} を含みません`);
    if (isAncestorComparison(await compareCommits(waiver.fixCommitSha, before.head_sha), `${waiver.fixCommitSha}...${before.head_sha}`)) fail(`main の run ${waiver.mainFailedRunId} の head ${before.head_sha} がすでに fixCommitSha を含みます（修正前の故障ではありません）`);
    const beforeJobs = await latestJobsNamed(before);
    if (!beforeJobs.some(job => job.ofRun && job.conclusion === 'failure')) fail(`main の run ${waiver.mainFailedRunId} の最新試行で、同名のジョブが failure ではありません`);
    // 5. 修正後の main の run
    const success = await getRun(waiver.mainSuccessRunId);
    const successCreated = Date.parse(success?.created_at ?? '');
    if (!isMainPushRun(success, waiver.mainSuccessRunId, 'success') || Number.isNaN(successCreated) || successCreated < fixMerged) {
      fail(`mainSuccessRunId ${waiver.mainSuccessRunId} が、失敗 run と同じ workflow の、修正PRのマージ以降に作られた main への push の success ではありません`);
    }
    if (!isAncestorComparison(await compareCommits(waiver.fixCommitSha, success.head_sha), `${waiver.fixCommitSha}...${success.head_sha}`)) fail(`main の run ${waiver.mainSuccessRunId} の head ${success.head_sha} が fixCommitSha を含みません`);
    if (!isAncestorComparison(await compareCommits(implementationMergeSha, success.head_sha), `${implementationMergeSha}...${success.head_sha}`)) fail(`main の run ${waiver.mainSuccessRunId} の head ${success.head_sha} が実装PRの merge commit ${implementationMergeSha} を含みません`);
    const sameName = await latestJobsNamed(success);
    if (sameName.length === 0 || !sameName.every(job => job.ofRun && job.conclusion === 'success')) {
      fail(`main の run ${waiver.mainSuccessRunId} の最新試行で、同名のジョブが success ではありません`);
    }
    // 6. 裁可の日付（JST）
    if (waiver.approvedDate < jstDate(completed) || waiver.approvedDate > jstDate(now)) {
      fail(`approvedDate ${waiver.approvedDate} が、失敗の日（JST ${jstDate(completed)}）以降・今日（JST ${jstDate(now)}）以前ではありません`);
    }
    verified.push({ check: waiver.check, checkRunId: waiver.checkRunId });
  }
  return verified;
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
  if (!SCOPES.includes(evidence.scope)) throw new Error(`${cmpId}: scope はapp/tooling/test-only/db-onlyのいずれかが必要です`);
  if (!evidence.implementation || !Number.isSafeInteger(evidence.implementation.pr) || evidence.implementation.pr < 1 || !/^[0-9a-f]{40}$/i.test(evidence.implementation.sha ?? '')) {
    throw new Error(`${cmpId}: implementation PR/head SHAが不正です`);
  }
  const declaresWaivers = evidence.implementation.baseFailureWaivers !== undefined;
  if (declaresWaivers) validateBaseFailureWaiversShape(evidence.implementation.baseFailureWaivers, cmpId);
  const declaresGateBodyWaiver = evidence.implementation.taskListGateBodyWaiver !== undefined;
  if (declaresGateBodyWaiver) validateTaskListGateBodyWaiverShape(evidence.implementation.taskListGateBodyWaiver, cmpId);
  const declaresMasterApproved = evidence.implementation.masterApprovedCheckWaivers !== undefined;
  if (declaresMasterApproved) validateMasterApprovedCheckWaiversShape(evidence.implementation.masterApprovedCheckWaivers, cmpId);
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
    if (stage.status === 'passed') {
      // db-only の real は実 MySQL への migration 適用記録をリポジトリ内のファイルとして残す（PR URL だけでは適用を示せない）。
      if (name === 'real' && evidence.scope === 'db-only' && (typeof stage.evidence !== 'string' || /^[a-z][a-z0-9+.-]*:/i.test(stage.evidence))) {
        throw new Error(`${cmpId}: db-onlyのrealの証跡はリポジトリ内ファイル（実MySQLへのmigration適用記録）への参照が必要です`);
      }
      validateReference(stage.evidence, cmpId, options);
    }
    if (stage.status === 'not-applicable') {
      if (typeof stage.reason !== 'string' || !stage.reason.trim()) throw new Error(`${cmpId}: ${name} not-applicableにreasonが必要です`);
      if (name === 'real' && evidence.scope === 'db-only') throw new Error(`${cmpId}: db-onlyのrealはpassed必須です（実MySQLへのmigration適用記録が要ります）`);
      if (name === 'real' && (!REAL_NOT_APPLICABLE_SCOPES.has(evidence.scope) || stage.scope !== evidence.scope)) {
        throw new Error(`${cmpId}: 実機のnot-applicableはtooling/test-onlyで、stage.scopeが証拠のscopeと一致する場合だけです`);
      }
      if (name === 'exploratory' && (!EXPLORATORY_NOT_APPLICABLE_SCOPES.has(evidence.scope) || stage.scope !== evidence.scope)) {
        throw new Error(`${cmpId}: 探索のnot-applicableはtooling/test-only/db-onlyで、stage.scopeが証拠のscopeと一致する場合だけです`);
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
    // 'waived' は証拠JSONが baseFailureWaivers を宣言し、ゲートが verifyBaseFailureWaivers で照合できた failure だけに付く（CMP-261207-0917）。
    // 宣言が無い証拠では受け付けない。例外を使っても success は別に1つ以上必要。
    // TASK_LIST_GATE_BODY_WAIVED は証拠JSONが taskListGateBodyWaiver を申告し、ゲートが verifyTaskListGateBodyWaiver で照合できた failure だけに付く（CMP-261229-2235）。
    // MASTER_APPROVED_CHECK_WAIVED は証拠JSONが masterApprovedCheckWaivers を申告し、ゲートが verifyMasterApprovedCheckWaivers で照合できた failure だけに付く（CMP-261126-2156）。
    const acceptableChecks = new Set(['success', 'skipped', 'neutral', ...(declaresWaivers ? ['waived'] : []), ...(declaresGateBodyWaiver ? [TASK_LIST_GATE_BODY_WAIVED] : []), ...(declaresMasterApproved ? [MASTER_APPROVED_CHECK_WAIVED] : [])]);
    // 申告した check run の集合が、ゲートが照合した集合と同じであること（照合されない申告・照合と違う申告を通さない）。
    if (declaresMasterApproved) {
      const declared = evidence.implementation.masterApprovedCheckWaivers.map(waiver => `${waiver.check}\u0000${waiver.checkRunId}`).sort();
      const verified = Array.isArray(implementation.masterApprovedCheckWaivers)
        ? implementation.masterApprovedCheckWaivers.map(waiver => `${waiver?.check}\u0000${waiver?.checkRunId}`).sort() : null;
      if (!verified || JSON.stringify(declared) !== JSON.stringify(verified)) {
        throw new Error(`${cmpId}: implementation.masterApprovedCheckWaivers の申告が、ゲートの照合した記録と一致しません`);
      }
    }
    // 申告した ID が、ゲートが照合した記録と同じであること（同じ実装PRを指す証拠が複数あっても、照合されない申告を通さない）。
    if (declaresGateBodyWaiver) {
      const declared = evidence.implementation.taskListGateBodyWaiver;
      const verified = implementation.waivedTaskListGateFailure;
      if (!verified || verified.checkRunId !== declared.checkRunId || verified.statusId !== declared.statusId) {
        throw new Error(`${cmpId}: implementation.taskListGateBodyWaiver の記録が、ゲートの照合した記録と一致しません`);
      }
    }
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
  const attemptedFiles = new Set();
  for (const value of Object.values(evidenceByPath)) {
    for (const ref of value ? evidenceReferences(value) : []) {
      if (typeof ref === 'string' && !ref.startsWith('https://') && !attemptedFiles.has(ref)) {
        attemptedFiles.add(ref);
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
