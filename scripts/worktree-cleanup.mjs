#!/usr/bin/env node
/**
 * 足軽 worktree の安全な棚卸し・撤去。
 * 既定は dry-run。--apply は clean な agent-* のworktree登録だけを撤去し、branchは絶対に削除しない。
 * 業務ブランチ（feature等）は、PR が MERGED かつ HEAD 一致（または origin/main の祖先）の場合のみ撤去候補。
 */
import { execFile } from 'node:child_process';
import { existsSync } from 'node:fs';
import { lstat, readdir, readFile, writeFile } from 'node:fs/promises';
import { dirname, join, resolve } from 'node:path';
import { promisify } from 'node:util';

const execFileAsync = promisify(execFile);

// PR 照合の対象リポジトリ（主: 移管後、従: 移管前）。どちらかの取得に失敗したら推測せず温存する。
const PR_REPOS = ['Mannschaft2026/mannschaft', 'kenta-0420/mannschaft'];
const PR_FETCH_LIMIT = 20000;
// 撤去候補（--apply で撤去する）になる理由。
const REMOVABLE_REASONS = ['clean-stale-agent', 'pr-merged-clean'];

/**
 * 全PRをまとめ取りして headRefName 別の索引にする（worktree ごとの API 呼び出しはしない）。
 * テスト用に WORKTREE_CLEANUP_PR_FIXTURE（JSON ファイルパス。'FAIL' なら失敗）で gh を差し替えられる。
 */
async function fetchPrIndex() {
  const byBranch = new Map();
  const fixture = process.env.WORKTREE_CLEANUP_PR_FIXTURE;
  const batches = [];
  if (fixture !== undefined) {
    if (fixture === 'FAIL') throw new Error('PR fixture: 取得失敗を模擬');
    batches.push(JSON.parse(await readFile(fixture, 'utf8')));
  } else {
    for (const repo of PR_REPOS) {
      try {
        const { stdout } = await execFileAsync('gh', ['pr', 'list', '--repo', repo, '--state', 'all', '--limit', String(PR_FETCH_LIMIT),
          '--json', 'headRefName,headRefOid,number,state'], { windowsHide: true, maxBuffer: 256 * 1024 * 1024, timeout: 600000 });
        const list = JSON.parse(stdout);
        // 上限ちょうどなら取り切れていない恐れ。PR なしと誤判定しないよう失敗扱いにする。
        if (list.length >= PR_FETCH_LIMIT) throw new Error(`PR が上限 ${PR_FETCH_LIMIT} 件に達した（取得が切れた恐れ）`);
        batches.push(list);
      } catch (error) {
        throw new Error(`gh pr list ${repo}: ${(error.stderr || error.message).toString().trim().slice(0, 200)}`);
      }
    }
  }
  for (const pr of batches.flat()) {
    if (!byBranch.has(pr.headRefName)) byBranch.set(pr.headRefName, []);
    byBranch.get(pr.headRefName).push(pr);
  }
  return byBranch;
}

function prIndex(config) {
  config.prIndexPromise ??= fetchPrIndex().then((index) => ({ index }), (error) => ({ error: error.message }));
  return config.prIndexPromise;
}

async function headOf(path) {
  const result = await git(path, ['rev-parse', 'HEAD'], true);
  return result.failed ? null : result.stdout.trim();
}

async function isAncestorOfMain(path, head) {
  const result = await git(path, ['merge-base', '--is-ancestor', head, 'origin/main'], true);
  return !result.failed;
}

/** 業務ブランチの worktree を PR 状態で判定する。MERGED かつ HEAD 一致（または origin/main の祖先）以外は温存。 */
async function classifyBusinessBranch(path, branch, config) {
  if (!branch) return { reason: 'protected-branch', detail: 'detached HEAD（ブランチ無し）は PR 照合できないため温存' };
  const looked = await prIndex(config);
  if (looked.error) return { reason: 'pr-lookup-failed', detail: `PR照合に失敗したため温存: ${looked.error}` };
  const prs = looked.index.get(branch) ?? [];
  if (prs.length === 0) return { reason: 'pr-none', detail: '該当ブランチの PR が無いため温存' };
  const head = await headOf(path);
  if (!head) return { reason: 'inspection-failed', detail: 'HEAD取得に失敗したため安全側で保持' };
  const merged = prs.filter((pr) => pr.state === 'MERGED');
  const hit = merged.find((pr) => pr.headRefOid === head);
  if (hit) return { reason: 'pr-merged-clean', detail: `PR #${hit.number} が MERGED かつ HEAD 一致。apply時に撤去可能` };
  if (merged.length > 0 && await isAncestorOfMain(path, head)) {
    return { reason: 'pr-merged-clean', detail: `PR #${merged[0].number} が MERGED かつ HEAD は origin/main の祖先。apply時に撤去可能` };
  }
  if (prs.some((pr) => pr.state === 'OPEN')) return { reason: 'pr-open', detail: 'PR が OPEN のため温存' };
  if (merged.length > 0) return { reason: 'pr-head-mismatch', detail: 'MERGED PR の head とローカル HEAD が不一致（未取り込みコミットの恐れ）のため温存' };
  return { reason: 'pr-closed-unmerged', detail: 'PR が未マージのまま CLOSED のため温存' };
}

function options(argv) {
  const result = { repo: process.cwd(), days: 7, limit: 60, apply: false, check: false, json: false };
  for (let index = 0; index < argv.length; index += 1) {
    const value = argv[index];
    if (value === '--apply') result.apply = true;
    else if (value === '--check') result.check = true;
    else if (value === '--json') result.json = true;
    else if (value === '--repo') result.repo = resolve(argv[++index]);
    else if (value === '--days') result.days = Number(argv[++index]);
    else if (value === '--limit') result.limit = Number(argv[++index]);
    else if (value === '--out') result.out = resolve(argv[++index]);
    else throw new Error(`未対応の引数: ${value}`);
  }
  if (!Number.isInteger(result.days) || result.days < 0) throw new Error('--days は0以上の整数です');
  if (!Number.isInteger(result.limit) || result.limit < 1) throw new Error('--limit は1以上の整数です');
  return result;
}

async function git(repo, args, allowFailure = false) {
  try {
    return await execFileAsync('git', ['-c', `safe.directory=${resolve(repo)}`, ...args], { cwd: repo, windowsHide: true });
  } catch (error) {
    if (allowFailure) return { stdout: error.stdout ?? '', stderr: error.stderr ?? '', failed: true };
    throw new Error(`git ${args.join(' ')}: ${(error.stderr || error.message).trim()}`);
  }
}

function parseWorktrees(text) {
  return text.trim().split(/\r?\n\r?\n/).filter(Boolean).map((block) => {
    const item = {};
    for (const line of block.split(/\r?\n/)) {
      const [key, ...rest] = line.split(' ');
      item[key] = rest.join(' ');
    }
    return item;
  });
}

function shortBranch(branch = '') {
  return branch.replace(/^refs\/heads\//, '');
}

async function hasIndexLock(path) {
  const result = await git(path, ['rev-parse', '--git-path', 'index.lock'], true);
  if (result.failed) return { ok: false, exists: false };
  return { ok: true, exists: existsSync(result.stdout.trim()) };
}

async function commitEpoch(path) {
  const result = await git(path, ['log', '-1', '--format=%ct'], true);
  const epoch = Number(result.stdout.trim());
  return Number.isFinite(epoch) ? { ok: true, epoch } : { ok: false, epoch: null };
}

async function isDirty(path) {
  const result = await git(path, ['status', '--porcelain'], true);
  return result.failed ? { ok: false, dirty: false } : { ok: true, dirty: result.stdout.trim().length > 0 };
}

async function nestedJunction(path) {
  const candidate = join(path, 'frontend', 'node_modules');
  try {
    const stat = await lstat(candidate);
    return stat.isSymbolicLink();
  } catch (error) {
    if (error.code === 'ENOENT') return false;
    // 読み取り不能も、リンク先へ到達する削除を避けるため安全側に倒す。
    return true;
  }
}

async function diskEntries(root, registered) {
  const base = join(root, '.claude', 'worktrees');
  if (!existsSync(base)) return [];
  const names = await readdir(base);
  const entries = [];
  for (const name of names) {
    const path = join(base, name);
    const stat = await lstat(path);
    if (registered.has(resolve(path))) continue;
    if (stat.isSymbolicLink()) {
      entries.push({ path, name, kind: 'junction', reason: 'junction-link-only-manual', stale: false,
        detail: 'junction/シンボリックリンクはリンクだけを外してから再実行。リンク先は削除しない' });
    } else if (stat.isDirectory()) {
      entries.push({ path, name, kind: 'orphan', reason: name.startsWith('agent-') ? 'orphan-agent-manual' : 'non-agent-path', stale: false,
        detail: '未登録ディレクトリはGitのdirty判定ができないため自動削除しない' });
    }
  }
  return entries;
}

async function inspect(root, config) {
  const listed = parseWorktrees((await git(root, ['worktree', 'list', '--porcelain'])).stdout);
  const registered = new Set(listed.map((item) => resolve(item.worktree)));
  const cutoff = Math.floor(Date.now() / 1000) - config.days * 86400;
  const entries = [];
  for (const item of listed) {
    const path = resolve(item.worktree);
    const name = path.split(/[\\/]/).at(-1);
    const branch = shortBranch(item.branch);
    const agentPath = resolve(dirname(path)) === resolve(join(root, '.claude', 'worktrees')) && name.startsWith('agent-');
    const missing = !existsSync(path);
    const base = { path, name, branch, kind: 'worktree', stale: false };
    if (missing || item.prunable !== undefined) {
      entries.push({ ...base, kind: 'prunable', reason: agentPath ? 'prunable-missing' : 'non-agent-path', stale: agentPath,
        detail: 'git worktree prune で登録を整理可能。ディレクトリ実体は自動削除しない' });
      continue;
    }
    if (!agentPath) {
      entries.push({ ...base, reason: 'non-agent-path', detail: '対象は .claude/worktrees/agent-* のみ' });
      continue;
    }
    const epoch = await commitEpoch(path);
    if (!epoch.ok) {
      entries.push({ ...base, stale: true, reason: 'inspection-failed', detail: 'HEAD取得に失敗したため安全側で保持' });
      continue;
    }
    const stale = epoch.epoch < cutoff;
    base.stale = stale;
    if (!stale) {
      entries.push({ ...base, reason: 'recent', detail: '閾値以内のため保持' });
    } else if (item.locked !== undefined) {
      entries.push({ ...base, reason: 'locked', detail: 'worktree lock のため保持。稼働確認後に手動unlockが必要' });
    } else if (await nestedJunction(path)) {
      entries.push({ ...base, reason: 'nested-junction', detail: 'frontend/node_modules のjunction/シンボリックリンクを検出。リンクだけを外してから再実行し、リンク先は削除しない' });
    } else {
      const indexLock = await hasIndexLock(path);
      if (!indexLock.ok) {
        entries.push({ ...base, reason: 'inspection-failed', detail: 'index.lock確認に失敗したため安全側で保持' });
      } else if (indexLock.exists) {
      entries.push({ ...base, reason: 'index-lock-unverified', detail: 'index.lock を検出。関連gitプロセス未確認のため保持し、lockは削除しない' });
      } else {
        const dirty = await isDirty(path);
        if (!dirty.ok) {
          entries.push({ ...base, reason: 'inspection-failed', detail: 'dirty確認に失敗したため安全側で保持' });
        } else if (dirty.dirty) {
          entries.push({ ...base, reason: 'dirty', detail: '未コミット変更があるため保持' });
        } else if (!branch.startsWith('worktree-agent-')) {
          entries.push({ ...base, ...await classifyBusinessBranch(path, branch, config) });
        } else {
          entries.push({ ...base, reason: 'clean-stale-agent', detail: 'apply時に撤去可能' });
        }
      }
    }
  }
  entries.push(...await diskEntries(root, registered));
  return { cutoff, entries, totalWorktrees: listed.length };
}

function summarize(inspection, removed = [], before = null) {
  const removable = inspection.entries.filter((entry) => REMOVABLE_REASONS.includes(entry.reason)).length;
  const reasons = {};
  for (const entry of (before ?? inspection).entries) reasons[entry.reason] = (reasons[entry.reason] ?? 0) + 1;
  const staleRemaining = inspection.entries.filter((entry) => entry.stale).length;
  const retained = inspection.entries.filter((entry) => !removed.includes(entry.path) && !REMOVABLE_REASONS.includes(entry.reason)).length;
  return {
    cutoff: new Date(inspection.cutoff * 1000).toISOString(),
    entries: inspection.entries,
    removed,
    reasons,
    counts: {
      totalWorktrees: inspection.totalWorktrees,
      targets: inspection.entries.filter((entry) => entry.name?.startsWith('agent-')).length,
      removable,
      removed: removed.length,
      retained,
      staleRemaining,
      failures: inspection.entries.filter((entry) => ['dirty', 'locked', 'nested-junction', 'index-lock-unverified', 'inspection-failed', 'prunable-missing', 'junction-link-only-manual', 'orphan-agent-manual', 'pr-lookup-failed'].includes(entry.reason)).map((entry) => ({ path: entry.path, reason: entry.reason })),
    },
  };
}

async function apply(root, inspection) {
  const removed = [];
  for (const entry of inspection.entries.filter((candidate) => REMOVABLE_REASONS.includes(candidate.reason))) {
    const removal = await git(root, ['worktree', 'remove', '--force', entry.path], true);
    if (removal.failed) continue;
    removed.push(entry.path);
  }
  return removed;
}

function render(result, json) {
  if (json) return JSON.stringify(result, null, 2);
  const lines = [
    `対象数: ${result.counts.targets}`, `削除数: ${result.counts.removed}`, `保持数: ${result.counts.retained}`,
    `残存stale数: ${result.counts.staleRemaining}`, `全worktree数: ${result.counts.totalWorktrees}`,
  ];
  lines.push('--- 理由別集計（判定時点。撤去候補=clean-stale-agent / pr-merged-clean）---');
  for (const [reason, count] of Object.entries(result.reasons).sort((a, b) => b[1] - a[1])) lines.push(`  ${reason}: ${count}`);
  for (const entry of result.entries) lines.push(`${entry.reason}: ${entry.path}${entry.detail ? ` (${entry.detail})` : ''}`);
  return lines.join('\n');
}

async function main() {
  const config = options(process.argv.slice(2));
  // worktree 内から起動しても、本陣の共通 git directory を基準にする。
  const commonDir = (await git(config.repo, ['rev-parse', '--path-format=absolute', '--git-common-dir'])).stdout.trim();
  config.repo = resolve(dirname(commonDir));
  const before = await inspect(config.repo, config);
  const removed = config.apply ? await apply(config.repo, before) : [];
  const after = config.apply ? await inspect(config.repo, config) : before;
  const result = summarize(after, removed, before);
  const text = render(result, config.json);
  // 日本語の出力は UTF-8。cp932 コンソールで化ける場合は --out でファイルへ書き（BOM付きUTF-8）、そちらを開く。
  if (config.out) await writeFile(config.out, String.fromCharCode(0xFEFF) + text + '\n', 'utf8');
  else console.log(text);
  if (config.check && (result.counts.totalWorktrees > config.limit || result.counts.staleRemaining > 0)) process.exitCode = 2;
}

main().catch((error) => {
  console.error(error.message);
  process.exitCode = 1;
});
