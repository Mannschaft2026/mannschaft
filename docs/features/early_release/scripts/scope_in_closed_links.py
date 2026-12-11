#!/usr/bin/env python3
"""範囲内ページから閉鎖先（範囲外ルート）への直書きリンクを列挙する静的番人（戦役 CMP-261201-2347、陣 A4-2 / AC-6）。

起点は範囲内ページ（scope-in-routes.txt の各パターンに当たる frontend/app/pages/**）と layouts・app.vue・error.vue。
そこからタグ名（Nuxt の自動 import。pathPrefix:false なのでタグ名＝ファイル名）と静的 import で到達する .vue を辿り
（extract_screen_api_deps.walk_components を共用）、到達した .vue の中の遷移先リテラルのうち、閉鎖表
（frontend/app/constants/extendedScopeRoutes.generated.ts。featureGates.ts の prefixCovers と同じセグメント単位の
前置き・大文字小文字を区別しない照合）に当たるものを違反として列挙する。

拾う書き方（位置を問わない。保守側）:
- スクリプトの全ての文字列と、テンプレートの属性値（静的な値と `:` / `@` / `v-` 束縛の式の中の文字列）。対応表
  （`Record<string, string>`）の値のように遷移先の位置から離れたものも数え、遷移先でないものは台帳の理由欄で吸収する。
- `${base}/x` は先頭の変数を同じファイルの束縛（値・computed の return・三項の枝・`const base = basePath.value!` の別名）で
  展開する。`'/a/' + x + '/b'` の連結は 1 つの値にまとめる。自ドメインの絶対 URL はパス部分で照合する。
- 動的セグメント（`${id}`）は閉鎖表の `*` にだけ当たる。

違反にしないもの（共通部品を通している。陣 A4-2 T1 の部品。まだ main に無くても名前で認識する）:
- `<GuardedLink>` の属性、`isRouteAvailable(` / `filterAvailable(` の引数の中、それで絞られる配列の要素
- 次のガードの内側で、ガードの引数と同じ閉鎖パターンに当たるもの: 自身・祖先の要素の `v-if` / `v-show` / `v-else-if`
  の `isRouteAvailable('/p')`、`const canX = computed(() => isRouteAvailable('/p'))` の参照、
  `if (isRouteAvailable('/p')) ..`、`if (!isRouteAvailable('/p')) return` の後ろ
- サイドバー定義（`<BaseSidebar>` に項目を渡すファイル）の `path:` / `absolutePath:`。ただし BaseSidebar.vue が
  `isRouteAvailable(` を通している（T1 で出口を一本化した）ときだけ。
- 陣 A3-3 のウィジェット部品表（utils/extendedScopeWidgets.ts）に載る部品（BE のウィジェット一覧で閉鎖中は描画しない）。
  範囲内ページから静的に参照されても辿らない。

判定は近似で、誤検出は凍結台帳（scope-in-closed-links.tsv）に理由つきで載せて吸収する。台帳は目標 0 行。

使い方（リポジトリルートで）:
    python3 docs/features/early_release/scripts/scope_in_closed_links.py           # 違反一覧（ファイル:行: リテラル）
    python3 docs/features/early_release/scripts/scope_in_closed_links.py --check   # 凍結台帳と完全一致しなければ非 0
    python3 docs/features/early_release/scripts/scope_in_closed_links.py --write   # 台帳を再生成（既存行の理由は保つ）
    python3 docs/features/early_release/scripts/scope_in_closed_links.py --no-increase-from <基点の SHA>
        # 基点の台帳より行・件数が増えていれば非 0（PR / merge_group。基点に台帳が無ければ比べない）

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
LINK_KEYS = {"to", "path", "absolutePath", "href", "link", "linkTo", "url"}
SIDEBAR_KEYS = {"path", "absolutePath"}
LINK_ATTRS = {"to", "href", "back-to", "backTo", "link-to", "linkTo"}
NAV_CALL_RE = re.compile(r"(?:\bnavigateTo|\.\s*(?:push|replace)|\bwindow\s*\.\s*open|\blocation\s*\.\s*(?:assign|replace))\s*$")
ASSIGN_RE = re.compile(r"\b(location(?:\.href)?|to|href)\s*=\s*$")
KEY_RE = re.compile(r"""^\s*(?:\.\.\.\s*)?['"]?([A-Za-z_$][\w$]*)['"]?\s*:(?!:)""")
IDENT_BEFORE_RE = re.compile(r"([A-Za-z_$][\w$.]*)\s*(?:<[^<>()]*>)?\s*$")
DECL_RE = re.compile(r"\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*(?::[^=]{0,120})?=")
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


_SEGS = {}


def _closed_segments(closed):
    key = tuple(closed)
    if key not in _SEGS:
        _SEGS[key] = [(pat, [s for s in pat.lower().split("/") if s]) for pat in closed]
    return _SEGS[key]


def match_closed(path, closed):
    """path を覆う閉鎖表のパターン（無ければ None）。`*` は 1 セグメント（動的でも具体値でも当たる）。"""
    target = target_segments(path)
    best = None
    for pat, pre in _closed_segments(closed):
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

OPENERS = {"(": ")", "[": "]", "{": "}"}
CLOSERS = {v: k for k, v in OPENERS.items()}
NEXT_CHAR_RE = re.compile(r"\s*(\S)")
IF_RE = re.compile(r"\bif\s*\(")
GUARD_CALL_RE = re.compile(r"\bisRouteAvailable\s*\(")
ARG_IDENT_RE = re.compile(r"([A-Za-z_$][\w$]*)(?:\s*\.\s*value)?\s*\)")
CONCAT_PLUS_RE = re.compile(r"\s*\+")
CONCAT_EXPR_RE = re.compile(r"[A-Za-z_$][\w$]*(?:\s*\??\.\s*[A-Za-z_$][\w$]*|\([^()]*\)|\[[^\[\]]*\])*")
ALIAS_RE = re.compile(r"\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*(?::[^=\n]{0,80})?=\s*([A-Za-z_$][\w$]*)"
                      r"(?:\s*\.\s*value)?\s*!?\s*(?=[;\n]|$)")
OWN_ORIGIN_RE = re.compile(r"^https?://(?:[\w-]+\.)*mannschaft\.(?:app|example)(?::\d+)?(?=/|$)")
ORIGIN_VAR_RE = re.compile(r"^\x00[^\x01]*(?:origin|baseUrl|baseURL|siteUrl|siteURL|SITE_URL|BASE_URL)[^\x01]*\x01(?=/)")
CLOSE_TAG_RE = re.compile(r"</([A-Za-z][\w.:-]*)\s*>")
VOID_TAGS = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr"}
COND_ATTRS = ("v-if", "v-show", "v-else-if")


class Brackets:
    """伏せた本文の括弧の対応を 1 回の走査で求めておく（文字列ごとに走査し直すと遅いため）。
    inner[k]: k を囲む最も内側の開き括弧（無ければ -1）、parent[o]: 開き括弧 o を囲む開き括弧、close[o]: 対応する閉じ括弧、
    last_sep[k]: k と同じ深さで k より前の最後の , ;（無ければ -1）。"""

    def __init__(self, masked):
        n = len(masked)
        self.n = n
        self.inner = [-1] * (n + 1)
        self.last_sep = [-1] * (n + 1)
        self.parent = {}
        self.close = {}
        stack, seps = [], [-1]
        for k, ch in enumerate(masked):
            self.inner[k] = stack[-1] if stack else -1
            self.last_sep[k] = seps[-1]
            if ch in OPENERS:
                self.parent[k] = stack[-1] if stack else -1
                stack.append(k)
                seps.append(-1)
            elif ch in CLOSERS:
                if stack:
                    self.close[stack.pop()] = k
                    seps.pop()
            elif ch in ",;":
                seps[-1] = k
        self.inner[n] = stack[-1] if stack else -1
        self.last_sep[n] = seps[-1]
        for o in stack:
            self.close[o] = n - 1


_BRACKETS = {}


def brackets(masked):
    b = _BRACKETS.get(masked)
    if b is None:
        if len(_BRACKETS) > 256:
            _BRACKETS.clear()
        b = _BRACKETS[masked] = Brackets(masked)
    return b


def match_close(masked, i):
    """masked[i] の開き括弧に対応する閉じ括弧の位置。"""
    return brackets(masked).close.get(i, len(masked) - 1)


def enclosing(masked, pos):
    """pos を囲む開き括弧の位置（内側から外側へ）。"""
    b = brackets(masked)
    out = []
    k = b.inner[pos]
    while k >= 0:
        out.append(k)
        k = b.parent.get(k, -1)
    return out


def slot_start(masked, pos):
    """pos を含む式の「枠」の始まり（同じ深さの , ; か、外側の開き括弧の直後）と、その開き括弧の位置（無ければ -1）。"""
    b = brackets(masked)
    o, sep = b.inner[pos], b.last_sep[pos]
    if sep > o:
        return sep + 1, -1
    if o >= 0:
        return o + 1, o
    return 0, -1


def call_name(masked, paren):
    m = IDENT_BEFORE_RE.search(masked[max(0, paren - 120):paren])
    return m.group(1) if m else None


def link_kind(masked, pos):
    """リテラル（masked 上の開始位置 pos）の位置の種別（navigate / to: 等）。遷移先の位置でなければ "literal"。
    違反かどうかは位置を問わない（保守側）。種別は台帳の確認用の目印。"""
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
    return "literal"


def decl_ranges(masked):
    """宣言（const / let / var NAME =）の (NAME, 初期化子の始まり, 終わり)。終わりは同じ深さの ; か、
    続きの行（. ? : 等で始まる行）でない改行。"""
    out = []
    for m in DECL_RE.finditer(masked):
        k = m.end()
        depth = 0
        while k < len(masked):
            ch = masked[k]
            if ch in OPENERS:
                depth += 1
            elif ch in CLOSERS:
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


def guarded_declarations(masked, ranges):
    """filterAvailable(NAME / NAME.filter(..isRouteAvailable..) で絞られる宣言 NAME の初期化子の範囲。"""
    out = []
    if "filterAvailable" not in masked and "isRouteAvailable" not in masked:
        return out
    for name, st, en in ranges:
        n = re.escape(name)
        if (re.search(r"\bfilterAvailable\s*\(\s*(?:unref\s*\(\s*|toValue\s*\(\s*)?%s\b" % n, masked)
                or re.search(r"\b%s(?:\.value)?\s*\.\s*filter\s*\([^;]{0,240}?\bisRouteAvailable\s*\(" % n, masked, re.S)):
            out.append((name, st, en))
    return out


def guarded_by_call(masked, pos, decl_guarded):
    """isRouteAvailable( / filterAvailable( の中か、それで絞られる配列・その要素か。"""
    for k in enclosing(masked, pos):
        if masked[k] == "(" and (call_name(masked, k) or "").split(".")[-1] in GUARD_CALLS:
            return True
        # [ ... ].filter((x) => isRouteAvailable(x.to))
        end = match_close(masked, k)
        if re.match(r"\s*(?:\)\s*)?\.\s*filter\s*\([^;]{0,240}?\bisRouteAvailable\s*\(", masked[end + 1:end + 300], re.S):
            return True
    for _name, s, e in decl_guarded:
        if s <= pos <= e:
            return True
    return False


VALUE_TAIL_RE = re.compile(r"(?:=>|(?<![=!<>])=|\breturn|\?)\s*$")


def value_bindings(masked, lits, ranges):
    """宣言 NAME の値になるパス文字列（const x = '/a'、computed(() => `/a`)、computed 本体の return、三項の枝）。
    NAME → 値の集合。`${NAME}/x` の展開に使う。"""
    out = {}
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
            out.setdefault(name, set()).add(v)
    return out


def add_aliases(masked, bases):
    """const base = basePath.value! のような別名を、元の名前の値で束縛する。"""
    changed = True
    rounds = 0
    while changed and rounds < 4:
        changed = False
        rounds += 1
        for m in ALIAS_RE.finditer(masked):
            src = bases.get(m.group(2))
            if src and not src <= bases.get(m.group(1), set()):
                bases.setdefault(m.group(1), set()).update(src)
                changed = True


def expand(v, bases, depth=0):
    """先頭の ${X} / ${X.value} を束縛で展開する。展開できなければ None。"""
    if v.startswith("/"):
        return [v]
    m = re.match(r"\x00\s*([A-Za-z_$][\w$]*)(?:\.value)?\s*!?\s*\x01", v)
    if not m or depth > 3 or m.group(1) not in bases:
        return None
    out = []
    for b in sorted(bases[m.group(1)]):
        e = expand(b, bases, depth + 1)
        if e:
            out += [x + v[m.end():] for x in e]
    return out or None


def strip_origin(v):
    """自ドメインの絶対 URL（https://mannschaft.app/x、`${location.origin}/x`）ならパス部分。そうでなければ None。"""
    m = OWN_ORIGIN_RE.match(v) or ORIGIN_VAR_RE.match(v)
    if not m:
        return None
    return v[m.end():] or "/"


def resolve_paths(v, bases):
    """値 v が指しうるパスの一覧（パスでなければ []、先頭の変数が解けなければ None）。"""
    w = strip_origin(v)
    if w is not None:
        v = w
    if v.startswith("//"):
        return []
    if v.startswith("/"):
        return [v]
    if v.startswith("\x00"):
        exp = expand(v, bases)
        if exp is None:
            return None
        return [x for x in ((strip_origin(e) or e) for e in exp) if x.startswith("/") and not x.startswith("//")]
    return []


def display(v):
    return re.sub(r"\x00([^\x01]*)\x01", lambda m: "${" + m.group(1) + "}", v)


def line_of(text, pos):
    return text.count("\n", 0, pos) + 1


class Ctx:
    """1 ファイルの照合文脈（閉鎖表・パスの束縛・isRouteAvailable を値に持つ宣言）。"""

    def __init__(self, closed):
        self.closed = closed
        self.bases = {}
        self.guard_names = {}  # NAME -> {閉鎖パターン}（const NAME = computed(() => isRouteAvailable('/p'))）

    def patterns(self, v):
        out = set()
        for x in resolve_paths(v, self.bases) or []:
            hit = match_closed(x, self.closed)
            if hit:
                out.add(hit)
        return out


def skip_ws(masked, k, lit_at):
    """空白を飛ばす（伏せた文字列の始まりで止まる。伏せた文字列は空白に見えるため）。"""
    while k < len(masked) and masked[k].isspace() and k not in lit_at:
        k += 1
    return k


def negated(masked, pos):
    return masked[:pos].rstrip().endswith("!")


def cond_patterns(masked, lit_at, a, b, ctx):
    """masked[a:b]（条件式）の isRouteAvailable(..) とガード宣言の参照から、(肯定の閉鎖パターン, 否定の閉鎖パターン)。"""
    pos, neg = set(), set()
    for m in GUARD_CALL_RE.finditer(masked, a, b):
        arg = skip_ws(masked, m.end(), lit_at)
        v = lit_at.get(arg)
        if v is not None:
            pats = ctx.patterns(v)
        else:
            im = ARG_IDENT_RE.match(masked, arg)
            pats = set()
            if im and im.group(1) in ctx.bases:
                for bv in ctx.bases[im.group(1)]:
                    pats |= ctx.patterns(bv)
        (neg if negated(masked, m.start()) else pos).update(pats)
    for name, pats in ctx.guard_names.items():
        for m in re.compile(r"(?<![\w$.])%s\b" % re.escape(name)).finditer(masked, a, b):
            (neg if negated(masked, m.start()) else pos).update(pats)
    return pos, neg


def statement_end(masked, s):
    """s から始まる文（波括弧なしの if の本体）の終わり（同じ深さの ; か改行）。"""
    nx = NEXT_CHAR_RE.match(masked, s)
    k = nx.start(1) if nx else len(masked)
    depth = 0
    while k < len(masked):
        ch = masked[k]
        if ch in OPENERS:
            depth += 1
        elif ch in CLOSERS:
            depth -= 1
            if depth < 0:
                return k
        elif depth == 0 and ch in ";\n":
            return k
        k += 1
    return k


def if_guards(masked, lit_at, ctx):
    """スクリプトのガード範囲 [(始まり, 終わり, {閉鎖パターン})]。
    (c) `if (isRouteAvailable('/p')) navigateTo('/p')`（波括弧の本体も可。条件に || を含むものは数えない）
    (d) `if (!isRouteAvailable('/p')) return` の後ろ、囲むブロックの終わりまで（条件に && を含むものは数えない）"""
    out = []
    for m in IF_RE.finditer(masked):
        po = m.end() - 1
        pc = match_close(masked, po)
        pos, neg = cond_patterns(masked, lit_at, po + 1, pc, ctx)
        cond = masked[po + 1:pc]
        if pos and "||" not in cond:
            nx = NEXT_CHAR_RE.match(masked, pc + 1)
            if nx and nx.group(1) == "{":
                out.append((nx.start(1), match_close(masked, nx.start(1)), pos))
            else:
                out.append((pc + 1, statement_end(masked, pc + 1), pos))
        if neg and "&&" not in cond and re.match(r"\s*(?:\{\s*)?(?:return|throw)\b", masked[pc + 1:pc + 40]):
            blocks = [k for k in enclosing(masked, m.start()) if masked[k] == "{"]
            end = match_close(masked, blocks[0]) if blocks else len(masked)
            out.append((pc + 1, end, neg))
    return out


_LEX = {}


def lex_code(code):
    r = _LEX.get(code)
    if r is None:
        if len(_LEX) > 256:
            _LEX.clear()
        masked, lits = deps.lex(code)
        r = _LEX[code] = (masked, lits, {s: v for s, _e, v in lits})
    return r


def concat_value(masked, lits_by_start, lit):
    """'/teams/' + slug + '/x' のような + 連結を 1 つの値にする。(値, 取り込んだ後続リテラルの開始位置)。"""
    s, e, v = lit
    consumed = []
    pos = e
    while True:
        m = CONCAT_PLUS_RE.match(masked, skip_ws(masked, pos, lits_by_start))
        if not m:
            break
        nxt = skip_ws(masked, m.end(), lits_by_start)
        if nxt in lits_by_start:
            _s2, e2, v2 = lits_by_start[nxt]
            v += v2
            consumed.append(nxt)
            pos = e2
            continue
        em = CONCAT_EXPR_RE.match(masked, nxt)
        if not em:
            break
        v += "\x00" + re.sub(r"\s+", "", em.group(0)) + "\x01"
        pos = em.end()
    return v, consumed


def code_candidates(code, offset, ctx, extra_guard=frozenset(), collect_bases=False):
    """JS の本文（スクリプト・テンプレートの束縛式）の、閉鎖先に当たりうる文字列 [(位置, 値, 種別, ガード範囲の閉鎖パターン)]。
    共通部品の呼び出しの中・絞られる配列の要素は除く。位置は offset を足したもの。"""
    masked, lits, lit_at = lex_code(code)
    ranges = decl_ranges(masked)
    if collect_bases:
        for name, vs in value_bindings(masked, lits, ranges).items():
            ctx.bases.setdefault(name, set()).update(vs)
        add_aliases(masked, ctx.bases)
        for name, st, en in (ranges if "isRouteAvailable" in masked or ctx.guard_names else ()):
            pos, _neg = cond_patterns(masked, lit_at, st, en, ctx)
            if pos:
                ctx.guard_names.setdefault(name, set()).update(pos)
    decl_guarded = guarded_declarations(masked, ranges)
    guards = if_guards(masked, lit_at, ctx)
    by_start = {s: (s, e, v) for s, e, v in lits}
    consumed = set()
    out = []
    for lit in lits:
        s = lit[0]
        if s in consumed:
            continue
        v, used = concat_value(masked, by_start, lit)
        consumed.update(used)
        if guarded_by_call(masked, s, decl_guarded):
            continue
        g = set(extra_guard)
        for a, b, pats in guards:
            if a <= s <= b:
                g |= pats
        out.append((offset + s, v, link_kind(masked, s), g))
    return out


def scan_file(vf, ctx, unresolved, sidebar_exit):
    """1 つのファイルの違反 dict(line, literal, pattern, kind)。位置を問わず閉鎖先に当たる文字列を数え（保守側）、
    共通部品を通すもの・同じ閉鎖パターンのガードの内側にあるものを除く。"""
    text = vf.text
    is_sidebar_def = sidebar_exit and re.search(r"<%s\b" % SIDEBAR_EXIT_TAG, vf.template) is not None
    cands = []
    # スクリプト（束縛・ガード宣言はテンプレートにも効くので先に読む。2 回読んで宣言順に依らずそろえる）
    for _ in range(2):
        for (off, body) in vf.scripts:
            code_candidates(body, off, ctx, collect_bases=True)
    for (off, body) in vf.scripts:
        cands += code_candidates(body, off, ctx)
    # テンプレート（要素の入れ子を追い、祖先・自身の v-if / v-show のガードを引き継ぐ）
    events = sorted([(m.start(), 1, m) for m in TAG_OPEN_RE.finditer(vf.template)]
                    + [(m.start(), 0, m) for m in CLOSE_TAG_RE.finditer(vf.template)], key=lambda x: x[0])
    stack = []  # (タグ名, ガードの閉鎖パターン)
    for _pos, is_open, tm in events:
        if not is_open:
            name = tm.group(1)
            if any(t == name for t, _ in stack):
                while stack:
                    t, _ = stack.pop()
                    if t == name:
                        break
            continue
        tag = tm.group(1)
        attrs = []
        for am in ATTR_RE.finditer(tm.group(2)):
            val = am.group(2) if am.group(2) is not None else am.group(3)
            if val is None:
                continue
            vstart = tm.start(2) + (am.start(2) if am.group(2) is not None else am.start(3))
            attrs.append((am.group(1), val, vstart))
        own = set()
        for name, val, _vs in attrs:
            if name in COND_ATTRS:
                masked, _lits, lit_at = lex_code(val)
                own |= cond_patterns(masked, lit_at, 0, len(masked), ctx)[0]
        guard = set(own)
        for _t, pats in stack:
            guard |= pats
        if tag not in GUARDED_TAGS:
            for name, val, vstart in attrs:
                bound = name.startswith((":", "@", "v-", "#"))
                if not bound:
                    kind = name + "=" if name in LINK_ATTRS else "attr " + name
                    cands.append((vstart, val, kind, guard))
                    continue
                target = name.split(":", 1)[-1] if ":" in name else name
                for pos, v, kind, g in code_candidates(val, vstart, ctx, extra_guard=guard):
                    if target in LINK_ATTRS and name.startswith((":", "v-bind:")) and kind == "literal":
                        kind = ":" + target
                    cands.append((pos, v, kind, g))
        if not (tm.group(0).endswith("/>") or tag.lower() in VOID_TAGS):
            stack.append((tag, own))
    found = []
    for pos, v, kind, guard in cands:
        if is_sidebar_def and kind in {k + ":" for k in SIDEBAR_KEYS}:
            continue
        paths = resolve_paths(v, ctx.bases)
        if paths is None:
            if re.match(r"\x00[^\x01]*\x01/", v):
                unresolved.append((vf.path, line_of(text, pos), display(v)))
            continue
        hit = None
        for x in paths:
            hit = match_closed(x, ctx.closed)
            if hit:
                break
        if hit and hit not in guard:
            found.append(dict(line=line_of(text, pos), literal=display(v), pattern=hit, kind=kind))
    found.sort(key=lambda d: (d["line"], d["literal"]))
    return found


def _read(root, rel):
    with open(os.path.join(root, rel), encoding="utf-8") as f:
        return f.read()


def sidebar_exit_guarded(files):
    """BaseSidebar.vue（サイドバーの出口）が isRouteAvailable( を通しているか。通している間だけサイドバー定義の
    path: / absolutePath: を違反にしない（T1 のマージ前は違反として数える）。"""
    for p, f in files.items():
        if f.is_vue and os.path.basename(p) == SIDEBAR_EXIT_TAG + ".vue" and "isRouteAvailable(" in f.text:
            return True
    return False


def scan(root=ROOT, unresolved=None):
    """範囲内ページから到達する .vue / .ts の閉鎖先リテラル。dict(file, line, literal, pattern, kind) の一覧。"""
    fe = os.path.normpath(os.path.join(root, FE_REL))
    closed = parse_closed_routes(_read(root, CLOSED_TS_REL))
    widgets_path = os.path.join(root, WIDGETS_REL)
    skip = widget_files(fe, _read(root, WIDGETS_REL)) if os.path.isfile(widgets_path) else set()
    files = load_files(fe)
    entries = entry_files(fe, _read(root, SCOPE_IN_REL))
    sidebar_exit = sidebar_exit_guarded(files)
    unresolved = [] if unresolved is None else unresolved
    out = []
    for p in sorted(reached_files(fe, files, entries, skip)):
        rel = os.path.relpath(p, fe).replace(os.sep, "/")
        for d in scan_file(files[p], Ctx(closed), unresolved, sidebar_exit):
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
        a = agg.setdefault(k, dict(count=0, patterns=set(), kinds=set()))
        a["count"] += 1
        a["patterns"].add(v["pattern"])
        a["kinds"].add(v.get("kind", "literal"))
    return agg


def parse_ledger(text):
    """台帳の本文 → {(ファイル, リテラル): (件数, 理由)}。"""
    rows = {}
    for raw in text.split("\n"):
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


def read_ledger(path):
    """(ファイル, リテラル) → (件数, 理由)。"""
    if not os.path.isfile(path):
        return {}
    with open(path, encoding="utf-8") as f:
        return parse_ledger(f.read())


def increases(base, rows):
    """基点（base）の台帳より増えた行・件数 [(ファイル, リテラル, 今の件数, 基点の件数)]。base が None（基点に台帳が無い）なら比べない。
    台帳は目標 0 行で、--write で黙って増やせないようにする（逃げ道は設けない）。"""
    if base is None:
        return []
    out = []
    for k in sorted(rows):
        have = rows[k][0]
        was = base[k][0] if k in base else 0
        if have > was:
            out.append((k[0], k[1], have, was))
    return out


def base_ledger(rev):
    """git の rev にある台帳（無ければ None）。"""
    import subprocess
    rel = os.path.relpath(LEDGER, ROOT).replace(os.sep, "/")
    r = subprocess.run(["git", "-C", ROOT, "show", f"{rev}:{rel}"], capture_output=True)
    if r.returncode != 0:
        exists = subprocess.run(["git", "-C", ROOT, "cat-file", "-e", f"{rev}^{{commit}}"], capture_output=True)
        if exists.returncode != 0:
            raise SystemExit(f"基点 {rev} がこの clone に無い（fetch-depth を確認すること）")
        return None
    return parse_ledger(r.stdout.decode("utf-8"))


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


def default_reason(patterns, kinds=()):
    pats = " / ".join(sorted(patterns))
    if kinds and all(k == "literal" or k.startswith("attr ") for k in kinds):
        return f"閉鎖先 {pats} に当たる文字列（遷移位置以外。対応表・宛先・比較など。導線なら共通部品へ、導線でなければ理由を書き換えて残す）"
    return f"閉鎖先 {pats} への直書き（共通部品未経由）"


def render_ledger(violations, ledger):
    agg = aggregate(violations)
    lines = [LEDGER_HEADER.rstrip("\n"), COLUMNS]
    for (f, lit) in sorted(agg):
        a = agg[(f, lit)]
        reason = ledger[(f, lit)][1] if (f, lit) in ledger else default_reason(a["patterns"], a["kinds"])
        if "\t" in lit or "\n" in lit:
            raise SystemExit(f"リテラルにタブ・改行がある（台帳に載せられない）: {f} {lit!r}")
        lines.append(f"{f}\t{lit}\t{a['count']}\t{reason}")
    return "\n".join(lines) + "\n"


def write_ledger(path, violations, ledger):
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(render_ledger(violations, ledger))


def main(argv):
    out = open(sys.stdout.fileno(), "w", encoding="utf-8", newline="\n", closefd=False)
    if "--no-increase-from" in argv:
        rev = argv[argv.index("--no-increase-from") + 1]
        base = base_ledger(rev)
        if base is None:
            out.write(f"基点 {rev} に台帳が無いので増加の比較は飛ばす（台帳の新設）\n")
            out.flush()
            return 0
        inc = increases(base, read_ledger(LEDGER))
        if inc:
            out.write(f"scope-in-closed-links.tsv が基点 {rev} より増えている（目標 0 行。増やさず共通部品に置き換えること）:\n")
            for f, lit, have, was in inc:
                out.write(f"  {f}\t{lit}\t基点 {was} → {have}\n")
            out.flush()
            return 1
        out.write(f"OK: 台帳は基点 {rev} から増えていない\n")
        out.flush()
        return 0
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
