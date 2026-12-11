#!/usr/bin/env python3
"""範囲内ページから閉鎖先（範囲外ルート）への直書きリンクを列挙する静的番人（戦役 CMP-261201-2347、陣 A4-2 / AC-6）。

起点は範囲内ページ（scope-in-routes.txt の各パターンに当たる frontend/app/pages/**）と layouts・app.vue・error.vue。
そこからタグ名（Nuxt の自動 import。pathPrefix:false なのでタグ名＝ファイル名）と静的 import で到達する .vue を辿り
（extract_screen_api_deps.walk_components を共用）、到達した .vue の中の遷移先リテラルのうち、閉鎖表
（frontend/app/constants/extendedScopeRoutes.generated.ts。featureGates.ts の prefixCovers と同じセグメント単位の
前置き・大文字小文字を区別しない照合）に当たるものを違反として列挙する。

拾う書き方:
- テンプレート: `to="/x"` / `href="/x"`、`:to` / `:href` の式の中の文字列、イベント・その他の束縛式の中の
  `navigateTo(` / `router.push(` / `router.replace(` の引数と `to:` / `path:` / `absolutePath:` / `href:` の値
- スクリプト: `navigateTo(` / `router.push(` / `router.replace(` の引数、オブジェクトの `to:` / `path:` /
  `absolutePath:` / `href:` の値、`location.href =`
- `${base}/x` 形式のテンプレート文字列は、先頭の変数を同じファイルの束縛（`const base = '/teams/..'` /
  `computed(() => `/teams/${..}`)`）で展開してから照合する。展開できない先頭変数のものは数えない（件数だけ出す）。
- 三項演算子（`flag ? '/a' : '/b'`）はどちらの枝も拾う。動的セグメント（`${id}`）は閉鎖表の `*` にだけ当たる。

違反にしないもの（共通部品を通している。陣 A4-2 T1 の部品。まだ main に無くても名前で認識する）:
- `<GuardedLink>` の属性
- `isRouteAvailable(` / `filterAvailable(` の引数の中（入れ子も含む）。同じ要素の `v-if` / `v-show` が
  `isRouteAvailable(` を呼ぶ要素の属性
- `filterAvailable(NAME` に渡される、または `NAME.filter(.. isRouteAvailable ..)` で絞られる配列 NAME の要素
- サイドバー定義（`<BaseSidebar>` に項目を渡すファイル）の `path:` / `absolutePath:`。BaseSidebar.isItemVisible が
  T1 で isRouteAvailable に一本化される「出口」なので、個々の項目は違反にしない。
- 陣 A3-3 のウィジェット部品表（utils/extendedScopeWidgets.ts）に載る部品（BE のウィジェット一覧で閉鎖中は描画しない）。
  範囲内ページから静的に参照されても辿らない。

判定は近似で、誤検出は凍結台帳（scope-in-closed-links.tsv）に理由つきで載せて吸収する。台帳は目標 0 行。

使い方（リポジトリルートで）:
    python3 docs/features/early_release/scripts/scope_in_closed_links.py           # 違反一覧（ファイル:行: リテラル）
    python3 docs/features/early_release/scripts/scope_in_closed_links.py --check   # 凍結台帳と完全一致しなければ非 0
    python3 docs/features/early_release/scripts/scope_in_closed_links.py --write   # 台帳を再生成（既存行の理由は保つ）

標準ライブラリのみ。出力は UTF-8・LF。
"""
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import extract_screen_api_deps as deps  # noqa: E402
import page_inventory as pi  # noqa: E402

ROOT = deps.ROOT
LEDGER = os.path.join(ROOT, "docs/features/early_release/scope-in-closed-links.tsv")
REGEN = "python3 docs/features/early_release/scripts/scope_in_closed_links.py --write"

FE_REL = "frontend/app"
SCOPE_IN_REL = "docs/features/early_release/scope-in-routes.txt"
CLOSED_TS_REL = "frontend/app/constants/extendedScopeRoutes.generated.ts"
WIDGETS_REL = "frontend/app/utils/extendedScopeWidgets.ts"

GUARDED_TAGS = {"GuardedLink", "guarded-link", "LazyGuardedLink"}
GUARD_CALLS = {"isRouteAvailable", "filterAvailable"}
SIDEBAR_EXIT_TAG = "BaseSidebar"
LINK_KEYS = {"to", "path", "absolutePath", "href"}
SIDEBAR_KEYS = {"path", "absolutePath"}
LINK_ATTRS = {"to", "href", "back-to", "backTo", "link-to", "linkTo"}
NAV_CALL_RE = re.compile(r"(?:\bnavigateTo|(?:\$?router|useRouter\(\s*\))\s*\.\s*(?:push|replace))\s*$")
ASSIGN_RE = re.compile(r"\b(location(?:\.href)?|to|href)\s*=\s*$")
KEY_RE = re.compile(r"""^\s*(?:\.\.\.\s*)?['"]?([A-Za-z_$][\w$]*)['"]?\s*:(?!:)""")
IDENT_BEFORE_RE = re.compile(r"([A-Za-z_$][\w$.]*)\s*(?:<[^<>()]*>)?\s*$")
DECL_RE = re.compile(r"\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*(?::[^=]{0,120})?=")
BASE_DECL_RE = re.compile(r"\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*(?::[^=]{0,80})?=\s*"
                          r"(?:computed\(\s*\(\)\s*=>\s*)?$")
BLOCK_RE = re.compile(r"<(script|style)\b[^>]*>(.*?)</\1\s*>", re.S | re.I)
COMMENT_RE = re.compile(r"<!--.*?-->", re.S)
TAG_OPEN_RE = re.compile(r"<([A-Za-z][\w.:-]*)((?:\s+[^\s\"'=<>/]+(?:\s*=\s*(?:\"[^\"]*\"|'[^']*'|[^\s\"'=<>`]+))?)*)\s*/?>",
                         re.S)
ATTR_RE = re.compile(r"([^\s\"'=<>/]+)(?:\s*=\s*(?:\"([^\"]*)\"|'([^']*)'))?", re.S)
DYN = "\x00"


# ---------------------------------------------------------------------------------------------
# 閉鎖表と照合（featureGates.ts の prefixCovers と同じ規則）
# ---------------------------------------------------------------------------------------------

def parse_closed_routes(text):
    return pi.parse_closed_routes_ts(text)


def target_segments(path):
    """照合用のセグメント列。クエリ・ハッシュを落とし、`${..}` を含むセグメントは動的（DYN）にする。"""
    cut = len(path)
    depth = 0
    for i, ch in enumerate(path):
        if ch == "\x00":
            depth += 1
        elif ch == "\x01":
            depth -= 1
        elif depth == 0 and ch in "?#":
            cut = i
            break
    segs = []
    for s in path[:cut].split("/"):
        if not s:
            continue
        segs.append(DYN if "\x00" in s else s.lower())
    return segs


def match_closed(path, closed):
    """path を覆う閉鎖表のパターン（無ければ None）。`*` は 1 セグメント（動的でも具体値でも当たる）。"""
    target = target_segments(path)
    best = None
    for pat in closed:
        pre = [s for s in pat.lower().split("/") if s]
        if len(target) < len(pre):
            continue
        if all(p == "*" or p == t for p, t in zip(pre, target)):
            if best is None or len(pre) > len([s for s in best.split("/") if s]):
                best = pat
    return best


# ---------------------------------------------------------------------------------------------
# 到達するファイル
# ---------------------------------------------------------------------------------------------

class SrcFile:
    """FE の 1 ファイル（.vue / .ts）。到達判定に要る tags / imports / idents / exports と、テンプレート・スクリプトの本文。"""

    def __init__(self, path):
        self.path = path
        with open(path, encoding="utf-8") as f:
            self.text = f.read()
        self.is_vue = path.endswith(".vue")
        self.imports = [m.group(1) for m in deps.IMPORT_RE.finditer(self.text)]
        if not self.is_vue:
            masked, _ = deps.lex(self.text)
            self.tags = set()
            self.idents = set(deps.IDENT_RE.findall(masked))
            self.exports = set()
            for rx in deps.EXPORT_RES:
                self.exports.update(rx.findall(masked))
            self.scripts = [(0, self.text)]
            self.template = ""
            return
        self.tags = set(deps.TAG_RE.findall(self.text))
        # .vue はテンプレートの属性値にも識別子が出るので素の本文から拾う（extract_screen_api_deps.Src と同じ）
        self.idents = set(deps.IDENT_RE.findall(self.text))
        self.exports = set()
        # テンプレート（script・style・コメントを同じ長さの空白で伏せる。行番号を保つ）と、script ブロックの位置
        tpl = list(self.text)
        self.scripts = []
        for m in list(BLOCK_RE.finditer(self.text)) + list(COMMENT_RE.finditer(self.text)):
            if m.re is BLOCK_RE and m.group(1).lower() == "script":
                self.scripts.append((m.start(2), m.group(2)))
            for k in range(m.start(), m.end()):
                if tpl[k] != "\n":
                    tpl[k] = " "
        self.template = "".join(tpl)


# 走査しない .ts（型・ロケール・自動生成の閉鎖表そのもの・閉鎖表の判定関数）
SKIP_TS_DIRS = ("/types/", "/locales/")
SKIP_TS_FILES = {"constants/extendedScopeRoutes.generated.ts", "constants/featureGates.ts"}
# Nuxt の自動 import（名前で使える .ts）
AUTO_IMPORT_DIRS = ("/composables/", "/utils/", "/stores/")


def load_files(fe):
    files = {}
    for dp, _, fs in os.walk(fe):
        d = dp.replace(os.sep, "/") + "/"
        for f in fs:
            p = os.path.normpath(os.path.join(dp, f))
            rel = os.path.relpath(p, fe).replace(os.sep, "/")
            if f.endswith(".vue"):
                files[p] = SrcFile(p)
            elif (f.endswith(".ts") and ".spec." not in f and not f.endswith(".d.ts")
                  and not any(x in d for x in SKIP_TS_DIRS) and rel not in SKIP_TS_FILES):
                files[p] = SrcFile(p)
    return files


def entry_files(fe, scope_in_text):
    pages = os.path.join(fe, "pages")
    pats, _ = pi.parse_routes(scope_in_text)
    pats = set(pats)
    entries = [os.path.normpath(os.path.join(pages, rel)) for rel in pi.list_pages(pages) if pi.route_pattern(rel) in pats]
    for rel in ("app.vue", "error.vue"):
        p = os.path.join(fe, rel)
        if os.path.isfile(p):
            entries.append(os.path.normpath(p))
    layouts = os.path.join(fe, "layouts")
    if os.path.isdir(layouts):
        entries += [os.path.normpath(os.path.join(layouts, f)) for f in sorted(os.listdir(layouts)) if f.endswith(".vue")]
    return entries


def widget_files(fe, widgets_text):
    """A3-3 の部品表に載る部品（遅延読み込みの import 先）の絶対パス。"""
    return {os.path.normpath(os.path.join(fe, m.group(1)))
            for m in re.finditer(r"""import\(\s*['"]~/([^'"]+\.vue)['"]\s*\)""", widgets_text)}


def reached_files(fe, files, entries, skip):
    """起点から到達するファイル。.vue はタグ名・静的 import で辿り（extract_screen_api_deps.walk_components を共用）、
    .ts は静的 import と、自動 import（composables / utils / stores の export 名が到達ファイルに出る）で辿る。
    .ts は関数単位に絞らずファイル単位で数える（導線の定義は配列・オブジェクトで、関数に閉じないため）。"""
    comp_by_name = deps.component_index(sorted(files))
    vue_files = {p: f for p, f in files.items() if f.is_vue}

    def resolve(spec, src):
        return deps._resolve_import(spec, src, fe=fe)

    vue_seen, ts_seen, names = set(), set(), set()
    for e in entries:
        v, n, t = deps.walk_components(e, vue_files.get, comp_by_name, resolve, skip=lambda p: p in skip)
        vue_seen |= v
        names |= n
        ts_seen |= {x for x in t if x in files}
    export_index = {}
    for p, f in files.items():
        if not f.is_vue and any(x in p.replace(os.sep, "/") for x in AUTO_IMPORT_DIRS):
            for e in f.exports:
                export_index.setdefault(e, set()).add(p)
    changed = True
    while changed:
        changed = False
        for p in list(ts_seen):
            names |= files[p].idents
            for spec in files[p].imports:
                r = resolve(spec, p)
                if r and r in files and not files[r].is_vue and r not in ts_seen:
                    ts_seen.add(r)
                    changed = True
        for name in list(names):
            for p in export_index.get(name, ()):
                if p not in ts_seen:
                    ts_seen.add(p)
                    changed = True
    return (vue_seen | ts_seen) - skip


# ---------------------------------------------------------------------------------------------
# リテラルの抽出
# ---------------------------------------------------------------------------------------------

CLOSE_OF = {"(": ")", "[": "]", "{": "}"}
OPEN_OF = {v: k for k, v in CLOSE_OF.items()}


def match_close(masked, i):
    """masked[i] の開き括弧に対応する閉じ括弧の位置。"""
    depth = 0
    for k in range(i, len(masked)):
        ch = masked[k]
        if ch in CLOSE_OF:
            depth += 1
        elif ch in OPEN_OF:
            depth -= 1
            if depth == 0:
                return k
    return len(masked) - 1


def enclosing(masked, pos):
    """pos を囲む開き括弧の位置（内側から外側へ）。"""
    out = []
    depth = 0
    for k in range(pos - 1, -1, -1):
        ch = masked[k]
        if ch in OPEN_OF:
            depth += 1
        elif ch in CLOSE_OF:
            if depth == 0:
                out.append(k)
            else:
                depth -= 1
    return out


def slot_start(masked, pos):
    """pos を含む式の「枠」の始まり（同じ深さの , ; か、外側の開き括弧の直後）と、その開き括弧の位置（無ければ -1）。"""
    depth = 0
    for k in range(pos - 1, -1, -1):
        ch = masked[k]
        if ch in OPEN_OF:
            depth += 1
        elif ch in CLOSE_OF:
            if depth == 0:
                return k + 1, k
            depth -= 1
        elif depth == 0 and ch in ",;":
            return k + 1, -1
    return 0, -1


def call_name(masked, paren):
    m = IDENT_BEFORE_RE.search(masked[max(0, paren - 120):paren])
    return m.group(1) if m else None


def link_kind(masked, pos):
    """リテラル（masked 上の開始位置 pos）が遷移先の位置にあれば種別（navigate / to: 等）。無ければ None。"""
    start, opener = slot_start(masked, pos)
    head = masked[start:pos]
    m = KEY_RE.match(head)
    if m and m.group(1) in LINK_KEYS:
        return m.group(1) + ":"
    m = ASSIGN_RE.search(head)
    if m:
        return m.group(1) + " ="
    # 呼び出しの引数そのもの（navigateTo('/x')）か、三項演算子の枝（navigateTo(flag ? '/a' : '/b')）
    if opener >= 0 and masked[opener] == "(" and (not head.strip() or re.fullmatch(r"[^,;]*\?[^,;]*", head, re.S)):
        if NAV_CALL_RE.search(masked[max(0, opener - 120):opener]):
            return "navigate"
    return None


def guarded_by_call(masked, pos, decl_guarded):
    """isRouteAvailable( / filterAvailable( の中か、それで絞られる配列・その要素か。"""
    for k in enclosing(masked, pos):
        if masked[k] == "(" and (call_name(masked, k) or "").split(".")[-1] in GUARD_CALLS:
            return True
        # [ ... ].filter((x) => isRouteAvailable(x.to))
        end = match_close(masked, k)
        if re.match(r"\s*(?:\)\s*)?\.\s*filter\s*\([^;]{0,240}?\bisRouteAvailable\s*\(", masked[end + 1:end + 300], re.S):
            return True
    for name, s, e in decl_guarded:
        if s <= pos <= e:
            return True
    return False


NEXT_CHAR_RE = re.compile(r"\s*(\S)")


def decl_ranges(masked):
    """宣言（const / let / var NAME =）の (NAME, 初期化子の始まり, 終わり)。終わりは同じ深さの ; か、
    続きの行（. ? : 等で始まる行）でない改行。"""
    out = []
    for m in DECL_RE.finditer(masked):
        k = m.end()
        depth = 0
        while k < len(masked):
            ch = masked[k]
            if ch in CLOSE_OF:
                depth += 1
            elif ch in OPEN_OF:
                depth -= 1
                if depth < 0:
                    break
            elif depth == 0 and ch == ";":
                break
            elif depth == 0 and ch == "\n" and masked[m.end():k].strip():
                nx = NEXT_CHAR_RE.match(masked, k + 1)
                if not nx or nx.group(1) not in ".?:+-|&":
                    break
            k += 1
        out.append((m.group(1), m.end(), k))
    return out


def guarded_declarations(masked, ranges=None):
    """filterAvailable(NAME / NAME.filter(..isRouteAvailable..) で絞られる宣言 NAME の初期化子の範囲。"""
    out = []
    for name, st, en in (decl_ranges(masked) if ranges is None else ranges):
        n = re.escape(name)
        if (re.search(r"\bfilterAvailable\s*\(\s*(?:unref\s*\(\s*|toValue\s*\(\s*)?%s\b" % n, masked)
                or re.search(r"\b%s(?:\.value)?\s*\.\s*filter\s*\([^;]{0,240}?\bisRouteAvailable\s*\(" % n, masked, re.S)):
            out.append((name, st, en))
    return out


VALUE_TAIL_RE = re.compile(r"(?:=>|(?<![=!<>])=|\breturn|\?)\s*$")


def value_bindings(masked, lits, ranges):
    """宣言 NAME の値になるパス文字列（const x = '/a'、computed(() => `/a`)、computed 本体の return、三項の枝）。
    (NAME, 位置, 値) の一覧。NAME が導線に渡されていれば、このリテラルを違反として数える。"""
    out = []
    for (s, _e, v) in lits:
        if not (v.startswith("/") or v.startswith("\x00")):
            continue
        inside = [r for r in ranges if r[1] <= s <= r[2]]
        if not inside:
            continue
        name = max(inside, key=lambda r: r[1])[0]
        tail = masked[max(0, s - 200):s]
        start, _ = slot_start(masked, s)
        head = masked[start:s]
        if VALUE_TAIL_RE.search(tail) or (tail.rstrip().endswith(":") and "?" in head and not KEY_RE.match(head)):
            out.append((name, s, v))
    return out


def link_usage(masked, name, decl_guarded=()):
    """masked の中で NAME（NAME.value）が遷移先の位置に渡されていれば、その種別。"""
    for m in re.finditer(r"(?<![\w$.])%s\b" % re.escape(name), masked):
        if re.search(r"\b(?:const|let|var|function)\s+$", masked[max(0, m.start() - 12):m.start()]):
            continue
        kind = link_kind(masked, m.start())
        if kind and not guarded_by_call(masked, m.start(), decl_guarded):
            return kind
    return None


def script_bases(masked, lits):
    """ファイル内で名前に束縛されたパス文字列（const base = '/teams/..' / computed(() => `/teams/${..}`)）。"""
    bases = {}
    for (s, _e, v) in lits:
        if not v.startswith("/") and not v.startswith("\x00"):
            continue
        m = BASE_DECL_RE.search(masked[max(0, s - 160):s])
        if m:
            bases.setdefault(m.group(1), set()).add(v)
    return bases


def expand(v, bases, depth=0):
    """先頭の ${X} / ${X.value} を束縛で展開する。展開できなければ None。"""
    if v.startswith("/"):
        return [v]
    m = re.match(r"\x00\s*([A-Za-z_$][\w$]*)(?:\.value)?\s*\x01", v)
    if not m or depth > 3 or m.group(1) not in bases:
        return None
    out = []
    for b in sorted(bases[m.group(1)]):
        e = expand(b, bases, depth + 1)
        if e:
            out += [x + v[m.end():] for x in e]
    return out or None


def display(v):
    return re.sub(r"\x00([^\x01]*)\x01", lambda m: "${" + m.group(1) + "}", v)


def line_of(text, pos):
    return text.count("\n", 0, pos) + 1


def candidates_in_code(code, offset):
    """JS 式・スクリプトの本文 code から、遷移先の位置にあるリテラル [(位置, 値, 種別)] と、値の束縛
    [(NAME, 位置, 値)] を返す（位置は offset を足したもの）。共通部品でガード済みのものは除く。"""
    masked, lits = deps.lex(code)
    ranges = decl_ranges(masked)
    decl_guarded = guarded_declarations(masked, ranges)
    out = []
    for (s, _e, v) in lits:
        kind = link_kind(masked, s)
        if kind is None:
            continue
        if guarded_by_call(masked, s, decl_guarded):
            continue
        out.append((offset + s, v, kind))
    binds = [(n, offset + s, v) for n, s, v in value_bindings(masked, lits, ranges)
             if not guarded_by_call(masked, s, decl_guarded)]
    return out, binds, masked, lits, decl_guarded


def scan_file(vf, closed, unresolved):
    """1 つのファイルの違反（行, リテラル表示, 照合したパターン, 種別）。"""
    text = vf.text
    found = []
    is_sidebar_def = re.search(r"<%s\b" % SIDEBAR_EXIT_TAG, vf.template) is not None
    # スクリプト（束縛はテンプレートの展開にも使う）
    bases = {}
    script_cands = []
    binds = []
    script_masks = []
    for (off, body) in vf.scripts:
        cands, bs, masked, lits, decl_guarded = candidates_in_code(body, off)
        for name, vs in script_bases(masked, lits).items():
            bases.setdefault(name, set()).update(vs)
        script_cands += cands
        binds += bs
        script_masks.append((masked, decl_guarded))
    bound_names = {n for n, _, _ in binds}
    used = {}  # NAME -> 導線の種別（スクリプト・テンプレートのどこかで遷移先に渡されている）
    for name in bound_names:
        for masked, decl_guarded in script_masks:
            k = link_usage(masked, name, decl_guarded)
            if k:
                used[name] = k
                break
    # テンプレート
    tpl_cands = []
    for tm in TAG_OPEN_RE.finditer(vf.template):
        tag = tm.group(1)
        if tag in GUARDED_TAGS:
            continue
        attrs = []
        for am in ATTR_RE.finditer(tm.group(2)):
            val = am.group(2) if am.group(2) is not None else am.group(3)
            if val is None:
                continue
            vstart = tm.start(2) + (am.start(2) if am.group(2) is not None else am.start(3))
            attrs.append((am.group(1), val, vstart))
        if any(n in ("v-if", "v-show", "v-else-if") and "isRouteAvailable(" in v for n, v, _ in attrs):
            continue
        for name, val, vstart in attrs:
            if name in LINK_ATTRS:
                if val.startswith("/"):
                    tpl_cands.append((vstart, val, name + "="))
                continue
            bound = name.startswith(":") or name.startswith("@") or name.startswith("v-")
            if not bound:
                continue
            target = name.split(":", 1)[-1] if ":" in name else name
            masked, lits = deps.lex(val)
            decl_guarded = []
            for name2 in bound_names - set(used):
                if target in LINK_ATTRS and name.startswith((":", "v-bind:")):
                    if re.search(r"(?<![\w$.])%s\b" % re.escape(name2), masked) and not any(
                            guarded_by_call(masked, m.start(), decl_guarded)
                            for m in re.finditer(r"(?<![\w$.])%s\b" % re.escape(name2), masked)):
                        used[name2] = ":" + target
                else:
                    k = link_usage(masked, name2, decl_guarded)
                    if k:
                        used[name2] = k
            for (s, _e, v) in lits:
                if guarded_by_call(masked, s, decl_guarded):
                    continue
                if target in LINK_ATTRS and name.startswith((":", "v-bind:")):
                    kind = ":" + target
                else:
                    kind = link_kind(masked, s)
                    if kind is None:
                        continue
                tpl_cands.append((vstart + s, v, kind))
    seen_pos = {pos for pos, _, _ in script_cands + tpl_cands}
    var_cands = [(pos, v, "var " + n + "→" + used[n]) for n, pos, v in binds if n in used and pos not in seen_pos]
    for pos, v, kind in script_cands + tpl_cands + var_cands:
        if is_sidebar_def and kind in {k + ":" for k in SIDEBAR_KEYS}:
            continue
        exp = expand(v, bases)
        if exp is None:
            if v.startswith("\x00"):
                unresolved.append((vf.path, line_of(text, pos), display(v)))
            continue
        hit = None
        for x in exp:
            if x.startswith("//"):
                continue
            hit = match_closed(x, closed)
            if hit:
                break
        if hit:
            found.append(dict(line=line_of(text, pos), literal=display(v), pattern=hit, kind=kind))
    found.sort(key=lambda d: (d["line"], d["literal"]))
    return found


def _read(root, rel):
    with open(os.path.join(root, rel), encoding="utf-8") as f:
        return f.read()


def scan(root=ROOT, unresolved=None):
    """範囲内ページから到達する .vue / .ts の閉鎖先リテラル。dict(file, line, literal, pattern, kind) の一覧。"""
    fe = os.path.normpath(os.path.join(root, FE_REL))
    closed = parse_closed_routes(_read(root, CLOSED_TS_REL))
    widgets_path = os.path.join(root, WIDGETS_REL)
    skip = widget_files(fe, _read(root, WIDGETS_REL)) if os.path.isfile(widgets_path) else set()
    files = load_files(fe)
    entries = entry_files(fe, _read(root, SCOPE_IN_REL))
    unresolved = [] if unresolved is None else unresolved
    out = []
    for p in sorted(reached_files(fe, files, entries, skip)):
        rel = os.path.relpath(p, fe).replace(os.sep, "/")
        for d in scan_file(files[p], closed, unresolved):
            out.append(dict(file=rel, **d))
    return out


# ---------------------------------------------------------------------------------------------
# 凍結台帳
# ---------------------------------------------------------------------------------------------

LEDGER_HEADER = """# 範囲内ページの閉鎖先直書きリンクの凍結台帳（戦役 CMP-261201-2347・陣 A4-2 / AC-6）。目標 0 行。
#
# 番人: docs/features/early_release/scripts/scope_in_closed_links.py --check（PR 軽量検査）。
# 台帳に無い違反（新規の直書き・件数の増加）と、台帳にあるのに実体が無い行（陳腐化・件数の減少）はどちらも赤。
# 直書きを GuardedLink / isRouteAvailable / filterAvailable に置き換えたら、該当行を消す（または件数を減らす）。
# 再生成（既存行の理由は保つ）: python3 docs/features/early_release/scripts/scope_in_closed_links.py --write
# 照合キーは (ファイル, リテラル)。行番号は揺れるので持たない。同じファイルに同じリテラルが複数あれば件数で数える。
"""
COLUMNS = "ファイル\tリテラル\t件数\t理由"


def aggregate(violations):
    agg = {}
    for v in violations:
        k = (v["file"], v["literal"])
        a = agg.setdefault(k, dict(count=0, patterns=set()))
        a["count"] += 1
        a["patterns"].add(v["pattern"])
    return agg


def read_ledger(path):
    """(ファイル, リテラル) → (件数, 理由)。"""
    rows = {}
    if not os.path.isfile(path):
        return rows
    with open(path, encoding="utf-8") as f:
        for raw in f.read().split("\n"):
            if not raw or raw.startswith("#") or raw == COLUMNS:
                continue
            cols = raw.split("\t")
            if len(cols) != 4:
                raise SystemExit(f"凍結台帳の列数が 4 でない: {raw!r}")
            key = (cols[0], cols[1])
            if key in rows:
                raise SystemExit(f"凍結台帳に同じ (ファイル, リテラル) が 2 行ある: {key}")
            rows[key] = (int(cols[2]), cols[3])
    return rows


def check(violations, ledger):
    """(台帳に無い・件数が増えた行, 台帳にあるのに実体が無い・件数が減った行)。各要素は (ファイル, リテラル, 実数, 台帳の数)。"""
    agg = aggregate(violations)
    new, stale = [], []
    for k in sorted(set(agg) | set(ledger)):
        have = agg[k]["count"] if k in agg else 0
        want = ledger[k][0] if k in ledger else 0
        if have > want:
            new.append((k[0], k[1], have, want))
        elif have < want:
            stale.append((k[0], k[1], have, want))
    return new, stale


def describe(new, stale):
    out = []
    for f, lit, have, want in new:
        out.append(f"新規（台帳に無い直書き）: {f}\t{lit}\t実数 {have} / 台帳 {want}")
    for f, lit, have, want in stale:
        out.append(f"陳腐化（台帳の行を消す・減らす）: {f}\t{lit}\t実数 {have} / 台帳 {want}")
    return out


def default_reason(patterns):
    return "閉鎖先 " + " / ".join(sorted(patterns)) + " への直書き（共通部品未経由）"


def render_ledger(violations, ledger):
    agg = aggregate(violations)
    lines = [LEDGER_HEADER.rstrip("\n"), COLUMNS]
    for (f, lit) in sorted(agg):
        a = agg[(f, lit)]
        reason = ledger[(f, lit)][1] if (f, lit) in ledger else default_reason(a["patterns"])
        if "\t" in lit or "\n" in lit:
            raise SystemExit(f"リテラルにタブ・改行がある（台帳に載せられない）: {f} {lit!r}")
        lines.append(f"{f}\t{lit}\t{a['count']}\t{reason}")
    return "\n".join(lines) + "\n"


def write_ledger(path, violations, ledger):
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(render_ledger(violations, ledger))


def main(argv):
    out = open(sys.stdout.fileno(), "w", encoding="utf-8", newline="\n", closefd=False)
    unresolved = []
    violations = scan(ROOT, unresolved)
    if "--check" in argv:
        new, stale = check(violations, read_ledger(LEDGER))
        if new or stale:
            out.write("scope-in-closed-links.tsv が現在の違反と一致しない。\n"
                      "新規の直書きは GuardedLink / isRouteAvailable / filterAvailable を通すこと。"
                      f"直した行は台帳から消すこと（再生成: {REGEN}）。\n")
            out.write("\n".join(describe(new, stale)) + "\n")
            out.flush()
            return 1
        out.write(f"OK: 閉鎖先の直書き {len(violations)} 件（{len(aggregate(violations))} 行）は凍結台帳と一致\n")
        out.flush()
        return 0
    if "--write" in argv:
        write_ledger(LEDGER, violations, read_ledger(LEDGER))
        out.write(f"書き出し: {os.path.relpath(LEDGER, ROOT)}（{len(aggregate(violations))} 行・{len(violations)} 件）\n")
        out.flush()
        return 0
    for v in violations:
        out.write(f"{v['file']}:{v['line']}: {v['literal']}\t（{v['pattern']}・{v['kind']}）\n")
    files = {v["file"] for v in violations}
    out.write(f"# 計 {len(violations)} 件 / {len(files)} ファイル。先頭の変数が解けず数えなかったもの {len(unresolved)} 件\n")
    if "--unresolved" in argv:
        for p, line, lit in unresolved:
            out.write(f"#   未解決: {os.path.relpath(p, ROOT)}:{line}: {lit}\n")
    out.flush()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
