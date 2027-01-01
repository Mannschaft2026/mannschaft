/** 着手・完了申告の前に実効台帳と並行作業を照合する。台帳や連絡板は書き換えない。 */
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { readFileSync, statSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { CHANGE_FILE_NAME, CMP_ID_FORM, gitLedgerReader, readLedger, splitTableRow } from './task-list-ledger.mjs';
import { checkTaskListStructure } from './task-list-structure-check.mjs';
import { SessionBoard } from './session-board.mjs';

const repository = 'Mannschaft2026/mannschaft';
const run = async (cmd, args) => (await promisify(execFile)(cmd, args, { maxBuffer: 64 * 1024 * 1024 })).stdout;
const matchesId = new RegExp('^(?:' + CMP_ID_FORM + ')$');

export function parseArgs(args) {
  if (args.length === 1 && args[0] === '--active') return {};
  const ids = [...new Set(args)];
  if (
    args.length === 3 &&
    matchesId.test(args[0]) &&
    args[1] === '--pr' &&
    /^[1-9]\d*$/.test(args[2]) &&
    Number.isSafeInteger(Number(args[2]))
  ) {
    return { ids: [args[0]], pr: Number(args[2]) };
  }
  if (ids.length && ids.every((id) => matchesId.test(id))) return { ids };
  throw new Error('使い方: node scripts/task-list-audit.mjs --active | <CMP-ID>... | <CMP-ID> --pr <実装PR番号>');
}

// gh の旧版でも各ページを独立に読み、API の上限による途中打ち切りを見落とさない。
export function unpackPages(pages) {
  if (!pages.length) throw new Error('GitHub の応答がありません');
  if (pages.every(Array.isArray)) return pages.flat();
  const key = ['check_runs', 'jobs', 'workflow_runs'].find((k) => Array.isArray(pages[0][k]));
  if (!key || !pages.every((p) => Array.isArray(p[key]) && p.total_count === pages[0].total_count)) {
    throw new Error('一覧の形式または総数がページ間で変化しました');
  }
  const items = pages.flatMap((p) => p[key]);
  if (items.length !== pages[0].total_count || new Set(items.map((i) => i.id)).size !== items.length) {
    throw new Error('GitHub の一覧に欠落または重複があります');
  }
  return key === 'check_runs' ? { check_runs: items } : items;
}

async function get(path) {
  const args = ['api', 'repos/' + repository + '/' + path.replace(/^\//, '')];
  if (!/[?&]per_page=100(?:&|$)/.test(path)) return JSON.parse(await run('gh', args));
  const data = await run('gh', [...args, '--paginate', '--jq', '@json']);
  return unpackPages(
    data
      .trim()
      .split('\n')
      .map((line) => JSON.parse(line)),
  );
}

// 通常は一覧だけで完結する。改名前のパスは REST でのみ取得できる。
async function openPulls() {
  const query = `query($endCursor: String) {
    repository(owner: "Mannschaft2026", name: "mannschaft") {
      pullRequests(first: 50, states: OPEN, after: $endCursor) {
        totalCount pageInfo { hasNextPage endCursor }
        nodes { number title body changedFiles
          files(first: 50) { nodes { path changeType } pageInfo { hasNextPage } }
        }
      }
    }
  }`;
  const response = await run('gh', [
    'api',
    'graphql',
    '--paginate',
    '-f',
    'query=' + query,
    '--jq',
    '.data.repository.pullRequests | @json',
  ]);
  const pages = response
    .trim()
    .split('\n')
    .map((line) => JSON.parse(line));
  const open = pages.flatMap((page) => page.nodes);
  if (pages.some((p) => p.totalCount !== open.length) || pages.at(-1).pageInfo.hasNextPage) {
    throw new Error('PR一覧を全件取得できません。再実行してください');
  }
  return open;
}

export async function loadOpenPulls(get, open) {
  if (new Set(open.map((p) => p.number)).size !== open.length) throw new Error('PR一覧が取得中に変化しました');
  const result = [];
  // まとめた台帳 PR の件名には個別の ID が出ないため全件のファイルを読む。
  for (let i = 0; i < open.length; i += 4) {
    result.push(
      ...(await Promise.all(
        open.slice(i, i + 4).map(async ({ number, title, body, files: page, changedFiles }) => {
          if (
            changedFiles > 0 &&
            page?.nodes.length === changedFiles &&
            !page.pageInfo.hasNextPage &&
            new Set(page.nodes.map((f) => f.path)).size === changedFiles &&
            page.nodes.every((f) => f.path && ['ADDED', 'DELETED', 'MODIFIED'].includes(f.changeType))
          ) {
            return { number, title, body, paths: page.nodes.map((f) => f.path) };
          }
          const files = await get('pulls/' + number + '/files?per_page=100');
          if (
            !files.length ||
            files.length !== changedFiles ||
            new Set(files.map((f) => f.filename)).size !== changedFiles ||
            !files.every((f) => f.filename && (f.status !== 'renamed' || f.previous_filename))
          ) {
            throw new Error('#' + number + ' の変更ファイルを全件確認できません');
          }
          return {
            number,
            title,
            body,
            paths: files.flatMap((f) => [f.filename, f.previous_filename].filter(Boolean)),
          };
        }),
      )),
    );
  }
  return result;
}

export function checkedRows(ledger) {
  const { ok, errors } = checkTaskListStructure(ledger);
  if (!ok) throw new Error(errors.join('\n'));
  return ledger.rows;
}

export function auditRows({ rows, claims, pulls, paths, ids }) {
  const byId = new Map(rows.map((row) => [row.id, row]));
  const mentions = new Map(),
    updates = new Map();
  function add(map, id, number) {
    if (!map.has(id)) map.set(id, new Set());
    map.get(id).add(number);
  }
  const pattern = new RegExp('(?<![a-z0-9])(?:' + CMP_ID_FORM + ')(?![a-z0-9])', 'gi');
  const tokens = (text) => (text.match(pattern) ?? []).map((token) => token.toUpperCase());
  for (const { number, title, body, paths: changed } of pulls) {
    for (const id of tokens(title + '\n' + (body ?? ''))) add(mentions, id, number);
    for (const path of changed) {
      const change = path.match(/^docs\/task-list\/changes\/([^/]+)$/);
      const id = change && CHANGE_FILE_NAME.exec(change[1])?.[1];
      if (id) add(updates, id, number);
      if (path.startsWith('docs/evidence/')) {
        for (const token of tokens(path)) add(updates, token, number);
      }
    }
  }
  const records = new Map();
  for (const path of paths) {
    if (!path.startsWith('docs/evidence/')) continue;
    for (const id of new Set(tokens(path))) {
      if (!records.has(id)) records.set(id, []);
      records.get(id).push(path);
    }
  }
  const report = [];
  for (const id of ids ?? byId.keys()) {
    const row = byId.get(id);
    const [, , title, state, , , evidence] = row
      ? splitTableRow(row.line).map((s) => s.trim())
      : ['', id, '', '未登録', '', '', ''];
    if (!ids && !/^P[1-5] /.test(state.replaceAll('*', ''))) continue;
    report.push({
      id,
      title,
      state,
      claims: claims.filter((c) => c.cmp === id),
      mentions: [...(mentions.get(id) ?? [])],
      updates: [...(updates.get(id) ?? [])],
      references: [...new Set([...evidence.matchAll(/(?:#|\/pull\/)(\d+)/g)].map((m) => Number(m[1])))],
      records: records.get(id) ?? [],
    });
  }
  return report;
}

export function auditExitCode({ items, implementation }) {
  if (items.some((item) => item.updates.length)) return 2;
  if (items.some((item) => item.state === '未登録')) return 1;
  if (implementation && implementation.evidenceValidated !== true) return 3;
  return 0;
}

async function main() {
  const { ids, pr } = parseArgs(process.argv.slice(2));
  const sha = (await run('git', ['rev-parse', 'origin/main'])).trim();
  const latest = (await get('git/ref/heads/main')).object.sha;
  if (sha !== latest) throw new Error('origin/main が古いため git fetch origin main 後に再実行してください');
  const [ledger, board, pulls, files] = await Promise.all([
    readLedger(gitLedgerReader(sha)),
    new SessionBoard('.').read(),
    openPulls().then((open) => loadOpenPulls(get, open)),
    run('git', ['ls-tree', '-r', '--name-only', '-z', sha, '--', 'docs/evidence']),
  ]);
  const items = auditRows({
    rows: checkedRows(ledger),
    claims: board.claims,
    pulls,
    paths: new Set(files.split('\0')),
    ids,
  });
  const report = { main: sha, board: board.head, openPullCount: pulls.length, items };
  if (pr && items[0].state !== '未登録') {
    const { inspectImplementation } = await import('./implementation-evidence.mjs');
    const cmpId = ids[0],
      path = 'docs/evidence/' + cmpId + '.json';
    const fileExists = (p) => statSync(p, { throwIfNoEntry: false })?.isFile() === true;
    const evidence = fileExists(path) ? JSON.parse(readFileSync(path, 'utf8')) : undefined;
    report.implementation = await inspectImplementation({ pr, cmpId, evidence, get, repository, fileExists });
  }
  console.log(JSON.stringify(report, null, 2));
  process.exitCode = auditExitCode(report);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((e) => {
    console.error(e.message);
    process.exitCode = 1;
  });
}
