#!/usr/bin/env python3
"""FE 全ページの範囲内／範囲外の棚卸し（戦役 CMP-261201-2347・陣 A4-0）。

使い方（リポジトリルートで）:
    python3 docs/features/early_release/scripts/page_inventory.py --write   # scope-in-routes.txt / scope-out-routes.txt と FE 定数 extendedScopeRoutes.generated.ts を再生成
    python3 docs/features/early_release/scripts/page_inventory.py --check   # 正本 2 ファイルと生成 TS が生成結果と一致するか検査（不一致で終了コード 1）
    python3 docs/features/early_release/scripts/page_inventory.py --report  # ページ単位の判定と根拠を TSV で出す（調査用）

- `frontend/app/pages/` の全 `.vue`（`e2e/` を除く）を列挙し、ファイルパスから Nuxt のルートを作り、
  動的セグメント（`[id]` など）を `*`、catch-all（`[...x]`）を `**` に正規化した「ルートパターン」ごとに判定する。
- 機械判定: ページ本体と、そこから到達する composable（`useXxx()` の呼び出し。基盤 INFRA_USES と store は辿らない）と、
  ページが使うコンポーネント（PascalCase タグ。`pathPrefix: false` なのでファイル名＝コンポーネント名）を辿り、
  API パス（`/api/v1/...` の文字列・テンプレートリテラル）を集め、BE の全 `@RestController` のエンドポイントと
  セグメント単位で照合して BE パッケージを得る。範囲は scope-in.txt（パッケージ単位の正本）で判定する。
    - 呼ぶ API がすべて範囲内 → 範囲内
    - 範囲外の API を呼び、範囲内の機能 API（文脈取得用の基盤パッケージ BASE_PACKAGES を除く）を呼ばない → 範囲外
    - 両方呼ぶ／API を呼ばない → 用途で決める（page_route_rules.py の ROUTE_RULES。理由を必ず書く）
- 人手判定 ROUTE_RULES は機械判定より優先する。判定とその理由は生成ファイルの行末コメントに残る。
- 判定が付かないものは「要判断」として scope-out-routes.txt の末尾にコメント（`#? パターン  理由`）で残す
  （行頭が # なので閉鎖対象には入らない。番人は件数を検査できる）。

標準ライブラリのみ。ファイルは --write のときだけ書く。
"""
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import extract_inventory as ei  # noqa: E402
from page_route_rules import CONCRETE_OUT, EXTRA_IN_PACKAGES, IN, OUT, ROUTE_RULES, UNDECIDED  # noqa: E402

ROOT = ei.ROOT
FE_APP = os.path.join(ROOT, "frontend/app")
PAGES = os.path.join(FE_APP, "pages")
OUT_DIR = os.path.join(ROOT, "docs/features/early_release")
SCOPE_IN_ROUTES = os.path.join(OUT_DIR, "scope-in-routes.txt")
SCOPE_OUT_ROUTES = os.path.join(OUT_DIR, "scope-out-routes.txt")
# 範囲外ルートの FE 定数（陣 A4-1。scope-out-routes.txt の閉鎖対象パターンをそのまま TS のリテラル配列にしたもの）
CLOSED_ROUTES_TS = os.path.join(ROOT, "frontend/app/constants/extendedScopeRoutes.generated.ts")

MASTER_DATA = "matching/MasterData"

# 文脈取得（スコープ・権限・本人情報など）に使われる基盤パッケージ。範囲内だが「機能」としては数えない。
# 範囲外機能のページもこれらを呼ぶので、範囲内／範囲外の混在判定から外す。
BASE_PACKAGES = {
    "auth", "user", "profile", "team", "organization", "role", "member", "common", "config", "files",
    "notification", "navsettings", "appearance", "i18n", "translation", "visibility", "moduleevent",
    "template", "errorreport", "cspreport", "websocket", "membership", "publicview", "contact", MASTER_DATA,
}

# --- ルートパターン ---------------------------------------------------------------------------

def list_pages(pages_dir=PAGES):
    """pages 配下の .vue の相対パス（/ 区切り、e2e/ を除く）を昇順で返す。"""
    out = []
    for dp, dns, fs in os.walk(pages_dir):
        rel_dir = os.path.relpath(dp, pages_dir).replace(os.sep, "/")
        if rel_dir == "e2e" or rel_dir.startswith("e2e/"):
            dns[:] = []
            continue
        for f in fs:
            if f.endswith(".vue"):
                rel = f if rel_dir == "." else f"{rel_dir}/{f}"
                out.append(rel)
    return sorted(out)


def route_pattern(rel):
    """pages からの相対パスをルートパターンへ。`[x]`→`*`、`[...x]`→`**`、`[[x]]`→`*`、index は親。"""
    parts = rel[:-len(".vue")].split("/")
    if parts[-1] == "index":
        parts = parts[:-1]
    segs = []
    for p in parts:
        if p.startswith("[...") or p.startswith("[[..."):
            segs.append("**")
        elif "[" in p:
            segs.append("*")
        else:
            segs.append(p)
    return "/" + "/".join(segs)


def pattern_segs(p):
    return [s for s in p.strip("/").split("/") if s]


def pattern_matches(rule, route):
    """rule（末尾 /** は配下すべて＝自身を含む）が route パターンに一致するか。`*` は 1 セグメント。"""
    rs, qs = pattern_segs(rule), pattern_segs(route)
    if rs and rs[-1] == "**":
        base = rs[:-1]
        return len(qs) >= len(base) and all(a == b or a == "*" for a, b in zip(base, qs))
    return len(rs) == len(qs) and all(a == b or a == "*" for a, b in zip(rs, qs))


def is_instance_of(concrete, parent):
    """具体パターン concrete が親パターン parent（* を含む）の一例か（`*` に具体値が入るだけ）。"""
    cs, ps = pattern_segs(concrete), pattern_segs(parent)
    if len(cs) != len(ps) or any("*" in a for a in cs) or "*" not in ps:
        return False
    return all(a == b or b == "*" for a, b in zip(cs, ps))


def is_segment_prefix(prefix, route):
    """prefix が route のセグメント単位の真の前置きか（`*` は任意の 1 セグメントに一致）。"""
    ps, qs = pattern_segs(prefix), pattern_segs(route)
    return len(ps) < len(qs) and all(a == b or a == "*" or b == "*" for a, b in zip(ps, qs))


# --- API の収集 -------------------------------------------------------------------------------

API_LITERAL = re.compile(r"""(['"`])(/api/v1/[^'"`]*?)\1""")
# `${base}/direct-mails/${id}` のように変数のベース URL に続くテンプレートリテラル（後置き照合に使う）
SUFFIX_LITERAL = re.compile(r"`\$\{[^{}`]*\}(/[a-z][^`]*)`")
SUFFIX = "…"
TEMPLATE_EXPR = re.compile(r"\$\{[^{}]*(?:\{[^{}]*\}[^{}]*)*\}")
USE_CALL = re.compile(r"\b(use[A-Z]\w*)\s*\(")
COMPONENT_TAG = re.compile(r"<([A-Z][A-Za-z0-9]+)[\s/>]")
EXPORT_USE = re.compile(r"export\s+(?:async\s+)?(?:function\s+|const\s+)(use[A-Z]\w*)")

# 判定に使わない API（範囲内の全画面に横断的に付くもの。理由つき）。
IGNORED_API = [
    ("/api/v1/*/*/access-requirements", "決済ゲート（payment）。A3-2 で決済無効＝無料扱いにするため画面の範囲を左右しない"),
    ("/api/v1/*/*/content-payment-gates", "同上"),
    ("/api/v1/*/*/content-payment-gates/**", "同上"),
]

# 辿らない基盤 composable（全画面共通の通信・認証・エラー処理。辿ると全機能の API に到達して判定が潰れる）。
# store（frontend/app/stores）は全画面共通の状態なので、そもそも辿らない。
INFRA_USES = {
    "useApi", "useAuthStore", "useErrorReport", "useErrorHandler", "useNotification", "useWsUrl",
    "useOfflineQueue", "useUndoToast", "useRelativeTime",
}


def _norm(raw):
    """テンプレート式を * に、閉じていない ${（入れ子のテンプレート）以降とクエリを落とす。"""
    s = TEMPLATE_EXPR.sub("*", raw).split("${", 1)[0].split("?", 1)[0]
    return re.sub(r"\*+", "*", s).rstrip("/")


def api_paths(text):
    """文字列中の /api/v1 リテラルを正規化して返す（${...}→*、クエリ除去）。"""
    out = set()
    for m in API_LITERAL.finditer(text):
        out.add(_norm(m.group(2)))
    for m in SUFFIX_LITERAL.finditer(text):
        s = _norm(m.group(1))
        if s.startswith("/api/") or "/" not in s or not re.match(r"/[a-z][a-z0-9-]*", s):
            continue
        out.add(SUFFIX + s)
    return out


def _walk_files(base, exts):
    for dp, _, fs in os.walk(base):
        for f in fs:
            if f.endswith(exts) and ".spec." not in f and ".test." not in f:
                yield os.path.join(dp, f)


def build_fe_index(fe_app=FE_APP):
    """composable/store の名前→ファイル、コンポーネント名→ファイル、ファイル→本文。"""
    uses, comps, texts = {}, {}, {}
    for sub in ("composables",):
        for fp in _walk_files(os.path.join(fe_app, sub), (".ts",)):
            t = ei.rd(fp)
            texts[fp] = t
            for name in EXPORT_USE.findall(t):
                uses.setdefault(name, set()).add(fp)
    for fp in _walk_files(os.path.join(fe_app, "components"), (".vue",)):
        texts[fp] = ei.rd(fp)
        comps.setdefault(os.path.basename(fp)[:-len(".vue")], set()).add(fp)
    return uses, comps, texts


def reach_api(page_text, index, component_depth=1):
    """ページから到達する API パス集合。composable は推移的に辿り、コンポーネントは component_depth 段まで辿る。"""
    uses, comps, texts = index
    seen, paths = set(), set(api_paths(page_text))
    frontier = [(page_text, 0)]
    while frontier:
        text, depth = frontier.pop()
        for name in USE_CALL.findall(text):
            if name in INFRA_USES:
                continue
            for fp in uses.get(name, ()):
                if fp not in seen:
                    seen.add(fp)
                    paths |= api_paths(texts[fp])
                    frontier.append((texts[fp], depth))
        if depth < component_depth:
            for name in COMPONENT_TAG.findall(text):
                for fp in comps.get(name, ()):
                    if fp not in seen:
                        seen.add(fp)
                        paths |= api_paths(texts[fp])
                        frontier.append((texts[fp], depth + 1))
    return paths


# --- BE エンドポイント ------------------------------------------------------------------------

def exception_label(rel):
    """Controller 単位の範囲内例外の表示名（例: matching/controller/MasterDataController.java → matching/MasterData）。
    同じパッケージの範囲外 Controller と混ざらないよう、パッケージ名ではなくこの名前で数える。"""
    pkg = rel.split("/")[0]
    stem = os.path.basename(rel)[:-len(".java")]
    return pkg + "/" + (stem[:-len("Controller")] if stem.endswith("Controller") else stem)


def collect_endpoints(app=ei.APP):
    """全 @RestController のエンドポイント [(パッケージ, 範囲内か, セグメント列)]。"""
    out = []
    for fp in ei.scan_java():
        text = ei.rd(fp)
        lines = text.split("\n")
        if not any(ei.is_annot(l, "RestController") for l in lines):
            continue
        rel = ei.rel_of(fp)
        pkg = rel.split("/")[0]
        in_scope = pkg in ei.SCOPE_IN or pkg in EXTRA_IN_PACKAGES or rel in ei.SCOPE_CONTROLLER_EXCEPTIONS
        if rel in ei.SCOPE_CONTROLLER_EXCEPTIONS:
            pkg = exception_label(rel)  # 範囲外パッケージ内の範囲内例外。パッケージ本体（範囲外）と区別する
        m = ei.CLASS_RE.search(text)
        head = "\n".join(lines[:text[:m.start()].count("\n")]) if m else text
        bases = []
        for mm in ei.MAP_RE.finditer(head):
            strs = re.findall(r'"([^"]*)"', mm.group(3) or "")
            bases += strs if strs else [""]
        bases = bases or [""]
        body = text[m.start():] if m else ""
        for mm in ei.MAP_RE.finditer(body):
            for mp in (re.findall(r'"([^"]*)"', mm.group(3) or "") or [""]):
                for b in bases:
                    full = "/".join(x for x in [b.strip("/"), mp.strip("/")] if x)
                    out.append((pkg, in_scope, ei.segs("/" + full)))
    return out


def _seg_ok(fe, be):
    return fe == "*" or (be.startswith("{") and be.endswith("}")) or fe == be or "*" in fe and _glob(fe, be)


def _glob(fe, be):
    return re.fullmatch(re.escape(fe).replace(r"\*", ".*"), be) is not None


def _score(fs, es):
    """照合できれば具体セグメント同士の一致数（大きいほど確か）、できなければ -1。"""
    sc = 0
    for a, b in zip(fs, es):
        if not _seg_ok(a, b):
            return -1
        if a == b and not (b.startswith("{") and b.endswith("}")):
            sc += 1
    return sc


def packages_of(path, endpoints, max_ambiguity=2):
    """FE の API パスに照合する BE パッケージ集合 {(pkg, in_scope)}。
    完全長で照合し、無ければ前置き照合（組立途中のベース URL）。照合したもののうち具体セグメントの一致数が
    最大のものだけを採る（`/api/v1/{scopeType}/{scopeId}/...` のような汎用パスより具体的なパスを優先）。
    最大一致が 3 パッケージ以上に割れる（`/api/v1/*/*` のような汎用の組立途中）ものは捨てる。"""
    if path.startswith(SUFFIX):
        # 後置き照合: ベース URL（/api/v1/teams/{id} など）は不明なので、末尾のセグメント列で照合する
        fs = ei.segs(path[len(SUFFIX):])
        cands = [(p, i, es[len(es) - len(fs):]) for p, i, es in endpoints
                 if len(es) > len(fs) + 2 and es[:2] == ["api", "v1"]]
        groups = (cands,)
        max_ambiguity = 1  # 後置きは手掛かりが少ないので 1 パッケージに定まるときだけ採る
    else:
        if any(pattern_matches(ig, path) for ig, _ in IGNORED_API):
            return set()
        fs = ei.segs(path)
        groups = ([es for es in endpoints if len(es[2]) == len(fs)],
                  [es for es in endpoints if len(es[2]) > len(fs)])
    for cands in groups:
        scored = [(sc, p, i) for p, i, es in cands for sc in [_score(fs, es)] if sc >= 0]
        if scored:
            best = max(sc for sc, _, _ in scored)
            res = {(p, i) for sc, p, i in scored if sc == best}
            return res if len({p for p, _ in res}) <= max_ambiguity else set()
    return set()


# --- 判定 -------------------------------------------------------------------------------------

def rule_for(route, rules=ROUTE_RULES):
    for pat, verdict, reason in rules:
        if pattern_matches(pat, route):
            return verdict, reason
    return None


def machine_verdict(pkgs):
    """[(pkg, in_scope)] から機械判定。(判定, 理由)。"""
    out_p = sorted({p for p, i in pkgs if not i})
    in_feat = sorted({p for p, i in pkgs if i and p not in BASE_PACKAGES})
    if not pkgs:
        return UNDECIDED, "API を呼ばない（用途で判定が要る）"
    if not out_p:
        return IN, ", ".join(sorted({p for p, _ in pkgs}))
    if not in_feat:
        return OUT, ", ".join(out_p)
    return UNDECIDED, f"範囲内（{', '.join(in_feat)}）と範囲外（{', '.join(out_p)}）の API が混在"


def page_packages(text, index, endpoints, component_depth, memo):
    pkgs = set()
    for p in reach_api(text, index, component_depth):
        if p not in memo:
            memo[p] = packages_of(p, endpoints)
        pkgs |= memo[p]
    return pkgs


def classify(pages_dir=PAGES, fe_app=FE_APP, rules=ROUTE_RULES, endpoints=None):
    """[(rel, route, verdict, reason, source, pkgs)] を返す。source は 'rule' か 'api'。
    機械判定はまずページ本体と composable だけで行い、基盤パッケージ（BASE_PACKAGES）の API しか見つからない
    ときだけ、使うコンポーネントを 1 段、さらに 2 段と広げる。常に広げると共通部品の API で判定が濁るため。"""
    index = build_fe_index(fe_app)
    endpoints = collect_endpoints() if endpoints is None else endpoints
    memo = {}
    out = []
    for rel in list_pages(pages_dir):
        route = route_pattern(rel)
        text = ei.rd(os.path.join(pages_dir, rel))
        for depth in range(3):
            pkgs = page_packages(text, index, endpoints, depth, memo)
            if not all(i and p in BASE_PACKAGES for p, i in pkgs):
                break
        r = rule_for(route, rules)
        if r:
            out.append((rel, route, r[0], "rule: " + r[1], "rule", pkgs))
        else:
            v, why = machine_verdict(pkgs)
            out.append((rel, route, v, "api: " + why, "api", pkgs))
    return out


def group_by_route(rows):
    """ルートパターン単位にまとめる {route: (判定, 理由, [ページ])}。同じパターンの複数ページ
    （`[slug].vue` と `[slug]/index.vue` など）の判定が割れたら要判断にする。"""
    by = {}
    for rel, route, v, why, src, _ in rows:
        by.setdefault(route, []).append((rel, v, why, src))
    res = {}
    for route, items in by.items():
        vs = {v for _, v, _, _ in items}
        if len(vs) == 1:
            v = vs.pop()
        else:
            v = UNDECIDED
        reasons = sorted({stable_reason(why) for _, _, why, _ in items})
        res[route] = (v, "; ".join(reasons), [r for r, _, _, _ in items])
    return res


# --- 正本ファイル -----------------------------------------------------------------------------

HEADER_IN = """# 先行リリースの範囲内ルートパターン（戦役 CMP-261201-2347・陣 A4-0。マスター裁可 2026-12-01／2026-12-06）
#
# 生成: python3 docs/features/early_release/scripts/page_inventory.py --write（手で書き換えない。判定を変えるときは scripts/page_route_rules.py を直す）
# 書式: 1 行 1 パターン。# 以降はコメント、空行は無視。パターンは frontend/app/pages のルートで、
#   動的セグメントは `*`（1 セグメント）、catch-all は `**`。行末コメントは判定の根拠（api: 呼ぶ API の BE パッケージによる機械判定／rule: 人手判定）。
# 全ページはこのファイルか scope-out-routes.txt のどちらか一方にだけ属する（番人 test_page_inventory.py）。
"""

HEADER_OUT = """# 先行リリースの範囲外ルートパターン（戦役 CMP-261201-2347・陣 A4-0。マスター裁可 2026-12-01／2026-12-06）
#
# 生成: python3 docs/features/early_release/scripts/page_inventory.py --write（手で書き換えない。判定を変えるときは scripts/page_route_rules.py を直す）
# 書式: scope-in-routes.txt と同じ。陣 A4-1 で閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED のルート閉鎖に使う。
#   - パターンはセグメント単位の前置きとして使ってよい（範囲内パターンの真の前置きになる範囲外パターンは無い。番人が検査）。
#   - 「具体値の閉鎖」節は、範囲内の動的ページ（例: /features/*）のうち特定の値だけを閉じるもの。
#   - 「要判断」節は行頭 `#?` のコメント（閉鎖対象に入れない）。解消したら page_route_rules.py の判定を直して再生成する。
"""


def stable_reason(why):
    """正本の末尾コメント用に、BE パッケージ名など無関係な変更で揺れる詳細を落とした理由にする。
    人手判定（rule:）は理由そのもの、機械判定（api:）は区分だけ。パッケージ名の詳細は --report で見る。"""
    if not why.startswith("api:"):
        return why
    if "混在" in why:
        return "api: 範囲内と範囲外の API が混在"
    if "API を呼ばない" in why:
        return why
    return "api: 機械判定"


def render(grouped):
    ins = sorted((r, v) for r, v in grouped.items() if v[0] == IN)
    outs = sorted((r, v) for r, v in grouped.items() if v[0] == OUT)
    und = sorted((r, v) for r, v in grouped.items() if v[0] == UNDECIDED)

    def line(route, info):
        return f"{route:<64} # {info[1]}"

    tin = HEADER_IN + "\n" + "\n".join(line(r, v) for r, v in ins) + "\n"
    tout = HEADER_OUT + "\n" + "\n".join(line(r, v) for r, v in outs) + "\n"
    tout += "\n# --- 具体値の閉鎖（範囲内の動的ページのうち、この値だけ範囲外）---\n"
    tout += "\n".join(f"{c:<64} # {why}（親 {p}）" for c, p, why in CONCRETE_OUT) + "\n"
    tout += "\n# --- 要判断（閉鎖対象に入れない。件数 " + str(len(und)) + "）---\n"
    tout += "".join(f"#? {r:<61} # {v[1]}\n" for r, v in und)
    return tin, tout


def parse_routes(text):
    """正本ファイルを読む。(パターン一覧, 要判断一覧)。`#?` 行は要判断、他の # 以降はコメント。"""
    pats, und = [], []
    for raw in text.split("\n"):
        s = raw.strip()
        if s.startswith("#?"):
            und.append(s[2:].split("#", 1)[0].strip())
            continue
        s = s.split("#", 1)[0].strip()
        if s:
            pats.append(s)
    return pats, und


TS_HEADER = """/**
 * 先行リリースの範囲外ルート（閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED で閉じるページ）。
 *
 * 自動生成ファイル。手書き禁止（手で直しても番人 docs/features/early_release/scripts/test_page_inventory.py が赤になる）。
 * 正本は docs/features/early_release/scope-out-routes.txt。再生成コマンド（リポジトリルートで）:
 *   python3 docs/features/early_release/scripts/page_inventory.py --write
 *
 * 書式: Nuxt のルートパターン。動的セグメントは `*`（1 セグメント）。`**` は含まない（含むと生成失敗）。
 * 判定は featureGates.ts の prefixCovers（セグメント単位の前置き）で行う。
 */
"""
TS_OPEN = "export const EXTENDED_SCOPE_CLOSED_ROUTES = ["
TS_CLOSE = "] as const\n"


def render_closed_routes_ts(patterns):
    """範囲外パターン（scope-out-routes.txt の閉鎖対象）から FE 定数の TS 本文を作る。
    空、`**` の混入、TS リテラルに載せられない文字を含むときは ValueError（生成失敗）。"""
    if not patterns:
        raise ValueError("範囲外ルートが 0 件のため FE 定数を生成できない")
    for p in patterns:
        if "**" in p:
            raise ValueError(f"範囲外ルートに ** は使えない（FE の prefixCovers で解釈できない）: {p}")
        if not p.startswith("/") or not re.fullmatch(r"[A-Za-z0-9_\-./*]+", p):
            raise ValueError(f"範囲外ルートの書式が不正: {p!r}")
    body = "".join(f"  '{p}',\n" for p in patterns)
    return TS_HEADER + "\n" + TS_OPEN + "\n" + body + TS_CLOSE


def parse_closed_routes_ts(text):
    """生成 TS のリテラル配列を読む（番人・BE 番人と同じ解釈）。"""
    m = re.search(re.escape(TS_OPEN) + r"\n(.*?)\n\] as const", text, re.S)
    if not m:
        raise ValueError("EXTENDED_SCOPE_CLOSED_ROUTES の配列が見つからない")
    return re.findall(r"'([^']*)'", m.group(1))


def generate():
    rows = classify()
    return rows, group_by_route(rows)


# A0 の (e) で判定保留にしたディレクトリ（12 件）。(g) でページ単位に確定した結果を出す。
HELD_DIRS = {
    "blog": "ブログ（cms）。範囲内",
    "care-links": "CareLink 招待の受諾。裁可5 で範囲内",
    "confirmations": "確認通知（notification）。範囲内",
    "discover": "チーム・組織の公開検索（publicview・team）。範囲内",
    "features": "LP の機能紹介。範囲内。範囲外の slug 4 件は具体値で閉じる",
    "help": "静的ヘルプ。範囲内",
    "invite": "招待トークンの受諾（role）。範囲内",
    "me": "ページ単位に判定（Guardianship・CareLink・ブログは範囲内。決済・募集・村・学校出欠・時間割・広告・市場・求人・大会・試合分析は範囲外）",
    "my": "ページ単位に判定（トップ・参加申請・活動記録・プロジェクト・会員証・代理依頼は範囲内、他は範囲外）",
    "shared": "ファイル共有リンク（filesharing）。範囲外",
    "use-cases": "LP の業種事例。範囲内。範囲外の事例 5 件は具体値で閉じる",
    "wallet": "ポイントカード財布（pointcard）。範囲外",
}


def _is_scope_child(rel):
    return rel.startswith("teams/") or rel.startswith("organizations/")


def page_verdicts(rows):
    """ページ（pages からの相対パス）→ ルートパターン単位で確定した判定。"""
    page_v = {}
    for _, (v, _, rels) in group_by_route(rows).items():
        for r in rels:
            page_v[r] = v
    return page_v


def markdown_section(rows=None):
    """inventory.md の (g) 節の行リストと、全体合計表の 1 行を返す。"""
    if rows is None:
        rows = classify()
    grouped = group_by_route(rows)
    page_v = page_verdicts(rows)

    def count(pred):
        c = {IN: 0, OUT: 0, UNDECIDED: 0}
        for rel, v in page_v.items():
            if pred(rel):
                c[v] += 1
        return c

    allc = count(lambda r: True)
    scope = count(_is_scope_child)
    other = count(lambda r: not _is_scope_child(r))
    pat = {IN: 0, OUT: 0, UNDECIDED: 0}
    for v, _, _ in grouped.values():
        pat[v] += 1
    src = {"api": 0, "rule": 0}
    for row in rows:
        src[row[4]] += 1
    o = []
    o.append("## (g) frontend/app/pages の全ページ棚卸し（陣 A4-0）\n")
    o.append("- 対象: `frontend/app/pages/` の全 `.vue`（`e2e/` を除く）。ファイルパスから Nuxt のルートを作り、動的セグメントを `*`、"
             "catch-all を `**` に正規化したルートパターンごとに判定した。生成は [`scripts/page_inventory.py`](scripts/page_inventory.py)。")
    o.append("- 機械判定: ページ本体と、そこから辿る composable（推移的）・コンポーネント（基盤 API しか見つからないときだけ 1〜2 段）の "
             "`/api/v1/...` リテラルを、BE の全 `@RestController` のエンドポイントとセグメント単位で照合して BE パッケージを得る。"
             "範囲外 API だけ→範囲外、範囲内 API だけ→範囲内、混在・API なし→人手判定。")
    o.append("- 人手判定: [`scripts/page_route_rules.py`](scripts/page_route_rules.py)（マスター裁可・用途による判定。理由つき）。機械判定より優先する。")
    o.append("- 正本: [`scope-in-routes.txt`](scope-in-routes.txt)（範囲内）と [`scope-out-routes.txt`](scope-out-routes.txt)（範囲外。A4-1 の閉鎖プレフィクス）。"
             "全ページがどちらか一方にだけ属することを `scripts/test_page_inventory.py` が検査する（PR 軽量検査で実行）。\n")
    o.append("| 区分 | 範囲内 | 範囲外 | 要判断 | 計 |\n|---|---:|---:|---:|---:|")
    for name, c in (("全ページ", allc), ("うちチーム・組織配下（`teams/`・`organizations/`）", scope), ("うちその他", other)):
        o.append(f"| {name} | {c[IN]} | {c[OUT]} | {c[UNDECIDED]} | {sum(c.values())} |")
    o.append(f"| ルートパターン | {pat[IN]} | {pat[OUT]} | {pat[UNDECIDED]} | {sum(pat.values())} |")
    o.append("")
    o.append(f"判定の出どころ（ページ数）: 機械判定 {src['api']}、人手判定 {src['rule']}。"
             f"範囲外にはこのほか、範囲内の動的ページのうち特定の値だけ閉じる「具体値の閉鎖」{len(CONCRETE_OUT)} 件"
             "（`/features/*` の shift・billing・matching・forms、`/use-cases/*` の範囲外事例）を載せる。\n")
    o.append("### (e) の判定保留 12 件の確定\n")
    o.append("| ディレクトリ | 範囲内 | 範囲外 | 要判断 | 確定内容 |\n|---|---:|---:|---:|---|")
    for d, note in HELD_DIRS.items():
        c = count(lambda r, d=d: r.split("/", 1)[0] == d)
        o.append(f"| `pages/{d}/` | {c[IN]} | {c[OUT]} | {c[UNDECIDED]} | {note} |")
    o.append("")
    o.append("### 要判断\n")
    und = sorted((r, v) for r, v in grouped.items() if v[0] == UNDECIDED)
    if und:
        o.append("| ルートパターン | 理由 |\n|---|---|")
        detail = {}
        for _, route, _, why, _, _ in rows:
            detail.setdefault(route, set()).add(why)
        for r, v in und:
            o.append(f"| `{r}` | {'; '.join(sorted(detail.get(r, [v[1]])))} |")
    else:
        o.append("なし。")
    o.append("")
    o.append("### 注意事項\n")
    o.append("- 裁可1 の `scopefolder` は `/api/v1/me/scope-folders`（チーム・組織一覧のフォルダ分け）で、`/teams`・`/organizations` の一覧が使う。"
             "`pages/scopes/`（A0 の (e) で `scopefolder(推定)` とした）は実際には `recruitment` の無断欠席・ペナルティ画面で、範囲外と判定した。")
    o.append("- 範囲内のページでも、範囲外の要素（ウィジェット・併記・決済ゲート・FAQ 欄）を含むものがある。画面内の要素の除去は A3-3・A4-2 で扱う（本棚卸しはページ単位）。")
    o.append("- facade composable（`useTeamApi`・`useUserSettingsApi`・`useSystemAdminApi` など）は使わない関数の API まで巻き込むため、"
             "混在の多くは見かけ上のもの。人手判定の理由に明記した。\n")
    total_row = (f"| (g) ページ棚卸し（ページ数） | {sum(allc.values())} | 範囲内 {allc[IN]}・範囲外 {allc[OUT]}・要判断 {allc[UNDECIDED]}"
                 f"（チーム・組織配下 {sum(scope.values())}: 範囲内 {scope[IN]}・範囲外 {scope[OUT]}・要判断 {scope[UNDECIDED]}） |")
    return o, total_row


def main(argv):
    rows, grouped = generate()
    tin, tout = render(grouped)
    if "--report" in argv:
        for rel, route, v, why, src, pkgs in rows:
            print("\t".join([v, route, rel, src, why, ",".join(sorted(f"{p}{'' if i else '!'}" for p, i in pkgs))]))
        return 0
    if "--write" in argv:
        with open(SCOPE_IN_ROUTES, "w", encoding="utf-8") as f:
            f.write(tin)
        with open(SCOPE_OUT_ROUTES, "w", encoding="utf-8") as f:
            f.write(tout)
        with open(CLOSED_ROUTES_TS, "w", encoding="utf-8") as f:
            f.write(render_closed_routes_ts(parse_routes(tout)[0]))
        return 0
    if "--check" in argv:
        ts = render_closed_routes_ts(parse_routes(tout)[0])
        bad = [p for p, t in ((SCOPE_IN_ROUTES, tin), (SCOPE_OUT_ROUTES, tout), (CLOSED_ROUTES_TS, ts))
               if not os.path.exists(p) or ei.rd(p) != t]
        for p in bad:
            print(f"再生成が必要: {os.path.relpath(p, ROOT)}", file=sys.stderr)
        return 1 if bad else 0
    print(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
