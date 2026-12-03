/**
 * 本陣 git ガード（PreToolUse フック）の判定本体。
 *
 * .claude/hooks/block-honjin-git.ps1 を node へ移植したもの（CMP-261202-0404）。
 * powershell.exe 5.1 の起動だけで高負荷時に 4〜11 秒かかり、フックの timeout（15 秒）を
 * 超えて呼び出しが拒否されていたため、起動の軽い node で同じ判定を行う。
 *
 * 判定の流れ（ps1 と同じ。差分は「仕様変更」の節に列挙する）:
 *   1. コマンド行をクォート認識で ; / && / || に分割し、セグメントごとに判定する。
 *   2. 先頭の wsl(.exe) を剥がし、内側を本体として扱う（wsl 経由の印を付ける）。
 *   3. cd / chdir / sl / Set-Location（-Path / -LiteralPath 可）は実効 cwd の更新として追跡する
 *      （wsl 経由は追跡しない）。相対パスはペイロードの cwd（と以前の cd）を起点に解決する。
 *   4. 変更系 git サブコマンドでなければ関知しない（読み取り専用の形は否定先読みで除外）。
 *   5. .claude/worktrees を含むセグメントと git worktree は許可する。
 *   6. 対象ディレクトリは -C → --git-dir → 実効 cwd（wsl 経由でないときだけ）の順で決める。
 *   7. /mnt/<ドライブ>/... は Windows パスへ読み替える。読み替え後も / 始まりのパス
 *      （WSL ネイティブ側）は本陣ではないとみなす。
 *   8. git rev-parse で git-dir と git-common-dir を比べ、一致すれば本陣 → deny。
 *      判定できなければ許可（fail-open。pre-commit フックが最終防衛線）。
 *
 * 仕様変更（ps1 より保護を強めたもの。いずれも個別の試験を持つ）:
 *   - 実行名 git.exe、引用された実行名（"git" / 'git' / & "git.exe"）を変更系 git として拾う。
 *   - 引用外の単独 | と改行でもセグメントを分ける（先頭の git -C だけを見て後段の
 *     git commit を見逃す形、改行を挟んだ cd が後段まで飲み込む形を塞ぐ）。
 *     Bash（tool_name が Bash）のパイプの末尾以外の段の cd はサブシェル内で閉じるので cwd を変えない
 *     （末尾の段は lastpipe で親シェルに効きうるので、下の PowerShell と同じく両方を候補に残す）。
 *     | / && / || の直後の改行はコマンドの継続として扱い、区切りにしない。
 *     PowerShell の Set-Location はパイプライン内でも場所を変えうるため、旧 cwd と新 cwd の
 *     両方を候補に残し、どれか一つでも本陣なら deny する（緩む側に倒さない）。
 *   - -C / --git-dir の値が引用されていれば空白を含めて取り出す。--git-dir <path>（空白区切り）も拾う。
 *   - -C は大文字だけを拾う（ps1 は大小文字を区別せず git -c key=value を -C と取り違え、
 *     対象が解決できずに素通りしていた）。
 *   - Windows で wsl 経由でないとき、Git Bash 形式の /c/... を C:\... へ読み替える。
 *
 * 現行どおり残す既知の限界: サブシェル ( ... ) 内の cd は追跡しない、Push-Location は追跡しない、
 * コマンド文字列に .claude/worktrees を含めば許可する。
 */
import { spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import path from 'node:path';

/** 実行名 git。git.exe と、閉じ引用符が直後に来る "git" / 'git' / "git.exe" も拾う。 */
const GIT_EXE = String.raw`git(?:\.exe)?["']?`;
/** -C / --git-dir の抽出用（大小文字を区別して -c と取り違えないよう、git 側だけ大小文字を許す）。 */
const GIT_EXE_CS = String.raw`[Gg][Ii][Tt](?:\.[Ee][Xx][Ee])?["']?`;
/** オプション値。引用されていれば空白を含めて1つとみなす。 */
const OPT_VALUE = String.raw`(?:"[^"]*"|'[^']*'|\S+)`;

/**
 * 「読み取り専用フラグが1つ以上あり、かつ他のトークンがすべて無害」なときだけ除外する
 * 否定先読みを組み立てる（ps1 の Read-OnlyForm と同じ。-- 以降の語はパス名としてのみ許す）。
 */
function readOnlyForm(sub, required, safe) {
  const before = '(?:' + safe + '|[^-\\s]\\S*)';
  const after = '(?:' + safe + '|--|[^-\\s]\\S*)';
  return sub + '(?!(?:\\s+' + before + ')*\\s+(?:' + required + ')(?:\\s+' + after + ')*\\s*$)';
}

const SUBCOMMANDS = [
  // 読み取り専用の形を持たないもの（無条件に拒否）
  'checkout', 'switch', 'restore', 'commit', 'reset', 'rebase', 'cherry-pick',
  'pull', 'revert', 'am', 'update-ref',
  // 読み取り専用の形があるもの（それだけを否定先読みで除外。既定は拒否）
  'merge(?!-(?:base|tree)\\b)',
  'stash(?!\\s+(?:list|show)\\b)',
  readOnlyForm('clean', '-[dxXq]*n[dxXq]*|--dry-run', '-[dxXqn]+|--dry-run|--quiet'),
  readOnlyForm('apply', '--check|--stat|--numstat|--summary', '--check|--stat|--numstat|--summary|--verbose|-v'),
  readOnlyForm('rm', '-n|--dry-run', '-n|--dry-run|-r|-q|--cached'),
  readOnlyForm('mv', '-n|--dry-run', '-n|--dry-run|-v'),
  'sparse-checkout(?!\\s+(?:list|check-rules)\\b)',
  // branch は引数を伴う形だけ拒否。削除（-d / -D / --delete とブランチ名だけ）は後片付けのため許す。
  'branch(?=(?:\\s+-\\S+)*\\s+[^-\\s])(?!(?:\\s+(?:-[dD]|--delete))+(?:\\s+[^-\\s|<>&][^\\s|<>&]*)+\\s*(?:$|[|<>&]|\\d>))',
  'branch\\s+(?:--unset-upstream|--edit-description)\\b',
];

/** 変更系 git の判定（ps1 の -match と同じく大小文字を区別しない）。 */
export const MUTATING_RE = new RegExp(
  GIT_EXE + '(\\s+-{1,2}\\S+(\\s+' + OPT_VALUE + ')?)*\\s+(' + SUBCOMMANDS.join('|') + ')\\b',
  'i',
);

const WORKTREE_PATH_RE = /\.claude[\\/]+worktrees/i;
const GIT_WORKTREE_RE = new RegExp(GIT_EXE + '\\s+worktree\\b', 'i');
const DASH_C_RE = new RegExp(GIT_EXE_CS + '\\s+(?:\\S+\\s+)*?-C\\s+(?:"([^"]*)"|\'([^\']*)\'|([^\\s"\']+))');
const GIT_DIR_RE = /--git-dir(?:=|\s+)(?:"([^"]*)"|'([^']*)'|([^\s"']+))/i;
const WSL_RE = /^\s*wsl(\.exe)?\s+(.*)$/i;
const CD_RE = /^\s*(?:cd|chdir|sl|Set-Location)\s+(?:-(?:Path|LiteralPath)\s+)?["']?([^"'&|;]+?)["']?\s*$/i;
const ABSOLUTE_RE = /^([A-Za-z]:[\\/]|[\\/])/;

/**
 * コマンド行をセグメントに分ける。区切りは引用外の ; / && / || / 単独 | / 改行。
 * 戻り値は { text, sep }。sep はそのセグメントを閉じた区切り（末尾は null）。
 * 規則は ps1 の Split-CommandSegments と同じ（' 内は何も解釈しない、" 内は \ エスケープのみ、
 * 引用外の \ は次の1文字を素通し、閉じない引用は残り全体を1セグメントにする）。
 */
export function splitSegments(command) {
  const segments = [];
  let current = '';
  let quote = null;
  let i = 0;
  const push = (sep) => { segments.push({ text: current, sep }); current = ''; };
  while (i < command.length) {
    const ch = command[i];
    if (quote !== null) {
      if (ch === '\\' && quote === '"' && i + 1 < command.length) { current += ch + command[i + 1]; i += 2; continue; }
      if (ch === quote) quote = null;
      current += ch; i += 1; continue;
    }
    if (ch === "'" || ch === '"') { quote = ch; current += ch; i += 1; continue; }
    if (ch === '\\' && i + 1 < command.length && command[i + 1] !== '\n' && command[i + 1] !== '\r') {
      current += ch + command[i + 1]; i += 2; continue;
    }
    if ((ch === '&' || ch === '|') && command[i + 1] === ch) { push(ch + ch); i += 2; continue; }
    if (ch === '|') { push('|'); i += 1; continue; }
    // | / && / || の直後の改行（空白のみを挟む場合を含む）は Bash ではコマンドの継続であり、
    // 区切りではない。ここで改行として区切ると直前のパイプ区切りが上書きされる。
    if ((ch === '\n' || ch === '\r') && current.trim() === '' && segments.length > 0
      && ['|', '&&', '||'].includes(segments[segments.length - 1].sep)) { i += 1; continue; }
    if (ch === ';' || ch === '\n' || ch === '\r') { push(ch === ';' ? ';' : '\n'); i += 1; continue; }
    current += ch; i += 1;
  }
  push(null);
  return segments;
}

/** /mnt/<ドライブ>/... を Windows パスへ読み替える（大小文字・末尾スラッシュ不問）。読み替え不可なら元のまま。 */
export function resolveWindowsPathFromWsl(p) {
  const m = /^\/mnt\/([A-Za-z])(\/(.*))?$/i.exec(p);
  if (!m) return p;
  const drive = m[1].toUpperCase();
  const rest = m[3];
  if (!rest) return drive + ':\\';
  return drive + ':\\' + rest.replace(/\//g, '\\').replace(/\\+$/, '');
}

/** Git Bash 形式の /c/... を C:\... へ読み替える（Windows で wsl 経由でないときだけ使う）。 */
export function resolveWindowsPathFromMsys(p) {
  const m = /^\/([A-Za-z])(?:\/(.*))?$/.exec(p);
  if (!m) return p;
  const drive = m[1].toUpperCase();
  const rest = (m[2] ?? '').replace(/\//g, '\\').replace(/\\+$/, '');
  return drive + ':\\' + rest;
}

function looksWindows(p) { return /^[A-Za-z]:/.test(p) || p.includes('\\'); }

/** ps1 の Join-Path に相当（基点が Windows 形式なら win32、そうでなければ posix で結合する）。 */
export function joinPath(base, target) {
  return looksWindows(base) ? path.win32.join(base, target) : path.posix.join(base, target);
}

const normalizeGitPath = (p) => p.replace(/\//g, '\\').replace(/\\+$/, '').toLowerCase();

/** git rev-parse を1回だけ呼び、[git-dir, common-dir] を返す。失敗時は null。 */
export function defaultRevParse(dir, { cwd } = {}) {
  const result = spawnSync('git', ['-C', dir, 'rev-parse', '--path-format=absolute', '--absolute-git-dir', '--git-common-dir'], {
    cwd: cwd && existsSync(cwd) ? cwd : undefined,
    // 時間上限は付けない。内部で打ち切ると「判定不能＝許可」に倒れて保護が緩むため、
    // 打ち切りはフック登録の timeout（onFailure: "block" で拒否側）に任せる。
    encoding: 'utf8', shell: false, windowsHide: true,
    stdio: ['ignore', 'pipe', 'ignore'],
  });
  if (result.error || result.status !== 0) return null;
  const lines = (result.stdout ?? '').split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
  if (lines.length < 2) return null;
  return [lines[0], lines[1]];
}

/**
 * dir が本陣（git-dir と git-common-dir が一致する非 worktree リポジトリ）か判定する。
 * 判定できなければ false（fail-open）。
 */
export function isHonjinDir(dir, { platform = process.platform, viaWsl = false, baseCwd, revParse = defaultRevParse } = {}) {
  if (!dir || !dir.trim()) return false;
  let resolved = dir;
  if (platform === 'win32') {
    resolved = resolveWindowsPathFromWsl(resolved);
    if (!viaWsl) resolved = resolveWindowsPathFromMsys(resolved);
    // 読み替えてもなお POSIX 絶対パスなら WSL ネイティブ側の別リポジトリとみなす。
    if (resolved.startsWith('/')) return false;
  }
  const dirs = revParse(resolved, { cwd: baseCwd });
  if (!dirs || !dirs[0]) return false;
  return normalizeGitPath(dirs[0]) === normalizeGitPath(dirs[1]);
}

const firstGroup = (m) => (m ? (m[1] ?? m[2] ?? m[3] ?? null) : null);

/**
 * コマンド行を判定する。deny すべきならそのセグメント文字列を、許可なら null を返す。
 * options: { platform, revParse }（試験用の差し替え口）, toolName（ペイロードの tool_name）
 */
export function decide(command, cwd, options = {}) {
  const platform = options.platform ?? process.platform;
  // Bash のパイプラインは各段が別のサブシェルで走るため、末尾以外の段の cd は親シェルにも
  // 他の段にも効かない（末尾の段は lastpipe で親シェルに効きうる）。PowerShell の Set-Location は
  // パイプライン内でも同じランスペースの場所を変えるため、旧・新の両方を候補に残す
  // （どちらか分からないツールも安全側でこちら）。
  const pipeCdIsolated = options.toolName === 'Bash';
  const revParse = options.revParse ?? defaultRevParse;
  const baseCwd = cwd || undefined;
  const segments = splitSegments(command);
  // 実効 cwd の候補。通常は1つ。PowerShell 等でパイプに隣接する cd の後は旧・新の両方を残す。
  let cwdCandidates = cwd ? [cwd] : [];
  let prevSep = null;
  for (const { text: segment, sep } of segments) {
    const pipeAdjacent = prevSep === '|' || sep === '|';
    prevSep = sep;
    if (!segment.trim()) continue;

    let viaWsl = false;
    let inner = segment;
    const wsl = WSL_RE.exec(segment);
    if (wsl) { viaWsl = true; inner = wsl[2]; }

    if (!viaWsl) {
      const cd = CD_RE.exec(inner);
      if (cd) {
        // Bash のパイプの末尾以外の段の cd はそのパイプに閉じる（後続文の cwd を変えない）。
        // 末尾の段は lastpipe（shopt -s lastpipe かつジョブ制御無効）で親シェルに効きうるため、
        // PowerShell と同じく旧・新の両方を候補に残す（安全側）。
        if (pipeCdIsolated && sep === '|') continue;
        const target = cd[1].trim();
        const next = ABSOLUTE_RE.test(target)
          ? [target]
          : (cwdCandidates.length ? cwdCandidates : ['']).map((c) => (c ? joinPath(c, target) : target));
        cwdCandidates = pipeAdjacent ? [...new Set([...cwdCandidates, ...next])] : next;
        continue;
      }
    }

    if (!MUTATING_RE.test(inner)) continue;
    if (WORKTREE_PATH_RE.test(inner)) continue;
    if (GIT_WORKTREE_RE.test(inner)) continue;

    let targets = [];
    const dashC = firstGroup(DASH_C_RE.exec(inner));
    const gitDir = dashC === null ? firstGroup(GIT_DIR_RE.exec(inner)) : null;
    if (dashC !== null) targets = [dashC];
    else if (gitDir !== null) targets = [gitDir];
    else if (!viaWsl) targets = cwdCandidates;
    // wsl 経由かつ明示指定なし → WSL 側の cwd は分からないので判定不能（fail-open）。

    for (const target of targets) {
      if (!target || !target.trim()) continue;
      if (isHonjinDir(target, { platform, viaWsl, baseCwd, revParse })) return segment;
    }
  }
  return null;
}

export const DENY_REASON = [
  '本陣（メイン作業ディレクトリ）での git 変更操作は禁止です。',
  '別セッションとの HEAD 衝突・作業消失を防ぐため、worktree に隔離してから作業してください。',
  '',
  '  git worktree add .claude/worktrees/<名前> -b feature/<説明> origin/main',
  '  cd .claude/worktrees/<名前>    # この中で checkout / commit する',
  '',
  '（CLAUDE.md 大名システム / feedback_branch_isolation）',
].join('\n');

/**
 * 標準入力の生文字列からフックの出力を決める。戻り値は stdout に書く文字列（許可なら空文字）。
 * 空・壊れた JSON・command 無しは ps1 と同じく何も出さずに許可（exit 0）。
 */
export function evaluatePayload(raw, options = {}) {
  if (typeof raw !== 'string') return '';
  const text = raw.charCodeAt(0) === 0xfeff ? raw.slice(1) : raw;
  if (!text.trim()) return '';
  let payload;
  try { payload = JSON.parse(text); } catch { return ''; }
  if (payload === null || typeof payload !== 'object') return '';
  const rawCommand = payload.tool_input?.command;
  const command = rawCommand === undefined || rawCommand === null ? '' : String(rawCommand);
  const cwd = payload.cwd === undefined || payload.cwd === null ? '' : String(payload.cwd);
  if (!command.trim()) return '';
  const toolName = typeof payload.tool_name === 'string' ? payload.tool_name : undefined;
  const denied = decide(command, cwd, { toolName, ...options });
  if (!denied) return '';
  return JSON.stringify({
    hookSpecificOutput: {
      hookEventName: 'PreToolUse',
      permissionDecision: 'deny',
      permissionDecisionReason: DENY_REASON,
    },
  });
}
