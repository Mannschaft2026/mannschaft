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


/** 文書の一節（marker から「で申告にする」まで）。4文書で同じ文であることも確かめる。 */
const RECOVER_DOCS = ['CLAUDE.md', 'docs/task-list.md', 'docs/development/merge_queue_operations.md', 'docs/development/stalled-worktrees.md'];
function docSection(path, marker) {
  const line = read(path).split('\n').find((l) => l.includes(marker));
  assert.ok(line, path + ' に「' + marker + '」が無い');
  const from = line.indexOf(marker);
  const to = line.indexOf('で申告にする', from);
  assert.ok(to > from, path);
  return line.slice(from, to + 'で申告にする'.length);
}
function sharedSection(marker) {
  const text = docSection(RECOVER_DOCS[0], marker);
  for (const path of RECOVER_DOCS.slice(1)) assert.equal(docSection(path, marker), text, path + ' の「' + marker + '」が CLAUDE.md と違う');
  return text;
}
const SPLIT_MARKER = '直接編集してしまったときの直し方';
const splitTableRow6 = (line) => line.split(/(?<!\\)\|/);
const SINGLE_MARKER = '旧単一ファイル配置のブランチの直し方';

/**
 * 一時 git リポジトリで、文書の一節のコマンド（git / test で始まるコードスパン）を順に bash で流し、保存した差分の行を add / update で申告にして commit する。
 * setup(ctx) で分岐点・main・PR の状態を作る。返り値は { head, gate, root }。
 */
async function runRecoverDoc(marker, setup, { expectMergeConflict = false } = {}) {
  const text = sharedSection(marker);
  assert.doesNotMatch(text, /git checkout origin\/main -- docs\/task-list/, 'main の台帳ファイルを checkout しない（.gitattributes だけは main の版に揃える）');
  const commands = [...text.matchAll(/`([^`]+)`/g)].map((m) => m[1]).filter((c) => /^(git|test) /.test(c));
  assert.ok(commands.length >= 4, commands.join('\n'));
  const { mkdtempSync, mkdirSync, writeFileSync, rmSync, readFileSync } = await import('node:fs');
  const { tmpdir } = await import('node:os');
  const { join, dirname } = await import('node:path');
  const { readLedger, gitLedgerReader, fsLedgerReader, ledgerRowMap, splitTableRow } = await import('./task-list-ledger.mjs');
  const { main: cli, LEDGER_COLUMNS, rewriteLinks } = await import('./task-list-ledger-cli.mjs');
  const { evaluateLedgerChanges } = await import('./task-list-pr-gate.mjs');
  const outer = mkdtempSync(join(tmpdir(), 'ledger-recover-doc-'));
  const root = join(outer, 'repo');
  mkdirSync(root, { recursive: true });
  // 文書のコマンド（bash で流す）も含め、利用者の git 設定（core.autocrlf 等）に依らないよう環境変数で固定する
  const env = { ...process.env, GIT_AUTHOR_NAME: 't', GIT_AUTHOR_EMAIL: 't@example.com', GIT_COMMITTER_NAME: 't', GIT_COMMITTER_EMAIL: 't@example.com', GIT_CONFIG_COUNT: '1', GIT_CONFIG_KEY_0: 'core.autocrlf', GIT_CONFIG_VALUE_0: 'false' };
  const git = (...args) => {
    const r = spawnSync('git', args, { cwd: root, encoding: 'utf8', env });
    assert.equal(r.status, 0, 'git ' + args.join(' ') + ': ' + r.stderr);
    return r.stdout;
  };
  const put = (files) => {
    for (const [p, c] of Object.entries(files)) {
      if (c === null) { rmSync(join(root, p), { force: true }); continue; }
      mkdirSync(dirname(join(root, p)), { recursive: true });
      writeFileSync(join(root, p), c);
    }
  };
  const at = (ref) => readLedger(gitLedgerReader(ref, { cwd: root }), { requireRows: false });
  try {
    const subs = await setup({ git, put });
    for (const command of commands) {
      let concrete = command;
      for (const [k, v] of Object.entries(subs ?? {})) concrete = concrete.replaceAll(k, v);
      assert.doesNotMatch(concrete, /<[^>]+>/, '置き換えられない placeholder: ' + concrete);
      const r = spawnSync('bash', ['-c', concrete], { cwd: root, encoding: 'utf8', env });
      if (expectMergeConflict && /^git merge /.test(concrete)) {
        // 索引の同じ規約行を両側で変えたとき、union が効かず三者マージの衝突として止まる（両方の版を黙って残さない）
        assert.notEqual(r.status, 0, '索引の衝突で止まるはず: ' + r.stdout + r.stderr);
        const index = readFileSync(join(root, 'docs/task-list.md'), 'utf8');
        assert.match(index, /^<<<<<<< /m, '衝突として印が付く（union で両方の行が黙って残っていない）: ' + index);
        return { mergeConflict: true, index };
      }
      assert.equal(r.status, 0, '文書のコマンドが失敗: ' + concrete + '\n' + r.stdout + r.stderr);
    }
    assert.ok(!expectMergeConflict, '文書のコマンドに git merge が無い');
    const saved = commands.map((c) => c.match(/> (\S+)$/)?.[1]).find(Boolean);
    assert.ok(saved, '差分の保存先が無い');
    // 文書の最後の手順: 保存した差分の行ごとに三者（分岐点＝差分の - 行・main＝取り込み後の実効行・PR＝差分の + 行）を比べてから申告にする
    const diffLines = readFileSync(join(root, saved), 'utf8').split('\n');
    const idOf = (line) => splitTableRow(line)[1].trim();
    const baseRows = new Map(diffLines.filter((l) => /^-\|\s*CMP-/.test(l)).map((l) => rewriteLinks(l.slice(1))).map((l) => [idOf(l), l]));
    const rows = diffLines.filter((l) => /^\+\|\s*CMP-/.test(l)).map((l) => rewriteLinks(l.slice(1)));
    const effective = spawnSync(process.execPath, [fileURLToPath(new URL('./task-list-ledger.mjs', import.meta.url)), 'effective', '--json'], { cwd: root, encoding: 'utf8' });
    assert.equal(effective.status, 0, effective.stderr);
    const mainRows = new Map(JSON.parse(effective.stdout).rows.map((r) => [r.id, r.line]));
    const io = { root, out: () => {}, err: () => {}, now: () => new Date('2026-12-01T00:00:00Z'), rand: (() => { let n = 100000; return () => String(n++); })() };
    const decisions = {};
    for (const line of rows) {
      const id = idOf(line);
      const base = baseRows.get(id) ?? null;
      const current = mainRows.get(id) ?? null;
      let target;
      if (current === line) { decisions[id] = 'main と同じ結果（申告不要）'; continue; }
      if (current == null) { decisions[id] = '新しい ID（add）'; assert.equal(await cli(['add', line], io), 0); continue; }
      if (base != null && current === base) { decisions[id] = 'main は分岐点のまま（PR の値）'; target = line; }
      else {
        // 三者が異なる: 列ごとに手で統合する（片側だけが変えた列はその値、両側が変えた列は main の値を落とさず PR の値を足す）
        decisions[id] = '三者相違（手で統合）';
        const [b, m, p] = [base ?? current, current, line].map((l) => splitTableRow(l).map((c) => c.trim()));
        target = '|' + m.slice(1, -1).map((mc, i) => {
          const bc = b[i + 1];
          const pc = p[i + 1];
          return ' ' + (pc === bc ? mc : mc === bc ? pc : mc === pc ? mc : mc + '／' + pc) + ' ';
        }).join('|') + '|';
      }
      const sets = LEDGER_COLUMNS.flatMap((name, i) => (i > 0 && splitTableRow(current)[i + 1].trim() !== splitTableRow(target)[i + 1].trim() ? ['--set', name + '=' + splitTableRow(target)[i + 1].trim()] : []));
      assert.equal(await cli(['update', id, ...sets], io), 0, id);
    }
    git('add', '-A');
    git('commit', '-q', '-m', 'recover');
    const head = await at('HEAD');
    const mb = git('merge-base', 'HEAD', 'origin/main').trim();
    const gate = evaluateLedgerChanges({ mergeBase: await at(mb), base: await at('origin/main'), head, pull: { user: { login: 'someone', type: 'User' } } });
    return { head, gate, rows, ledgerRowMap, decisions };
  } finally {
    rmSync(outer, { recursive: true, force: true });
  }
}

const H6 = '| ID | 戦役 | 状態 | 依存 | 完了条件 | 証拠(PR/テスト) | 台帳 |\n|---|---|---|---|---|---|---|';
const row6 = (id, state) => '| ' + id + ' | 戦役 | ' + state + ' | — | 条件 | 証拠 | ledger |';
const T6 = 'CMP-261124-1222';
const A6 = row6(T6, 'P2 実装中');
const M11_6 = '# 2026-11\n\n' + H6 + '\n' + row6('CMP-261101-0000', '完了') + '\n' + A6 + '\n';
const IDX6 = '# 台帳（索引）\n\n前置き。\n';
const SPLIT6 = { 'docs/task-list.md': IDX6, 'docs/task-list/2026-11.md': M11_6, 'docs/task-list/legacy.md': '# legacy\n\n' + H6 + '\n' + row6('CMP-003', 'P5 未着手') + '\n' };
const FOLDED6 = row6('CMP-261128-0900', 'P3 未着手');
// 施行前に分かれたブランチの .gitattributes（台帳に merge=union）と、施行後の main の .gitattributes
const OLD_ATTRS6 = 'docs/task-list.md merge=union\ndocs/task-list/*.md text eol=lf merge=union\n';
const NEW_ATTRS6 = 'docs/task-list/*.md text eol=lf\n';

async function splitScenario({ git, put }, { commitEdit, mainState = null, prState = 'P2 実装中（直接編集）', mainIndex = null, prIndex = IDX6 + '\n規約の追記（この PR の正当な前文編集）。\n' }) {
  const { newFileSkeleton } = await import('./task-list-ledger.mjs');
  put({ ...SPLIT6, '.gitattributes': OLD_ATTRS6 });
  git('init', '-q', '-b', 'work');
  git('add', '-A');
  git('commit', '-q', '-m', 'branch point');
  git('checkout', '-q', '-b', 'mainline');
  put({ 'docs/task-list/2026-11.md': (mainState ? M11_6.replace(A6, row6(T6, mainState)) : M11_6) + FOLDED6 + '\n', '.gitattributes': NEW_ATTRS6, ...(mainIndex ? { 'docs/task-list.md': mainIndex } : {}) });
  git('commit', '-q', '-am', 'main: fold + 施行（union を外す）');
  git('update-ref', 'refs/remotes/origin/main', 'HEAD');
  git('checkout', '-q', 'work');
  put({ 'docs/task-list.md': prIndex });
  git('commit', '-q', '-am', 'index preamble');
  put({ 'docs/task-list/2026-11.md': M11_6.replace(A6, row6(T6, prState)) });
  if (commitEdit) git('commit', '-q', '-am', 'direct edit');
  put({ 'docs/task-list/2026-12.md': newFileSkeleton('docs/task-list/2026-12.md') + row6('CMP-261201-0100', 'P3 未着手') + '\n' });
  return { '<新設した YYYY-MM>': '2026-12', '<既存の YYYY-MM>': '2026-11' };
}

for (const [label, commitEdit] of [['月別の直接編集を commit 済み', true], ['月別の直接編集が未コミットだけ（取り消す commit が無い）', false]]) {
  test('5回目・6回目の検分 P2（新配置・' + label + '）: 直し方の文書のコマンドを実際に流すと止まらず、申告ができ、ゲートが緑で、索引の前文編集と main の畳み込みは残る', async () => {
    const { head, gate, ledgerRowMap } = await runRecoverDoc(SPLIT_MARKER, (ctx) => splitScenario(ctx, { commitEdit }));
    const rows = ledgerRowMap(head);
    assert.equal(rows.get(T6), row6(T6, 'P2 実装中（直接編集）'));
    assert.equal(rows.get('CMP-261201-0100'), row6('CMP-261201-0100', 'P3 未着手'));
    assert.equal(rows.get('CMP-261128-0900'), FOLDED6, 'main 側の畳み込みも残る');
    assert.equal(head.rawFiles[0].content, IDX6 + '\n規約の追記（この PR の正当な前文編集）。\n', '索引の前文編集は残る');
    assert.equal(head.changes.entries.length, 2);
    assert.deepEqual(gate.violations, []);
    assert.deepEqual(gate.monthFilesChanged, []);
  });
}

test('6回目の検分 P2（旧単一ファイル配置のブランチ）: 旧配置用の直し方の文書のコマンドを実際に流すと、docs/task-list.md の差分を保存してから戻し、main を取り込んで申告ができ、ゲートが緑', async () => {
  const OLD = (...rows) => '# 横断課題正本\n\n前置き\n\n## 戦役一覧\n\n' + H6 + '\n' + rows.join('\n') + '\n';
  const { head, gate, ledgerRowMap } = await runRecoverDoc(SINGLE_MARKER, async ({ git, put }) => {
    put({ 'docs/task-list.md': OLD(row6('CMP-261101-0000', '完了'), A6), '.gitattributes': OLD_ATTRS6 });
    git('init', '-q', '-b', 'work');
    git('add', '-A');
    git('commit', '-q', '-m', 'branch point (old layout)');
    // main は新配置へ移行済み（月別ファイル）で、分岐後に同じ月へ別の行も畳み込んでいる
    git('checkout', '-q', '-b', 'mainline');
    put({ ...SPLIT6, 'docs/task-list/2026-11.md': M11_6 + FOLDED6 + '\n', '.gitattributes': NEW_ATTRS6 });
    git('add', '-A');
    git('commit', '-q', '-m', 'main: migrate + fold');
    git('update-ref', 'refs/remotes/origin/main', 'HEAD');
    git('checkout', '-q', 'work');
    // PR（旧配置）: 既存行の更新を commit、行の追加は未コミット
    put({ 'docs/task-list.md': OLD(row6('CMP-261101-0000', '完了'), row6(T6, 'P2 実装中（旧配置で更新）')) });
    git('commit', '-q', '-am', 'old layout edit');
    put({ 'docs/task-list.md': OLD(row6('CMP-261101-0000', '完了'), row6(T6, 'P2 実装中（旧配置で更新）'), row6('CMP-261130-0100', 'P3 未着手')) });
    return {};
  });
  const rows = ledgerRowMap(head);
  assert.equal(head.layout, 'split');
  assert.equal(rows.get(T6), row6(T6, 'P2 実装中（旧配置で更新）'));
  assert.equal(rows.get('CMP-261130-0100'), row6('CMP-261130-0100', 'P3 未着手'));
  assert.equal(rows.get('CMP-261128-0900'), FOLDED6);
  assert.deepEqual(gate.violations, []);
  assert.deepEqual(gate.monthFilesChanged, []);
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


test('7回目の検分 P2: 同じ CMP・同じ列を main と PR が別々に更新していても、直し方の三者比較で手で統合した値の申告になり、main の値が失われない', async () => {
  const text = sharedSection(SPLIT_MARKER);
  assert.match(text, /三者/);
  assert.match(text, /task-list-ledger\.mjs effective/);
  assert.match(text, /main と PR が同じ結果なら申告不要/);
  assert.match(text, /main が分岐点のままなら PR の値で申告/);
  assert.match(text, /手で統合した値で申告/);
  const { head, gate, ledgerRowMap, decisions } = await runRecoverDoc(SPLIT_MARKER, (ctx) => splitScenario(ctx, { commitEdit: true, mainState: 'P2 実装中（main 側の更新）', prState: 'P2 実装中（PR 側の更新）' }));
  assert.equal(decisions[T6], '三者相違（手で統合）');
  const state = splitTableRow6(ledgerRowMap(head).get(T6))[3].trim();
  assert.match(state, /main 側の更新/, 'main の値が失われない');
  assert.match(state, /PR 側の更新/);
  assert.equal(ledgerRowMap(head).get('CMP-261128-0900'), FOLDED6);
  assert.deepEqual(gate.violations, []);
});

test('7回目の検分 P2: main が PR と同じ結果なら申告を作らない（三者比較の「申告不要」）', async () => {
  const { head, gate, decisions } = await runRecoverDoc(SPLIT_MARKER, (ctx) => splitScenario(ctx, { commitEdit: true, mainState: 'P2 実装中（同じ更新）', prState: 'P2 実装中（同じ更新）' }));
  assert.equal(decisions[T6], 'main と同じ結果（申告不要）');
  assert.equal(head.changes.entries.length, 1, '新しい ID の add だけ');
  assert.deepEqual(gate.violations, []);
});


test('9回目の検分 P2-1: 施行前に分かれたブランチ（.gitattributes に台帳の merge=union）で、main と PR が索引の同じ規約行を別内容にしていると、文書の手順どおりなら union が効かず衝突として止まる（矛盾した規約を黙って残さない）', async () => {
  const text = sharedSection(SPLIT_MARKER);
  assert.match(text, /git checkout origin\/main -- \.gitattributes/);
  assert.match(text, /git check-attr merge -- docs\/task-list\.md/);
  assert.ok(text.indexOf('git checkout origin/main -- .gitattributes') < text.indexOf('git merge --no-edit origin/main'), '.gitattributes を揃えてから main を取り込む');
  const single = sharedSection(SINGLE_MARKER);
  assert.ok(single.indexOf('git checkout origin/main -- .gitattributes') >= 0 && single.indexOf('git checkout origin/main -- .gitattributes') < single.indexOf('git merge --no-edit origin/main'));
  const rule = (s) => '# 台帳（索引）\n\n規約: ' + s + '\n';
  const r = await runRecoverDoc(SPLIT_MARKER, async (ctx) => {
    const subs = await splitScenario(ctx, { commitEdit: true, mainIndex: rule('main 側の規約'), prIndex: rule('PR 側の規約') });
    // 分岐点の索引を規約の形にそろえる（splitScenario は IDX6 で作るので、ここで分岐点・main・PR が同じ規約行を持つ形に直す）
    return subs;
  }, { expectMergeConflict: true });
  assert.equal(r.mergeConflict, true);
});

test('9回目の検分 P2-1: rebase・手動解消を案内する文書と bot・CLI の案内は、main を取り込む前に .gitattributes を main の版に揃えるよう書く', async () => {
  for (const path of ['CLAUDE.md', 'docs/task-list.md', 'docs/development/claude-md-details.md', 'docs/development/merge_queue_operations.md', 'docs/development/stalled-worktrees.md']) {
    for (const line of read(path).split('\n').filter((l) => /task-list-ledger\.mjs rebase/.test(l))) {
      assert.match(line, /git checkout origin\/main -- \.gitattributes[^。]*git merge origin\/main[^。]*task-list-ledger\.mjs rebase/, path + ': ' + line.slice(0, 120));
    }
  }
  const autofix = read('scripts/task-list-conflict-autofix.mjs');
  assert.match(autofix, /GITATTRIBUTES_GUIDANCE = '[^']*git checkout origin\/main -- \.gitattributes/);
  assert.match(read('scripts/task-list-ledger-cli.mjs'), /git checkout origin\/main -- \.gitattributes/);
});
