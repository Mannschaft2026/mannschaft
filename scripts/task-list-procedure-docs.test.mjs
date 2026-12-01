import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

// CMP-261124-1222 ④ 段3: 台帳の規約文書から旧手順（月別ファイル・索引へ行を直接書く「末尾に追加」・port-diff で移す）が消え、
// 新手順（node scripts/task-list-ledger.mjs add / update で変更申告を作る）が書かれていることを固定する。

const repoRoot = fileURLToPath(new URL('../', import.meta.url));
const read = (path) => readFileSync(fileURLToPath(new URL('../' + path, import.meta.url)), 'utf8');

/** 台帳の追記手順を書いている規約文書（段3 で改訂した文書）。 */
const PROCEDURE_DOCS = [
  'CLAUDE.md',
  'README.md',
  'docs/task-list.md',
  'docs/development/merge_queue_operations.md',
  'docs/development/completion-evidence.md',
  'docs/development/claude-md-details.md',
  'docs/development/stalled-worktrees.md',
  'docs/development/boundary-coordination.md',
  '.claude/campaigns/_TEMPLATE.md',
  '.claude/commands/アリシゼーション.md',
  '.claude/commands/ボード更新.md',
  '.claude/commands/凱旋.md',
  '.claude/commands/出陣.md',
  '.claude/commands/試練.md',
  '.agents/skills/inventory-update/SKILL.md',
];

/** 旧手順の言い回し（台帳の行を月別ファイル・索引へ直接足す・port-diff で月別ファイルへ移す）。 */
const OLD_PROCEDURE = [
  /末尾に追加し/,
  /表の末尾に(?:追加|追記|起票)/,
  /月の?ファイル(?:の)?末尾/,
  /月別ファイルの末尾/,
  /末尾に追記し/,
  /\*\*表の末尾\*\*に起票/,
  /port-diff\s+<base>/,
  /docs\/task-list\/YYYY-MM\.md`?\s*(?:（[^）]*）)?\s*の末尾/,
  /の末尾に起票/,
];

test('旧手順の検出器は、パスを挟む言い回し（検分 P3 で見つかった実際の文）も拾う', () => {
  const real = '3. **着手時**: レーンの子 CMP が未起票なら採番して台帳の ID の月のファイル `docs/task-list/YYYY-MM.md` の末尾に起票する（無ければ作る。§8.3）。';
  assert.ok(OLD_PROCEDURE.some((p) => p.test(real)), real);
});

test('規約文書（段3 の改訂対象）に台帳の旧手順（末尾に追加・port-diff）が残っていない', () => {
  const hits = [];
  for (const path of PROCEDURE_DOCS) {
    const lines = read(path).split('\n');
    lines.forEach((line, i) => {
      for (const pattern of OLD_PROCEDURE) if (pattern.test(line)) hits.push(path + ':' + (i + 1) + ': ' + line.slice(0, 120));
    });
  }
  assert.deepEqual(hits, []);
});

test('リポジトリの Markdown 全体（台帳の本体を除く）に台帳の旧手順の言い回しが残っていない（git grep）', () => {
  const args = ['grep', '-n', '-E', '末尾に追加し|表の末尾に(追加|追記|起票)|月の?ファイル(の)?末尾|月別ファイルの末尾|port-diff +<base>|docs/task-list/YYYY-MM\\.md`? *の末尾|の末尾に起票', '--', '*.md', ':!docs/task-list/*.md', ':!docs/task-list/changes/*'];
  const r = spawnSync('git', args, { cwd: repoRoot, encoding: 'utf8' });
  assert.ok(r.status === 0 || r.status === 1, 'git grep が失敗した: ' + r.stderr);
  // 台帳と無関係な「末尾に追加し」（機能仕様の文言）は対象外にする
  const ledgerHits = r.stdout.split('\n').filter(Boolean).filter((line) => /台帳|task-list|CMP/.test(line));
  assert.deepEqual(ledgerHits, []);
});

test('主要な規約文書は新手順（task-list-ledger.mjs add / update で申告を作る）を案内する', () => {
  for (const path of ['CLAUDE.md', 'README.md', 'docs/task-list.md', 'docs/development/merge_queue_operations.md', 'docs/development/claude-md-details.md', 'docs/development/stalled-worktrees.md', '.claude/commands/出陣.md', '.claude/commands/試練.md']) {
    const text = read(path);
    assert.match(text, /task-list-ledger\.mjs add/, path + ' に add の案内が無い');
    assert.match(text, /update <CMP-ID>|\bupdate\b/, path + ' に update の案内が無い');
    assert.match(text, /docs\/task-list\/changes\/|申告/, path + ' に申告の説明が無い');
  }
  // 重複・食い違いの扱いは fork・孤児と CLI の rebase（git の rebase ではない）
  for (const path of ['CLAUDE.md', 'docs/task-list.md', 'docs/development/claude-md-details.md']) {
    const text = read(path);
    assert.match(text, /fork/, path);
    assert.match(text, /孤児/, path);
    assert.match(text, /task-list-ledger\.mjs rebase/, path);
  }
  // 検分 P2: rebase は最新 main を取り込んでから（古い作業木の rebase では仮想マージの赤が直らない）
  for (const path of ['CLAUDE.md', 'docs/task-list.md', 'docs/development/claude-md-details.md', 'docs/development/merge_queue_operations.md', 'docs/development/stalled-worktrees.md']) {
    for (const line of read(path).split('\n').filter((l) => /task-list-ledger\.mjs rebase/.test(l))) {
      assert.match(line, /git merge origin\/main[^。]*task-list-ledger\.mjs rebase/, path + ': ' + line.slice(0, 120));
    }
  }
});

test('台帳の月別・legacy ファイルの前置きと雛形（newFileSkeleton）も旧手順（末尾に追加）を案内しない', async () => {
  const { newFileSkeleton } = await import('./task-list-ledger.mjs');
  const { readdirSync } = await import('node:fs');
  const dir = fileURLToPath(new URL('../docs/task-list/', import.meta.url));
  for (const name of readdirSync(dir).filter((n) => n.endsWith('.md'))) {
    const head = readFileSync(dir + name, 'utf8').split('\n').slice(0, 5).join('\n');
    assert.doesNotMatch(head, /末尾に追加/, name);
    assert.match(head, /task-list-ledger\.mjs add \/ update/, name);
  }
  for (const path of ['docs/task-list/2026-12.md', 'docs/task-list/legacy.md']) {
    assert.doesNotMatch(newFileSkeleton(path), /末尾に追加/, path);
    assert.match(newFileSkeleton(path), /task-list-ledger\.mjs add \/ update/, path);
  }
});

test('docs/task-list.md の前文は更新タイミング・ID 採番・置き場所・畳み込みを申告前提で書く', () => {
  const text = read('docs/task-list.md');
  for (const heading of ['### 更新タイミング', '### ID の採番（日時形式）', '### 台帳の置き場（月別ファイル）']) assert.ok(text.includes(heading), heading);
  assert.match(text, /畳み込み/);
  assert.match(text, /直接編集は禁止/);
  assert.match(text, /mannschaft-ledger-bot\[bot\]/);
});


test('再検分 P3-3: 手動復旧手順は「差分を保存→申告 CLI で申告化→main にある月別ファイルだけ戻す→PR で新設した月別ファイルは削除」で、docs/task-list/ 全体を戻さない', () => {
  for (const path of ['CLAUDE.md', 'docs/development/merge_queue_operations.md', 'docs/development/stalled-worktrees.md']) {
    const text = read(path);
    assert.doesNotMatch(text, /git checkout origin\/main -- [^`]*docs\/task-list\/(?:\s|`)/, path + ': docs/task-list/ 全体を戻すと手元の申告も消える');
    assert.match(text, /git diff \$\(git merge-base HEAD origin\/main\)/, path + ': 先に分岐点からの差分を保存する');
    assert.match(text, /git rm/, path + ': PR で新設した月別ファイルは削除する');
    assert.match(text, /分岐点にある月別ファイルだけ/, path);
  }
});

test('再検分 P3-3: 索引は前文（規約）の編集は可・CMP 行は置けない、と実装どおりに案内する（「索引の直接編集は禁止」と書かない）', () => {
  for (const path of ['CLAUDE.md', 'docs/task-list.md', 'README.md']) {
    const text = read(path);
    assert.doesNotMatch(text, /月別ファイル・索引の直接編集は禁止/, path);
  }
  for (const path of ['CLAUDE.md', 'docs/task-list.md']) assert.match(read(path), /前文[^。]*編集(?:して)?(?:よい|可)/, path);
});


/** 直し方の文（「直接編集してしまったときの直し方」から「で申告にする」まで）。 */
function recoverText(path) {
  const line = read(path).split('\n').find((l) => l.includes('直接編集してしまったときの直し方'));
  assert.ok(line, path + ' に直し方が無い');
  const from = line.indexOf('直接編集してしまったときの直し方');
  const to = line.indexOf('で申告にする', from);
  assert.ok(to > from, path);
  return line.slice(from, to + 'で申告にする'.length);
}

test('5回目の検分 P2: 直し方は4文書で同じ文で、文書のコマンドを一時 git リポジトリで実際に流すと（未コミットの新しい月別ファイル・索引の前文編集あり、分岐後に main が同じ月へ畳み込み）申告ができ、ゲートが緑で、索引の前文編集は残る', async () => {
  const docs = ['CLAUDE.md', 'docs/task-list.md', 'docs/development/merge_queue_operations.md', 'docs/development/stalled-worktrees.md'];
  const text = recoverText(docs[0]);
  for (const path of docs.slice(1)) assert.equal(recoverText(path), text, path + ' の直し方が CLAUDE.md と違う');
  assert.doesNotMatch(text, /git checkout origin\/main --/, 'main の月別ファイルを checkout しない');
  // 文書のコマンド（git / test で始まるコードスパン）を順に取り出す。<新設した YYYY-MM>・<既存の YYYY-MM> は試験の月に置き換える
  const commands = [...text.matchAll(/`([^`]+)`/g)].map((m) => m[1]).filter((c) => /^(git|test) /.test(c));
  assert.ok(commands.length >= 5, commands.join('\n'));
  const { mkdtempSync, mkdirSync, writeFileSync, rmSync } = await import('node:fs');
  const { tmpdir } = await import('node:os');
  const { join, dirname } = await import('node:path');
  const { readLedger, gitLedgerReader, fsLedgerReader, ledgerRowMap, newFileSkeleton, splitTableRow } = await import('./task-list-ledger.mjs');
  const { main: cli, LEDGER_COLUMNS } = await import('./task-list-ledger-cli.mjs');
  const { evaluateLedgerChanges } = await import('./task-list-pr-gate.mjs');
  const H = '| ID | 戦役 | 状態 | 依存 | 完了条件 | 証拠(PR/テスト) | 台帳 |\n|---|---|---|---|---|---|---|';
  const row = (id, state) => '| ' + id + ' | 戦役 | ' + state + ' | — | 条件 | 証拠 | ledger |';
  const T = 'CMP-261124-1222';
  const A = row(T, 'P2 実装中');
  const M11 = '# 2026-11\n\n' + H + '\n' + row('CMP-261101-0000', '完了') + '\n' + A + '\n';
  const IDX = '# 台帳（索引）\n\n前置き。\n';
  const outer = mkdtempSync(join(tmpdir(), 'ledger-recover-doc-'));
  const root = join(outer, 'repo');
  const files = { 'docs/task-list.md': IDX, 'docs/task-list/2026-11.md': M11, 'docs/task-list/legacy.md': '# legacy\n\n' + H + '\n' + row('CMP-003', 'P5 未着手') + '\n' };
  for (const [p, c] of Object.entries(files)) { mkdirSync(dirname(join(root, p)), { recursive: true }); writeFileSync(join(root, p), c); }
  // 文書のコマンド（bash で流す）も含め、利用者の git 設定（core.autocrlf 等）に依らないよう環境変数で固定する
  const env = { ...process.env, GIT_AUTHOR_NAME: 't', GIT_AUTHOR_EMAIL: 't@example.com', GIT_COMMITTER_NAME: 't', GIT_COMMITTER_EMAIL: 't@example.com', GIT_CONFIG_COUNT: '1', GIT_CONFIG_KEY_0: 'core.autocrlf', GIT_CONFIG_VALUE_0: 'false' };
  const git = (...args) => {
    const r = spawnSync('git', ['-c', 'core.autocrlf=false', ...args], { cwd: root, encoding: 'utf8', env });
    assert.equal(r.status, 0, 'git ' + args.join(' ') + ': ' + r.stderr);
    return r.stdout;
  };
  const at = (ref) => readLedger(gitLedgerReader(ref, { cwd: root }), { requireRows: false });
  try {
    git('init', '-q', '-b', 'work');
    git('add', '-A');
    git('commit', '-q', '-m', 'branch point');
    // main が分岐後に同じ月へ別の行を畳み込む
    const folded = row('CMP-261128-0900', 'P3 未着手');
    git('checkout', '-q', '-b', 'mainline');
    writeFileSync(join(root, 'docs/task-list/2026-11.md'), M11 + folded + '\n');
    git('commit', '-q', '-am', 'main: fold');
    git('update-ref', 'refs/remotes/origin/main', 'HEAD');
    git('checkout', '-q', 'work');
    // PR: 索引の前文編集（正当）と、既存行の直接編集を commit。新しい月のファイルは未コミット（未追跡）
    const preamble = IDX + '\n規約の追記（この PR の正当な前文編集）。\n';
    const updated = row(T, 'P2 実装中（直接編集）');
    const added = row('CMP-261201-0100', 'P3 未着手');
    writeFileSync(join(root, 'docs/task-list.md'), preamble);
    writeFileSync(join(root, 'docs/task-list/2026-11.md'), M11.replace(A, updated));
    git('commit', '-q', '-am', 'direct edit');
    writeFileSync(join(root, 'docs/task-list/2026-12.md'), newFileSkeleton('docs/task-list/2026-12.md') + added + '\n');
    // 文書のコマンドを順に流す
    for (const command of commands) {
      const concrete = command.replaceAll('<新設した YYYY-MM>', '2026-12').replaceAll('<既存の YYYY-MM>', '2026-11');
      assert.doesNotMatch(concrete, /<[^>]+>/, '置き換えられない placeholder: ' + concrete);
      const r = spawnSync('bash', ['-c', concrete], { cwd: root, encoding: 'utf8', env });
      assert.equal(r.status, 0, '文書のコマンドが失敗: ' + concrete + '\n' + r.stdout + r.stderr);
    }
    // 保存した差分の行を申告にする（文書の最後の手順。既存 ID は変わった列だけ update --set、新しい ID は add）
    const saved = commands.map((c) => c.match(/> (\S+)$/)?.[1]).find(Boolean);
    assert.ok(saved, '差分の保存先が無い');
    const { readFileSync } = await import('node:fs');
    const rows = readFileSync(join(root, saved), 'utf8').split('\n').filter((l) => /^\+\|\s*CMP-/.test(l)).map((l) => l.slice(1));
    assert.equal(rows.length, 2);
    const io = { root, out: () => {}, err: () => {}, now: () => new Date('2026-12-01T00:00:00Z'), rand: (() => { let n = 100000; return () => String(n++); })() };
    for (const line of rows) {
      const cells = splitTableRow(line);
      const id = cells[1].trim();
      const current = ledgerRowMap(await readLedger(fsLedgerReader(root))).get(id);
      const argv = current == null ? ['add', line]
        : ['update', id, ...LEDGER_COLUMNS.flatMap((name, i) => (i > 0 && splitTableRow(current)[i + 1].trim() !== cells[i + 1].trim() ? ['--set', name + '=' + cells[i + 1].trim()] : []))];
      assert.equal(await cli(argv, io), 0, argv.join(' '));
    }
    git('add', '-A');
    git('commit', '-q', '-m', 'recover');
    const head = await at('HEAD');
    assert.equal(ledgerRowMap(head).get(T), updated);
    assert.equal(ledgerRowMap(head).get('CMP-261201-0100'), added);
    assert.equal(ledgerRowMap(head).get('CMP-261128-0900'), folded, 'main 側の畳み込みも残る');
    assert.equal(head.rawFiles[0].content, preamble, '索引の前文編集は残る');
    const mb = git('merge-base', 'HEAD', 'origin/main').trim();
    const gate = evaluateLedgerChanges({ mergeBase: await at(mb), base: await at('origin/main'), head, pull: { user: { login: 'someone', type: 'User' } } });
    assert.deepEqual(gate.violations, []);
    assert.deepEqual(gate.monthFilesChanged, []);
  } finally {
    rmSync(outer, { recursive: true, force: true });
  }
});


test('5回目の検分 P3: 施行の切替後の確認は、段3 自身の月別・legacy の前文変更を想定内とし、行の内容・申告・連鎖の違反が無いことを見る手順。merge_group の通る編集は索引の前文に限る', () => {
  const mq = read('docs/development/merge_queue_operations.md');
  const at = mq.indexOf('**施行の切替時**');
  assert.ok(at >= 0);
  const text = mq.slice(at, mq.indexOf('\n', at));
  assert.match(text, /想定内/);
  assert.match(text, /task-list-structure-check\.mjs docs\/task-list\.md --base/);
  assert.match(text, /実効台帳が変わる ID/);
  assert.match(text, /fork・孤児/);
  const yml = read('.github/workflows/task-list-pr-gate-merge-group.yml');
  assert.match(yml, /索引 docs\/task-list\.md の前文の編集だけ/);
  assert.doesNotMatch(yml, /行の並べ替え・前文の編集だけ/);
});
