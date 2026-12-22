#!/usr/bin/env node
/**
 * セッション連絡板: いまの担当と、戦役間の未解決の依頼を origin の専用ブランチで共有する。
 * 正本: docs/development/session-board-plan.md。作業木・index・HEAD・他の ref は変更しない。
 */
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { stat } from 'node:fs/promises';
import { resolve } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';

export const REF = 'refs/heads/coordination/session-board';
const MAX_PUSHES = 8;
const MAX_BRIEF_CHARS = 8000;
const MAX_PATHS = 50;
const DEFAULT_REVIEW_HOURS = 24;

/** 多くの PR が触るため占有できないファイル。 */
const SHARED_PATHS = [
  'docs/task-list.md', 'docs/task-list/', 'docs/openapi.json',
  'frontend/app/types/generated/', 'frontend/app/locales/', 'docs/architecture/er/',
];
/** それ自体と上位を担当にできないディレクトリ。 */
const BROAD_ROOTS = [
  'backend/src/main/java/com/mannschaft/app/', 'backend/src/test/java/com/mannschaft/app/',
  'frontend/app/pages/', 'frontend/app/components/', 'frontend/app/composables/',
];
/** 操作ごとの対象と、必須・任意の引数。 */
const ACTIONS = {
  init: { required: [], optional: [] },
  brief: { required: ['cmp'], optional: ['owner', 'paths'] },
  claim: { folder: 'claims', required: ['cmp', 'owner', 'paths', 'summary'], optional: ['reviewHours'] },
  renew: { folder: 'claims', required: ['id', 'owner'], optional: ['reviewHours'] },
  release: { folder: 'claims', required: ['id', 'owner'], optional: [] },
  handoff: { folder: 'claims', required: ['id', 'owner', 'to'], optional: [] },
  takeover: { folder: 'claims', required: ['id', 'owner', 'evidence'], optional: ['reviewHours'] },
  request: { folder: 'requests', required: ['cmp', 'owner', 'to', 'text'], optional: ['link'] },
  answer: { folder: 'requests', required: ['id', 'cmp', 'owner', 'text'], optional: [] },
  close: { folder: 'requests', required: ['id', 'cmp', 'owner'], optional: [] },
};

// ---- 検証（引数と保存データで共用） ----

const UUID = '[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}';
const FORMATS = {
  uuid: new RegExp(`^${UUID}$`),
  cmp: /^CMP-(?:\d{6}-\d{4}|\d{3})$/,
  claims: new RegExp(`^C-${UUID}$`),
  requests: new RegExp(`^R-${UUID}$`),
};
const check = (ok, message) => { if (!ok) throw new Error(message); };
const checkFormat = (value, format, label) =>
  check(typeof value === 'string' && FORMATS[format].test(value), `${label} の形式が不正`);

function checkText(value, max, label) {
  check(typeof value === 'string' && value.trim() !== '', `${label} が空`);
  check(!/[\p{Cc}\p{Cs}\u2028\u2029]/u.test(value), `${label} に制御文字（改行を含む）は使えない`);
  check([...value].length <= max, `${label} は${max}字まで`);
}
function checkLink(value) {
  checkText(value, 500, 'link');
  check(value.startsWith('https://') && !/\s/.test(value) && URL.canParse(value), 'link は https:// の URL だけ');
  const { username, password } = new URL(value);
  check(!username && !password, 'link に認証情報は書けない');
}
function checkDate(value, label) {
  const time = typeof value === 'string' ? Date.parse(value) : NaN;
  check(!Number.isNaN(time) && new Date(time).toISOString() === value, `${label} が日時ではない`);
}
/** リポジトリ相対パスとして正しいか。範囲の広さは checkClaimable で見る。 */
function checkPath(path) {
  checkText(path, 300, 'パス');
  check(!/^(?:\/|[a-z]:)/i.test(path) && !path.includes('\\'), `リポジトリ相対の / 区切りで指定する: ${path}`);
  const segments = path.replace(/\/$/, '').split('/');
  // 前後の空白とワイルドカードは、どのファイルとも一致せず「重なりなし」に見えてしまう
  check(segments.every(s => s && s !== '.' && s !== '..' && s === s.trim() && !/[*?]/.test(s)), `パスが不正: ${path}`);
}
function checkPaths(paths) {
  check(Array.isArray(paths) && paths.length > 0, 'paths が空');
  paths.forEach(checkPath);
}
function checkKeys(value, required, optional, label) {
  check(value !== null && typeof value === 'object' && !Array.isArray(value), `${label} がオブジェクトではない`);
  for (const key of required) check(value[key] !== undefined, `${label} に ${key} が無い`);
  for (const key of Object.keys(value)) check(required.includes(key) || optional.includes(key), `${label} に未知の ${key} がある`);
}

const validators = {
  claims(doc) {
    checkKeys(doc, ['id', 'cmp', 'owner', 'paths', 'summary', 'claimedAt', 'reviewAt'], ['takeover'], '担当');
    checkFormat(doc.cmp, 'cmp', 'cmp');
    checkFormat(doc.owner, 'uuid', 'owner');
    checkPaths(doc.paths);
    check(doc.paths.length <= MAX_PATHS, `担当は1件${MAX_PATHS}パスまで`);
    checkText(doc.summary, 200, 'summary');
    checkDate(doc.claimedAt, 'claimedAt');
    checkDate(doc.reviewAt, 'reviewAt');
    if (doc.takeover !== undefined) {
      checkKeys(doc.takeover, ['from', 'evidence', 'at'], [], 'takeover');
      checkFormat(doc.takeover.from, 'uuid', 'takeover.from');
      checkText(doc.takeover.evidence, 500, 'evidence');
      checkDate(doc.takeover.at, 'takeover.at');
    }
  },
  requests(doc) {
    checkKeys(doc, ['id', 'from', 'to', 'text', 'state', 'createdAt'], ['link', 'answer'], '依頼');
    checkKeys(doc.from, ['cmp', 'owner'], [], 'from');
    checkFormat(doc.from.cmp, 'cmp', 'from.cmp');
    checkFormat(doc.from.owner, 'uuid', 'from.owner');
    checkFormat(doc.to, 'cmp', 'to');
    checkText(doc.text, 500, 'text');
    if (doc.link !== undefined) checkLink(doc.link);
    check(['open', 'answered'].includes(doc.state), 'state が不正');
    check((doc.state === 'answered') === (doc.answer !== undefined), 'state と answer が食い違う');
    if (doc.answer !== undefined) checkText(doc.answer, 500, 'answer');
    checkDate(doc.createdAt, 'createdAt');
  },
};
function validateDoc(folder, id, doc) {
  validators[folder](doc);
  checkFormat(doc.id, folder, 'id');
  check(doc.id === id, 'id がファイル名と一致しない');
  return doc;
}

function validateOptions(action, options) {
  const { folder, required, optional } = ACTIONS[action];
  const given = Object.fromEntries(Object.entries(options).filter(([, value]) => value !== undefined));
  checkKeys(given, required, optional, `${action} の引数`);
  if (given.id !== undefined) checkFormat(given.id, folder, 'id');
  if (given.cmp !== undefined) checkFormat(given.cmp, 'cmp', 'cmp');
  if (given.owner !== undefined) checkFormat(given.owner, 'uuid', 'owner（UUIDv4・小文字）');
  if (given.to !== undefined) checkFormat(given.to, action === 'handoff' ? 'uuid' : 'cmp', 'to');
  if (given.paths !== undefined) checkPaths(given.paths);
  if (given.evidence !== undefined) checkText(given.evidence, 500, 'evidence');
  if (given.reviewHours !== undefined) {
    check(/^[1-9]\d{0,2}$/.test(String(given.reviewHours)) && Number(given.reviewHours) <= 168, 'review-hours は1〜168の整数');
  }
  return given;
}

// ---- パスの重なり ----

// Windows に合わせて大文字小文字を区別しない。比較用の形で、表示には使わない
const fold = path => path.normalize('NFC').toLowerCase();
const bare = path => path.replace(/\/$/, '');
const foldedOverlap = (a, b) =>
  bare(a) === bare(b) || (a.endsWith('/') && b.startsWith(a)) || (b.endsWith('/') && a.startsWith(b));
const isShared = path => SHARED_PATHS.some(shared => foldedOverlap(fold(shared), fold(path)));

function checkClaimable(path) {
  check(!isShared(path), `多くのPRが触る共有ファイルは担当にできない: ${path}`);
  check(!path.endsWith('/') || bare(path).split('/').length >= 3, `ディレクトリは3階層以上で指定する: ${path}`);
  check(!BROAD_ROOTS.some(root => fold(root).startsWith(`${bare(fold(path))}/`)), `範囲が広すぎる。配下のドメイン単位で指定する: ${path}`);
}

/** 担当1件につき1要素。最初に重なった組を示す。 */
function findConflicts(claims, paths) {
  const requested = paths.map(path => ({ path, key: fold(path) }));
  return claims.flatMap(claim => {
    const pairs = claim.paths.flatMap(path => {
      const key = fold(path);
      return requested.filter(r => foldedOverlap(key, r.key)).map(r => ({ path, requested: r.path }));
    });
    return pairs.length ? [{ claim, ...pairs[0], overlapCount: pairs.length }] : [];
  });
}

// ---- 更新内容。最新の盤面に対する条件を確かめ、保存する内容（null は削除）を返す ----

const hoursLater = (now, hours = DEFAULT_REVIEW_HOURS) => new Date(now + Number(hours) * 3_600_000).toISOString();

function transition(board, action, id, options) {
  const now = Date.now();
  const at = new Date(now).toISOString();
  const { cmp, owner } = options;
  if (action === 'claim') {
    const conflicts = findConflicts(board.claims, options.paths);
    const lines = conflicts.slice(0, 10).map(c => `${c.claim.cmp} の担当 ${c.claim.id}: ${c.path}（要求: ${c.requested}）`);
    if (conflicts.length > lines.length) lines.push(`ほか${conflicts.length - lines.length}件`);
    check(conflicts.length === 0, `既存の担当と重なる\n${lines.join('\n')}`);
    return { id, cmp, owner, paths: options.paths, summary: options.summary, claimedAt: at, reviewAt: hoursLater(now, options.reviewHours) };
  }
  if (action === 'request') {
    const { to, text, link } = options;
    return { id, from: { cmp, owner }, to, text, ...(link && { link }), state: 'open', createdAt: at };
  }
  const current = board[ACTIONS[action].folder].find(doc => doc.id === id);
  check(current, `${id} は連絡板に無い（終了済みか、番号の誤り）`);
  if (['renew', 'release', 'handoff'].includes(action)) check(current.owner === owner, `${id} の owner ではない`);
  switch (action) {
    case 'renew': return { ...current, reviewAt: hoursLater(now, options.reviewHours) };
    case 'handoff': return { ...current, owner: options.to };
    case 'takeover': return {
      ...current, owner, reviewAt: hoursLater(now, options.reviewHours),
      takeover: { from: current.owner, evidence: options.evidence, at },
    };
    case 'answer':
      check(current.to === cmp, `回答できるのは宛先の ${current.to} だけ`);
      check(current.state === 'open', `${id} は回答済み`);
      return { ...current, state: 'answered', answer: options.text };
    case 'close':
      check(current.from.cmp === cmp, `終了できるのは依頼元の ${current.from.cmp} だけ`);
      return null;
    default: return null; // release
  }
}

// ---- Git ----

/** 標準出力をそのまま返す。失敗時は接続先と資格情報を伏せて投げる。 */
export function git(repo, args, input) {
  return new Promise((success, failure) => {
    const child = spawn('git', args, {
      cwd: repo, windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'], env: { ...process.env, GIT_TERMINAL_PROMPT: '0' },
    });
    const chunks = [];
    let err = '';
    child.stdout.on('data', chunk => chunks.push(chunk));
    child.stderr.setEncoding('utf8');
    child.stderr.on('data', chunk => { err = (err + chunk).slice(-4000); });
    child.on('error', () => failure(new Error('Gitを起動できない')));
    child.on('close', code => {
      if (code !== 0) {
        const reason = err.replace(/(?:https?:\/\/|ssh:\/\/|git@)[^\s]+/gi, '[remote]')
          .replace(/(?:token|password|authorization|credential)[^\r\n]*/gi, '[資格情報関連の診断を省略]').trim().slice(-600);
        return failure(Object.assign(new Error(`Git ${args[0]} が失敗 (exit ${code}): ${reason}`), { code }));
      }
      try { success(new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(Buffer.concat(chunks))); }
      catch { failure(new Error(`Git ${args[0]} の出力がUTF-8ではない`)); }
    });
    child.stdin.on('error', () => {}); // 入力を読まずに終わる失敗は終了コードで扱う
    child.stdin.end(input);
  });
}

/** cat-file --batch の出力を本文の配列へ分ける。大きさはバイト数なので Buffer で数える。 */
function parseBatch(output, entries) {
  const buffer = Buffer.from(output);
  let offset = 0;
  return entries.map(({ path, sha }) => {
    const lineEnd = buffer.indexOf('\n', offset);
    const [name, type, size] = buffer.toString('utf8', offset, lineEnd).split(' ');
    const end = lineEnd + 1 + Number(size);
    check(lineEnd >= 0 && name === sha && type === 'blob' && buffer[end] === 0x0a, `${path} を読めない`);
    offset = end + 1;
    return buffer.toString('utf8', lineEnd + 1, end);
  });
}

export class SessionBoard {
  constructor(repo, runner = git) {
    this.repo = resolve(repo);
    this.git = (args, input) => runner(this.repo, args, input);
  }

  async remoteHead() {
    const output = (await this.git(['ls-remote', '--refs', 'origin', REF])).trim();
    if (!output) return null;
    const [, sha, ref] = /^([0-9a-f]{40,64})\t(\S+)$/.exec(output) ?? [];
    check(ref === REF, 'origin の応答が不正');
    return sha;
  }

  async fetch(sha) {
    await this.git(['fetch', '--no-write-fetch-head', '--no-tags', '--no-filter', '--refmap=', 'origin', sha]);
  }

  /** 最新の盤面を読む。1件でも壊れていれば全体を失敗させ、「担当なし」と取り違えない。 */
  async read() {
    const head = await this.remoteHead();
    check(head, '連絡板が未作成。init が必要');
    await this.fetch(head);
    const entries = (await this.git(['ls-tree', '-r', '-z', head])).split('\0').filter(Boolean).map(line => {
      const [, sha, path] = /^100644 blob ([0-9a-f]+)\t([^]+)$/.exec(line) ?? [];
      const [, folder, id] = /^(claims|requests)\/([^/]+)\.json$/.exec(path) ?? [];
      check(path === 'board.json' || folder, `連絡板に想定外のファイルがある: ${path ?? line}`);
      return { sha, path, folder, id };
    });
    check(entries.some(entry => entry.path === 'board.json'), '連絡板が壊れている: board.json が無い');
    const bodies = parseBatch(await this.git(['cat-file', '--batch'], entries.map(e => `${e.sha}\n`).join('')), entries);
    const board = { head, entries, claims: [], requests: [] };
    entries.forEach(({ path, folder, id }, i) => {
      try {
        const doc = JSON.parse(bodies[i]);
        if (folder) board[folder].push(validateDoc(folder, id, doc));
        else {
          checkKeys(doc, ['schema'], [], 'board.json');
          check(doc.schema === 1, '対応していない schema');
        }
      } catch (error) { throw new Error(`連絡板が壊れている: ${path}: ${error.message}`); }
    });
    return board;
  }

  /** 盤面の1ファイルを差し替えた commit を作る。呼び出し回数は件数によらない。 */
  async commit(board, path, doc, message) {
    const entries = board.entries.filter(entry => entry.path !== path);
    if (doc) entries.push({ path, sha: (await this.git(['hash-object', '-w', '--stdin'], `${JSON.stringify(doc, null, 2)}\n`)).trim() });
    const root = entries.filter(e => !e.path.includes('/')).map(e => `100644 blob ${e.sha}\t${e.path}\n`);
    for (const folder of ['claims', 'requests']) {
      const files = entries.filter(e => e.path.startsWith(`${folder}/`)).map(e => `100644 blob ${e.sha}\t${e.path.slice(folder.length + 1)}\n`);
      if (files.length) root.push(`040000 tree ${(await this.git(['mktree'], files.join(''))).trim()}\t${folder}\n`);
    }
    const tree = (await this.git(['mktree'], root.join(''))).trim();
    // 同じ内容・同じ時刻でも別の commit になるよう識別子を入れ、他者の成立を自分のものと取り違えない
    const text = `連絡板: ${message}\n\n操作: ${randomUUID()}`;
    return (await this.git(['commit-tree', tree, ...(board.head ? ['-p', board.head] : []), '-m', text])).trim();
  }

  push(candidate) { return this.git(['push', 'origin', `${candidate}:${REF}`]); }

  async isAncestor(candidate, head) {
    try { await this.git(['merge-base', '--is-ancestor', candidate, head]); return true; }
    catch (error) { if (error.code === 1) return false; throw error; }
  }

  async init() {
    const existing = await this.remoteHead();
    if (existing) return { action: 'init', created: false, head: existing };
    const candidate = await this.commit({ head: null, entries: [] }, 'board.json', { schema: 1 }, 'init');
    try { await this.push(candidate); }
    catch (error) {
      const head = await this.remoteHead();
      if (!head) throw error;
      await this.fetch(head);
      return { action: 'init', created: await this.isAncestor(candidate, head), head };
    }
    return { action: 'init', created: true, head: candidate };
  }

  /** 末尾 / の無いパスはファイルを表す。実在するディレクトリなら書き間違いなので拒否する。 */
  async checkNotDirectory(paths) {
    const root = (await this.git(['rev-parse', '--show-toplevel'])).trim();
    for (const path of paths.filter(p => !p.endsWith('/'))) {
      const info = await stat(resolve(root, path)).catch(error => {
        if (['ENOENT', 'ENOTDIR'].includes(error.code)) return null;
        throw error;
      });
      check(!info?.isDirectory(), `ディレクトリは末尾に / を付ける: ${path}`);
    }
  }

  async mutate(action, options) {
    const folder = Object.hasOwn(ACTIONS, action) && ACTIONS[action].folder;
    check(folder, `不明な更新操作: ${action}`);
    const given = validateOptions(action, options);
    if (action === 'claim') {
      given.paths.forEach(checkClaimable);
      await this.checkNotDirectory(given.paths);
    }
    const id = given.id ?? `${folder === 'claims' ? 'C' : 'R'}-${randomUUID()}`;
    const build = async board => {
      const doc = transition(board, action, id, given);
      if (doc) validateDoc(folder, id, doc);
      return this.commit(board, `${folder}/${id}.json`, doc, `${action} ${id}\n\nowner: ${given.owner}`);
    };

    let board = await this.read();
    let candidate = await build(board);
    for (let pushes = 1; ; pushes++) {
      try {
        await this.push(candidate);
        return { action, id, head: candidate, recovered: false };
      } catch (pushError) {
        let latest;
        try {
          latest = await this.read();
          if (await this.isAncestor(candidate, latest.head)) return { action, id, head: latest.head, recovered: true };
        } catch (error) {
          throw new Error(`更新の成否を判定できない。brief で確かめること: ${error.message}\n${pushError.message}`);
        }
        check(pushes < MAX_PUSHES, `push を${MAX_PUSHES}回試みたが成立しない: ${pushError.message}`);
        await sleep(Math.random() * Math.min(1000, 100 * 2 ** pushes));
        // 先端が同じなら同じ commit を送り直す。遅れて届いた前回分とも二重にならない。
        // 先端が進んでいれば前回分はもう成立しないので、最新の盤面で条件から確かめ直す
        if (latest.head !== board.head) {
          board = latest;
          candidate = await build(board);
        }
      }
    }
  }

  async brief(options) {
    const { cmp, owner, paths = [] } = validateOptions('brief', options);
    await this.checkNotDirectory(paths);
    const { head, claims, requests } = await this.read();
    const now = Date.now();
    const overdue = claim => Date.parse(claim.reviewAt) < now;
    const oldestFirst = key => (a, b) => a[key].localeCompare(b[key]);
    claims.sort(oldestFirst('claimedAt'));
    requests.sort(oldestFirst('createdAt'));

    // 載せる優先順
    const all = {
      conflicts: findConflicts(claims.filter(c => c.owner !== owner), paths).map(({ claim, path, requested, overlapCount }) => ({
        id: claim.id, cmp: claim.cmp, owner: claim.owner, path, requested,
        ...(overlapCount > 1 && { overlapCount }), // 省略時は1組
        reviewAt: claim.reviewAt, overdue: overdue(claim),
      })),
      inbox: requests.filter(r => r.to === cmp && r.state === 'open'),
      outbox: requests.filter(r => r.from.cmp === cmp && r.state === 'answered'),
      mine: claims.filter(c => (owner ? c.owner === owner : c.cmp === cmp))
        .map(({ paths: held, ...claim }) => ({ ...claim, pathCount: held.length, overdue: overdue(claim) })),
      sharedPaths: paths.filter(isShared),
    };
    const kinds = Object.keys(all);
    const counted = kinds.filter(kind => kind !== 'sharedPaths' || all.sharedPaths.length); // 該当なしの sharedPaths は件数に出さない
    const tally = count => Object.fromEntries(counted.map(kind => [kind, count(kind)]));
    const result = { head, cmp, counts: tally(kind => all[kind].length), omitted: tally(kind => all[kind].length) };
    for (const kind of kinds) result[kind] = [];
    for (const kind of kinds) {
      for (const item of all[kind]) {
        result[kind].push(item);
        result.omitted[kind]--;
        if (render(result).length > MAX_BRIEF_CHARS) {
          result[kind].pop();
          result.omitted[kind]++;
          return result; // 優先度の低いものを隙間に詰めない
        }
      }
    }
    return result;
  }
}

// ---- CLI ----

const render = result => `${JSON.stringify(result)}\n`;

function parseArgs([action, ...args]) {
  check(Object.hasOwn(ACTIONS, action ?? ''), `操作は ${Object.keys(ACTIONS).join(' / ')} のどれか`);
  const allowed = ['repo', ...ACTIONS[action].required, ...ACTIONS[action].optional];
  const options = {};
  for (let i = 0; i < args.length; i += 2) {
    const [name, value] = [args[i], args[i + 1]];
    const key = allowed.find(field => name === `--${field.replace(/[A-Z]/g, c => `-${c.toLowerCase()}`)}`);
    check(key, `${action} に使えない引数: ${name}`);
    check(options[key] === undefined, `引数が重複: ${name}`);
    check(value && !value.startsWith('--'), `値が無い: ${name}`);
    options[key] = key === 'paths' ? value.split(',') : value;
  }
  const { repo = process.cwd(), ...rest } = options;
  return { action, repo, options: rest };
}

async function main() {
  const { action, repo, options } = parseArgs(process.argv.slice(2));
  const board = new SessionBoard(repo);
  const result = action === 'init' ? await board.init()
    : action === 'brief' ? await board.brief(options) : await board.mutate(action, options);
  process.stdout.write(render(result));
}
if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(error => { console.error(error.message); process.exitCode = 1; });
}
