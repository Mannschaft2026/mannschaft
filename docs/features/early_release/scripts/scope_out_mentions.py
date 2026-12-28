#!/usr/bin/env python3
"""範囲外の機能への言及を洗い出す静的番人（戦役 CMP-261201-2347、陣 A4-7 T9・試験 S16・受け入れ条件 AC-14）。

先行リリースで閉じる範囲外の機能に、範囲内の画面と BE カタログがどれだけ触れているかを数え、凍結台帳
（docs/features/early_release/scope-out-mentions.tsv）と完全一致させる。台帳に無い新しい言及（行・件数の増加）も、
台帳にあるのに実体から消えた行（陳腐化・件数の減少）も赤にする。上限やベースラインで緩める仕組みは持たない。

数えるもの（台帳の「種別」）:
- 文言: 範囲内ページ（scope-in-routes.txt の各パターンに当たる frontend/app/pages/**）と layouts・app.vue・error.vue から、
  タグ名・静的 import・自動 import で到達する .vue / .ts（scope_in_closed_links.reached_files を共用）が参照する i18n キーのうち、
  ja の訳に範囲外の語（WORDS）を含むもの。対象は i18n キー、件数は参照する到達ファイルの数。
  参照の拾い方（保守側）: スクリプトとテンプレートの式（束縛属性・{{ }}）の文字列のうち実在するキーに一致するもの
  （t() の引数に限らず、対応表の labelKey なども数える）、静的な属性値（i18n-t の keypath など）、tm() に渡した部分木、
  動的キー（テンプレート文字列）を下記の規則で展開したもの。
- 動的キー: 翻訳関数（t / $t / te / tm / tc / rt）に渡したテンプレート文字列のうち、先頭の変数が解けず展開できないもの。
  対象は「ファイル テンプレート」、件数は出現数。
- BE印漏れ: BE の分類表（ModuleExtendedScope・PermissionExtendedScope・NotificationType・WidgetKey・FeatureDisplayCatalog）の
  印の漏れ。正本（Flyway の INSERT・enum の定数・機能キーの実ルート）にあるのに範囲内・範囲外のどちらにも無い、両方にある、
  範囲内の印なのに名前に範囲外の語（OUT_TOKENS）を含む、実ルートの分類（scope-in／scope-out-routes）と印が食い違う、のいずれか。
- 権限名参照: 範囲内パッケージ（scope-in.txt）の main ソースの文字列リテラルのうち、範囲外の権限名に当たるもの
  （S5d の凍結表 PermissionExtendedScopeUsageGuardTest#FROZEN と同じ走査。陣立て書 §7「S5d の凍結表も一覧に含める」）。

動的キーの展開（テンプレート文字列の ${式}。照合は実在する ja のキーに対して行う）:
1. 展開規則の表 EXPANSION_RULES（(ファイル, 式) → 値の出所）。値の一覧（Values）か、BE の分類表の範囲内（Catalog）。
   閉鎖中に BE が範囲外を応答から除く一覧（モジュール・権限）は、範囲内の値だけに展開する。表の規則が使われなくなったら赤。
2. 式が同じファイルの名前付き関数の第 1 引数なら、その関数の呼び出しの第 1 引数のリテラルに展開する
   （例: `sidebarKey('receipts')`、`resolveSteps('blog_guide.create.steps')`）。
3. それ以外は、実在するキーの 1 段（`.` を含まない任意の文字列）に展開する（保守側）。
4. 先頭の式が 1・2 で解けず、翻訳関数に渡しているものは展開できない（種別「動的キー」として台帳に理由付きで載せる）。
   変数そのものを渡す t(key) は数えない（キーの文字列は、到達ファイルのどこかにリテラルで現れた時点で数えている）。

判定は近似で、閉鎖中に実際に描画されるかまでは見ない。開放中だけ使う文言（`_closed` 版がある）などは台帳の理由欄で吸収する。

使い方（リポジトリルートで）:
    python3 docs/features/early_release/scripts/scope_out_mentions.py           # 言及の一覧（参照元つき）
    python3 docs/features/early_release/scripts/scope_out_mentions.py --check   # 凍結台帳と完全一致しなければ非 0
    python3 docs/features/early_release/scripts/scope_out_mentions.py --write   # 台帳を再生成（既存行の理由は保つ）

標準ライブラリのみ。出力は UTF-8・LF。
"""
import itertools
import json
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import extract_screen_api_deps as deps  # noqa: E402
import scope_in_closed_links as scl  # noqa: E402

ROOT = deps.ROOT
LEDGER = os.path.join(ROOT, "docs/features/early_release/scope-out-mentions.tsv")
REGEN = "python3 docs/features/early_release/scripts/scope_out_mentions.py --write"

FE_REL = "frontend/app"
JA_REL = "frontend/app/locales/ja"
SCOPE_IN_ROUTES_REL = "docs/features/early_release/scope-in-routes.txt"
SCOPE_OUT_ROUTES_REL = "docs/features/early_release/scope-out-routes.txt"
SCOPE_IN_REL = "docs/features/early_release/scope-in.txt"
WIDGETS_REL = "frontend/app/utils/extendedScopeWidgets.ts"
APP_REL = "backend/src/main/java/com/mannschaft/app"
MIGRATION_REL = "backend/src/main/resources/db/migration"
MODULE_SCOPE_REL = APP_REL + "/template/ModuleExtendedScope.java"
PERMISSION_SCOPE_REL = APP_REL + "/role/PermissionExtendedScope.java"
NOTIFICATION_TYPE_REL = APP_REL + "/notification/NotificationType.java"
WIDGET_KEY_REL = APP_REL + "/dashboard/WidgetKey.java"
FEATURE_DISPLAY_REL = APP_REL + "/template/FeatureDisplayCatalog.java"

KIND_TEXT = "文言"
KIND_DYNAMIC = "動的キー"
KIND_MARK = "BE印漏れ"
KIND_PERMISSION_REF = "権限名参照"
KIND_STALE_RULE = "展開規則の陳腐化"  # 台帳には載せない（規則を消すまで赤）
KINDS = (KIND_TEXT, KIND_DYNAMIC, KIND_MARK, KIND_PERMISSION_REF)

# ---------------------------------------------------------------------------------------------
# 範囲外の語
# ---------------------------------------------------------------------------------------------

# 語 → 範囲外の機能（scope-in.txt に載らないパッケージ・scope-out-routes.txt のルート）。
# 陣立て書 AC-10（試合・有料・プラン・料金・契約）と AC-11（予約・店舗）を含む。並び順が「内容」列の順になる。
# 「ファイル」はファイル共有（filesharing）を指す複合語に限る（添付ファイルは範囲内の files パッケージ。AC-10 のガイドの
# 「ファイル」は T5 の試験 ScopeGuideContent.closure.spec.ts が見る）。
WORDS = {
    "試合": "match", "大会": "tournament", "トーナメント": "tournament", "リーグ": "league-transfers", "移籍": "league-transfers",
    "ファイル共有": "filesharing", "共有ファイル": "filesharing", "ファイルを共有": "filesharing", "ファイル管理": "filesharing",
    "マイファイル": "filesharing",
    "有料": "billing", "プラン": "billing", "料金": "billing", "契約": "billing", "課金": "billing", "請求": "billing",
    "サブスク": "billing", "決済": "payment", "支払": "payment", "領収書": "receipt",
    "予約": "reservation", "店舗": "reservation",
    "シフト": "shift", "時給": "shift", "当番": "duties",
    "求人": "jobmatching", "募集": "recruitment",
    "駐車": "parking", "カルテ": "chart", "設備": "equipment", "備品": "equipment", "施設": "facilities",
    "委員会": "committee", "予算": "budget", "ポイントカード": "pointcard", "マーケット": "market", "フリマ": "market",
    "ワークフロー": "workflow", "インシデント": "incident", "時間割": "timetable", "広告": "advertising",
    "ダイレクトメール": "directmail", "サイネージ": "signage", "翻訳": "translation", "ナレッジ": "knowledgebase",
    "修繕": "repairplan", "物件": "property", "住民": "resident", "チケット": "ticket",
    "電子印鑑": "seal",
}
# 語を含むが範囲内の機能を指す複合語（数える前に取り除く）。
#   予約投稿・予約配信・予約送信・予約公開・予約日時: タイムライン・ブログ・お知らせの公開時刻の指定（範囲内）
#   予約語・予約済み: スラッグの使用禁止語（予約機能ではない）
#   出欠募集: 予定の出欠の回収（範囲内の schedule。募集機能 recruitment ではない）
#   解決済: 「決済」の誤検出（解・決済 ではなく 解決・済）
WORD_EXCLUSIONS = ("予約投稿", "予約配信", "予約送信", "予約公開", "予約日時", "予約語", "予約済み", "出欠募集", "解決済")
# 採らなかった語（範囲内の機能と区別できない）: 申請（参加申請は範囲内）・イベント（予定の総称）・フォーム（入力欄）・
# 家族（CareLink は範囲内）・分析・振り返り（行動メモの振り返りは範囲内）・スキル（入力の一般語）・
# 押印（回覧板の押印は範囲内）・ファイル単独（添付ファイルは範囲内）。


def words_in(text):
    for x in WORD_EXCLUSIONS:
        text = text.replace(x, "")
    return [w for w in WORDS if w in text]


# BE の分類表の識別子（slug・権限名・enum 定数）に含まれていれば範囲外を疑う語（`_` `-` `.` 区切りの語単位で照合）。
OUT_TOKENS = {
    "RESERVATION", "RESERVATIONS", "RECRUITMENT", "RECRUITMENTS", "SHIFT", "SHIFTS", "MATCH", "MATCHES", "TOURNAMENT",
    "TOURNAMENTS", "PAYMENT", "PAYMENTS", "BILLING", "FILE", "FILES", "PARKING", "CHART", "CHARTS", "EQUIPMENT", "BUDGET",
    "COMMITTEE", "COMMITTEES", "TIMETABLE", "CORKBOARD", "REFLECTION", "VILLAGE", "RANCH", "MARKET", "WORKFLOW",
    "WORKFLOWS", "INCIDENT", "INCIDENTS", "SEAL", "SIGNAGE", "TICKET", "RECEIPT", "RECEIPTS", "LOYALTY", "RESIDENT",
    "RESIDENTS", "RESIDENCE", "PROPERTY", "ADS", "SUCCESSION", "DIVISION", "LEAGUE", "FACILITIES", "JOBS", "PERK",
}


def out_tokens(name):
    return sorted({t for t in re.split(r"[_.\-]", name.upper()) if t in OUT_TOKENS})


# ---------------------------------------------------------------------------------------------
# 展開規則の表
# ---------------------------------------------------------------------------------------------

class Values:
    """値の一覧で展開する。"""

    def __init__(self, *values):
        self.values = values

    def resolve(self, cat):
        return list(self.values)


class Catalog:
    """BE の分類表の範囲内の値で展開する（閉鎖中に BE がその一覧から範囲外を除くもの）。"""

    def __init__(self, name, dots_to_underscores=False):
        self.name = name
        self.dots_to_underscores = dots_to_underscores

    def resolve(self, cat):
        values = sorted(cat[self.name]["in"])
        return [v.replace(".", "_") for v in values] if self.dots_to_underscores else values


# (frontend/app からのファイル, ${} の式) → 値の出所。式は空白を除いて書く。
EXPANSION_RULES = {
    # ガイド（陣立て書 §7「T9 の方法」の scopeGuide.${scopeKey}.*）。scopeKey は scopeType から team／organization を選ぶ computed
    ("components/ScopeGuideContent.vue", "scopeKey"): Values("team", "organization"),
    ("components/ScopeGuideContent.vue", "scopeKey.value"): Values("team", "organization"),
    # 既定権限（memberPermissions.permissions.${name}・scopeGuide.setup.${name}）。閉鎖中の GET は範囲内の 2 件だけ（T3a）
    ("components/MemberPermissionSetupDialog.vue", "permission.name"): Catalog("permission"),
    ("pages/admin/member-permissions.vue", "name"): Catalog("permission"),
    # 権限カタログ・権限グループの名前。閉鎖中は BE が範囲外の名前を出さない（T3b）。キーは `.` を `_` に替える
    ("utils/permissionLabel.ts", "permissionKey(code)"): Catalog("permission", dots_to_underscores=True),
    # モジュールの訳。閉鎖中は BE が範囲外のモジュールを一覧から除く（T1）。field は 'name' | 'description'
    ("composables/useModuleCatalogI18n.ts", "item.slug"): Catalog("module"),
    ("composables/useModuleCatalogI18n.ts", "field"): Values("name", "description"),
}

# ---------------------------------------------------------------------------------------------
# ja の訳
# ---------------------------------------------------------------------------------------------


def load_messages(root):
    """ja の全ロケールファイルを平らにした {キー: 訳}（ファイル間で名前空間を共有する）。.ts は export default の JSON。"""
    ja = os.path.join(root, JA_REL)
    msgs = {}

    def flat(d, prefix):
        for k, v in d.items():
            key = prefix + k
            if isinstance(v, dict):
                flat(v, key + ".")
            else:
                msgs[key] = v if isinstance(v, str) else json.dumps(v, ensure_ascii=False)

    for name in sorted(os.listdir(ja)):
        if not (name.endswith(".json") or name.endswith(".ts")):
            continue
        with open(os.path.join(ja, name), encoding="utf-8-sig") as f:
            text = f.read()
        if name.endswith(".ts"):
            text = re.sub(r"^\s*export\s+default\s*", "", text).rstrip().rstrip(";")
        try:
            flat(json.loads(text), "")
        except ValueError as e:
            raise SystemExit(f"ja のロケールファイルを読めない: {name}: {e}")
    return msgs


# ---------------------------------------------------------------------------------------------
# FE: キーの参照
# ---------------------------------------------------------------------------------------------

T_CALLS = {"t", "$t", "te", "tm", "tc", "rt"}
CALL_BEFORE_RE = re.compile(r"([A-Za-z_$][\w$.]*)\s*(?:<[^<>()]*>)?\s*\(\s*$")
PH_RE = re.compile(r"\x00([^\x01]*)\x01")
MUSTACHE_RE = re.compile(r"\{\{(.*?)\}\}", re.S)
KEY_HEAD_RE = re.compile(r"^[A-Za-z_][\w-]*\.")


def call_before(masked, start):
    """masked[start] の文字列がある関数呼び出しの第 1 引数なら、その関数名（`a.b.t` は末尾の `t`）。"""
    m = CALL_BEFORE_RE.search(masked[max(0, start - 200):start])
    return m.group(1).split(".")[-1] if m else None


def segments(sf):
    """ファイルのコード片 [(本文, 静的属性値か)]。.ts は全体、.vue はスクリプト・テンプレートの束縛属性と {{ }}・静的属性値。"""
    if not sf.is_vue:
        return [(sf.text, False)]
    out = [(body, False) for _off, body in sf.scripts]
    tpl = sf.template
    for tm in scl.TAG_OPEN_RE.finditer(tpl):
        for am in scl.ATTR_RE.finditer(tm.group(2)):
            val = am.group(2) if am.group(2) is not None else am.group(3)
            if val is None:
                continue
            out.append((val, not am.group(1).startswith((":", "@", "v-", "#"))))
    masked_tags = scl.TAG_OPEN_RE.sub(lambda m: " " * len(m.group(0)), tpl)
    out += [(m.group(1), False) for m in MUSTACHE_RE.finditer(masked_tags)]
    return out


def file_literals(sf):
    """[(値, 呼び出し名)]。静的な属性値は呼び出し名 None の値として返す。"""
    out = []
    for code, static_attr in segments(sf):
        if static_attr:
            out.append((code, None))
            continue
        masked, lits = deps.lex(code)
        for s, _e, v in lits:
            out.append((v, call_before(masked, s)))
    return out


def function_params(sf):
    """名前付き関数の第 1 引数 → 関数名の集合（`function f(x` / `const f = (x` / `const f = x =>`）。"""
    text = "\n".join(body for _off, body in sf.scripts) if sf.is_vue else sf.text
    params = {}
    for rx in (r"\bfunction\s+([A-Za-z_$][\w$]*)\s*(?:<[^<>()]*>)?\(\s*([A-Za-z_$][\w$]*)",
               r"\b(?:const|let)\s+([A-Za-z_$][\w$]*)\s*(?::[^=\n]{0,80})?=\s*(?:async\s*)?\(\s*([A-Za-z_$][\w$]*)",
               r"\b(?:const|let)\s+([A-Za-z_$][\w$]*)\s*=\s*(?:async\s+)?([A-Za-z_$][\w$]*)\s*=>"):
        for m in re.finditer(rx, text):
            params.setdefault(m.group(2), set()).add(m.group(1))
    return params


def as_pattern(v):
    """テンプレート文字列の値を照合用の型にする（${} を * に）。"""
    return PH_RE.sub("*", v)


def pattern_regex(pat):
    return re.compile("^" + re.escape(pat).replace(r"\*", "[^.]*") + "$")


class Ctx:
    def __init__(self, msgs, catalogs, rules):
        self.msgs = msgs
        self.catalogs = catalogs
        self.rules = rules
        self.used_rules = set()
        self.by_top = {}
        for k in sorted(msgs):
            self.by_top.setdefault(k.split(".")[0], []).append(k)

    def match(self, pat, subtree=False):
        """照合の型 pat（* は `.` を含まない任意の文字列）に当たる実在のキー。subtree は tm() の部分木（pat の下の全キー）も含む。"""
        top = pat.split(".")[0]
        if "*" in top or top not in self.by_top:
            return []
        body = re.escape(pat).replace(r"\*", "[^.]*")
        rx = re.compile("^" + body + "$")
        sub = re.compile("^" + body + r"\.") if subtree else None
        return [k for k in self.by_top[top] if rx.match(k) or (sub is not None and sub.match(k))]


def expand_template(v, rel, sf_params, call_args, ctx):
    """テンプレート文字列 v の展開。[照合の型] か、先頭が解けなければ None。"""
    parts = re.split(r"(\x00[^\x01]*\x01)", v)
    alts = []
    for i, part in enumerate(p for p in parts if p != ""):
        if not part.startswith("\x00"):
            alts.append([part])
            continue
        expr = re.sub(r"\s+", "", part[1:-1])
        rule = ctx.rules.get((rel, expr))
        if rule is not None:
            ctx.used_rules.add((rel, expr))
            alts.append(rule.resolve(ctx.catalogs))
            continue
        values = []
        for fn in sorted(sf_params.get(expr, ())):
            values += [as_pattern(x) for x in call_args.get(fn, ())]
        if values:
            alts.append(sorted(set(values)))
        elif i == 0:
            return None
        else:
            alts.append(["*"])
    combos = list(itertools.product(*alts))
    if len(combos) > 2000:
        raise SystemExit(f"動的キーの展開が多すぎる（{len(combos)} 通り）: {rel} {display(v)}。展開規則を見直すこと")
    return sorted({"".join(c) for c in combos})


def display(v):
    return v.replace("\x00", "${").replace("\x01", "}")


def scan_fe(root, ctx):
    """({キー: 参照する到達ファイルの集合}, {(ファイル, テンプレート): 件数})。"""
    fe = os.path.normpath(os.path.join(root, FE_REL))
    files = scl.load_files(fe)
    widgets = os.path.join(root, WIDGETS_REL)
    skip = scl.widget_files(fe, scl._read(root, WIDGETS_REL)) if os.path.isfile(widgets) else set()
    entries = scl.entry_files(fe, scl._read(root, SCOPE_IN_ROUTES_REL))
    refs, dynamic = {}, {}
    for p in sorted(scl.reached_files(fe, files, entries, skip)):
        sf = files[p]
        rel = os.path.relpath(p, fe).replace(os.sep, "/")
        lits = file_literals(sf)
        params = function_params(sf)
        call_args = {}
        for v, call in lits:
            if call:
                call_args.setdefault(call, []).append(v)
        keys = set()
        for v, call in lits:
            subtree = call == "tm"
            if "\x00" not in v:
                # `.` を含まない 1 語の文字列（'empty' など）は一般語と区別できないので数えない
                keys.update(ctx.match(v, subtree=subtree) if KEY_HEAD_RE.match(v) else [])
                continue
            pats = expand_template(v, rel, params, call_args, ctx)
            if pats is None:
                if call in T_CALLS:
                    k = (rel, display(v))
                    dynamic[k] = dynamic.get(k, 0) + 1
                continue
            for pat in pats:
                if "." in pat:
                    keys.update(ctx.match(pat, subtree=subtree))
        for k in keys:
            refs.setdefault(k, set()).add(rel)
    return refs, dynamic


# ---------------------------------------------------------------------------------------------
# BE: 分類表
# ---------------------------------------------------------------------------------------------

JAVA_COMMENT_RE = re.compile(r"/\*.*?\*/|//[^\n]*", re.S)
JAVA_STRING_RE = re.compile(r'"((?:[^"\\\n]|\\.)*)"')


def read_rel(root, rel):
    path = os.path.join(root, rel)
    if not os.path.isfile(path):
        raise SystemExit(f"BE の分類表を読めない: {rel}（移動・改名したら scope_out_mentions.py も直すこと）")
    with open(path, encoding="utf-8") as f:
        return f.read()


def java_decl(text, name, rel):
    """`name =` から `;` までの宣言（コメントを除く。文字列の中の `;` では切らない）。"""
    code = JAVA_COMMENT_RE.sub("", text)
    masked, _ = deps.lex(code)
    m = re.search(r"\b%s\s*=" % re.escape(name), masked)
    if not m:
        raise SystemExit(f"BE の分類表に {name} が無い: {rel}")
    end = masked.find(";", m.end())
    return code[m.end():end]


def java_strings(text, name, rel, keys_only=False):
    """宣言の文字列リテラル。keys_only は Map.entry("k", ..) / Map.of("k", "v", ..) のキーだけ。"""
    decl = java_decl(text, name, rel)
    if keys_only:
        entries = re.findall(r'Map\.entry\(\s*"((?:[^"\\]|\\.)*)"', decl)
        if entries:
            return set(entries)
        return set(JAVA_STRING_RE.findall(decl)[0::2])
    return set(JAVA_STRING_RE.findall(decl))


def java_idents(text, name, rel):
    """宣言の中の enum 定数（EnumSet.of(A, B) / Map.entry(A, "x")）。"""
    decl = JAVA_STRING_RE.sub("", java_decl(text, name, rel))
    return {x for x in re.findall(r"\b([A-Z][A-Z0-9_]+)\b", decl)}


def enum_constants(text):
    """enum の定数（本体の先頭から最初の `;` まで。引数の括弧の中身は除く）。"""
    masked, _ = deps.lex(JAVA_COMMENT_RE.sub("", text))
    body = masked[masked.index("{", masked.index("enum ")) + 1:]
    flat, depth = [], 0
    for ch in body:
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
        elif depth == 0:
            if ch == ";":
                break
            flat.append(ch)
    return [x.strip() for x in "".join(flat).split(",") if re.fullmatch(r"\s*[A-Z][A-Z0-9_]*\s*", x)]


SQL_INSERT_RE = re.compile(r"INSERT\s+(?:IGNORE\s+)?INTO\s+`?(\w+)`?\s*\(([^)]*)\)\s*(VALUES|SELECT)\b\s*", re.I)
SQL_SELECT_END_RE = re.compile(r"\b(?:FROM|WHERE|UNION|ON\s+DUPLICATE)\b|;", re.I)


def sql_tuples(text, start):
    """VALUES の後ろの (..), (..) をセミコロンまで読む。各タプルは値（文字列は中身、それ以外は素の字句）の一覧。"""
    out, i, n = [], start, len(text)
    while i < n:
        while i < n and text[i] in " \t\r\n,":
            i += 1
        if i < n and text[i] == "-" and text.startswith("--", i):
            i = text.find("\n", i)
            i = n if i < 0 else i
            continue
        if i >= n or text[i] != "(":
            break
        vals, cur, depth, i = [], "", 0, i + 1
        while i < n:
            ch = text[i]
            if ch == "'":
                j, buf = i + 1, []
                while j < n:
                    if text[j] == "'" and j + 1 < n and text[j + 1] == "'":
                        buf.append("'")
                        j += 2
                        continue
                    if text[j] == "\\" and j + 1 < n:
                        buf.append(text[j + 1])
                        j += 2
                        continue
                    if text[j] == "'":
                        break
                    buf.append(text[j])
                    j += 1
                cur = "\x02" + "".join(buf)
                i = j + 1
                continue
            if ch == "(":
                depth += 1
            elif ch == ")":
                if depth == 0:
                    vals.append(cur.strip())
                    i += 1
                    break
                depth -= 1
            elif ch == "," and depth == 0:
                vals.append(cur.strip())
                cur = ""
                i += 1
                continue
            if not cur.startswith("\x02"):
                cur += ch
            i += 1
        out.append([v[1:] if v.startswith("\x02") else v for v in vals])
    return out


def migration_column(root, table, column):
    """Flyway の migration の `INSERT INTO table (..) VALUES` の column の値の集合。"""
    d = os.path.join(root, MIGRATION_REL)
    values = set()
    for name in sorted(os.listdir(d)):
        if not name.endswith(".sql"):
            continue
        with open(os.path.join(d, name), encoding="utf-8") as f:
            text = f.read()
        for m in SQL_INSERT_RE.finditer(text):
            if m.group(1).lower() != table:
                continue
            cols = [c.strip().strip("`").lower() for c in m.group(2).split(",")]
            if column not in cols:
                continue
            idx = cols.index(column)
            if m.group(3).upper() == "VALUES":
                tuples = sql_tuples(text, m.end())
            else:
                # INSERT .. SELECT 'a', 'b' FROM DUAL WHERE NOT EXISTS (..) の選択リスト（1 行）
                masked, _ = deps.lex(text[m.end():])
                masked = masked.replace("'", " ")
                end = SQL_SELECT_END_RE.search(masked)
                tuples = sql_tuples("(" + text[m.end():m.end() + (end.start() if end else len(masked))] + ")", 0)
            for t in tuples:
                if idx < len(t):
                    values.add(t[idx])
    return values


def parse_routes(root, rel):
    with open(os.path.join(root, rel), encoding="utf-8") as f:
        return {line.split("#")[0].split()[0] for line in f if line.split("#")[0].strip()}


def load_catalogs(root):
    """{名前: {"in": 範囲内, "out": 範囲外, "all": 正本の全数（無ければ None）}}。"""
    mod = read_rel(root, MODULE_SCOPE_REL)
    perm = read_rel(root, PERMISSION_SCOPE_REL)
    notif = read_rel(root, NOTIFICATION_TYPE_REL)
    widget = read_rel(root, WIDGET_KEY_REL)
    cats = {
        "module": dict(rel=MODULE_SCOPE_REL, label="ModuleExtendedScope",
                       **{"in": java_strings(mod, "IN_SCOPE", MODULE_SCOPE_REL, keys_only=True),
                          "out": java_strings(mod, "OUT_OF_SCOPE", MODULE_SCOPE_REL, keys_only=True),
                          "all": migration_column(root, "module_definitions", "slug")}),
        "permission": dict(rel=PERMISSION_SCOPE_REL, label="PermissionExtendedScope",
                           **{"in": java_strings(perm, "IN_SCOPE", PERMISSION_SCOPE_REL),
                              "out": java_strings(perm, "OUT_OF_SCOPE", PERMISSION_SCOPE_REL),
                              "all": migration_column(root, "permissions", "name")}),
    }
    consts = enum_constants(notif)
    out = java_idents(notif, "EXTENDED_SCOPE", NOTIFICATION_TYPE_REL)
    cats["notification"] = dict(rel=NOTIFICATION_TYPE_REL, label="NotificationType",
                                **{"in": set(consts) - out, "out": out, "all": set(consts)})
    cats["widget"] = dict(rel=WIDGET_KEY_REL, label="WidgetKey",
                          **{"in": java_idents(widget, "IN_SCOPE_PACKAGE", WIDGET_KEY_REL),
                             "out": java_idents(widget, "EXTENDED_SCOPE_PACKAGE", WIDGET_KEY_REL),
                             "all": set(enum_constants(widget))})
    return cats


def feature_display_marks(root):
    """FeatureDisplayCatalog の機能キーの実ルートの分類と印の食い違い [(対象, 内容)]。"""
    text = read_rel(root, FEATURE_DISPLAY_REL)
    rel = FEATURE_DISPLAY_REL
    common = java_strings(text, "COMMON", rel)
    in_routes = parse_routes(root, SCOPE_IN_ROUTES_REL)
    out_routes = parse_routes(root, SCOPE_OUT_ROUTES_REL)
    found = []
    for scope, prefix, keys_name, ext_name, routeless_name in (
            ("TEAM", "/teams/*/", "TEAM", "EXTENDED_TEAM", None),
            ("ORGANIZATION", "/organizations/*/", "ORGANIZATION", "EXTENDED_ORGANIZATION", "ROUTELESS_ORGANIZATION")):
        keys = java_strings(text, keys_name, rel)
        if "COMMON.stream()" in java_decl(text, keys_name, rel):
            keys |= common
        extended = java_strings(text, ext_name, rel)
        routeless = java_strings(text, routeless_name, rel, keys_only=True) if routeless_name else set()
        for key in sorted(keys | extended):
            route = prefix + ("settings/billing" if key == "billing" else key)
            target = f"FeatureDisplayCatalog {scope}:{key}"
            if key not in keys:
                found.append((target, "範囲外の印があるが機能キーに無い"))
            elif key in routeless:
                if key in extended:
                    found.append((target, "専用ルートの無いキーに範囲外の印"))
            elif route in out_routes and key not in extended:
                found.append((target, f"実ルート {route} は範囲外なのに範囲外の印が無い"))
            elif route in in_routes and key in extended:
                found.append((target, f"実ルート {route} は範囲内なのに範囲外の印がある"))
            elif route not in in_routes and route not in out_routes:
                found.append((target, f"実ルート {route} がどちらの一覧にも無い（専用ルートの無いキーなら理由を書く）"))
    return found


def catalog_marks(cats):
    """分類表の印の漏れ [(対象, 内容)]。"""
    found = []
    for name in ("module", "permission", "notification", "widget"):
        c = cats[name]
        for x in sorted(c["in"] & c["out"]):
            found.append((f"{c['label']} {x}", "範囲内と範囲外の両方に印"))
        if c["all"] is not None:
            for x in sorted(c["all"] - c["in"] - c["out"]):
                found.append((f"{c['label']} {x}", "範囲内・範囲外のどちらにも無い"))
            for x in sorted((c["in"] | c["out"]) - c["all"]):
                if name in ("notification", "widget"):
                    found.append((f"{c['label']} {x}", "分類表にあるが定数に無い"))
        for x in sorted(c["in"] - c["out"]):
            toks = out_tokens(x)
            if toks:
                found.append((f"{c['label']} {x}", "範囲内の印で名前に範囲外の語 " + "・".join(toks)))
    return found


def permission_refs(root, cats):
    """範囲内パッケージの main ソースが文字列で参照する範囲外の権限名（S5d と同じ走査）。["ファイル: 権限名"]。"""
    with open(os.path.join(root, SCOPE_IN_REL), encoding="utf-8") as f:
        lines = [line.split("#")[0].strip().split()[0] for line in f if line.split("#")[0].strip()]
    packages = {x for x in lines if "/" not in x}
    singles = {x for x in lines if "/" in x}
    app = os.path.join(root, APP_REL)
    table_itself = os.path.relpath(os.path.join(root, PERMISSION_SCOPE_REL), app).replace(os.sep, "/")
    out_names = cats["permission"]["out"]
    found = []
    for dp, _ds, fs in os.walk(app):
        for f in fs:
            if not f.endswith(".java"):
                continue
            rel = os.path.relpath(os.path.join(dp, f), app).replace(os.sep, "/")
            top = rel.split("/")[0] if "/" in rel else ""
            if rel == table_itself or not (top in packages or rel in singles):
                continue
            with open(os.path.join(dp, f), encoding="utf-8") as fh:
                code = JAVA_COMMENT_RE.sub("", fh.read())
            for name in sorted({s for s in JAVA_STRING_RE.findall(code) if s in out_names}):
                found.append(f"{rel}: {name}")
    return sorted(found)


# ---------------------------------------------------------------------------------------------
# 走査
# ---------------------------------------------------------------------------------------------


def scan(root=ROOT, rules=None):
    """{(種別, 対象): {"content": 内容, "count": 件数, "refs": 参照元}}。"""
    rules = EXPANSION_RULES if rules is None else rules
    cats = load_catalogs(root)
    ctx = Ctx(load_messages(root), cats, rules)
    refs, dynamic = scan_fe(root, ctx)
    found = {}
    for key in sorted(refs):
        ws = words_in(ctx.msgs[key])
        if ws:
            found[(KIND_TEXT, key)] = dict(content="・".join(ws), count=len(refs[key]), refs=sorted(refs[key]))
    for (rel, tpl), n in sorted(dynamic.items()):
        found[(KIND_DYNAMIC, f"{rel} {tpl}")] = dict(content="展開できない", count=n, refs=[rel])
    for target, content in catalog_marks(cats) + feature_display_marks(root):
        found[(KIND_MARK, target)] = dict(content=content, count=1, refs=[])
    for ref in permission_refs(root, cats):
        found[(KIND_PERMISSION_REF, ref)] = dict(content="範囲外の権限名", count=1, refs=[])
    for rel, expr in sorted(set(rules) - ctx.used_rules):
        found[(KIND_STALE_RULE, f"{rel} ${{{expr}}}")] = dict(content="展開規則が使われていない", count=1, refs=[])
    return found


# ---------------------------------------------------------------------------------------------
# 凍結台帳
# ---------------------------------------------------------------------------------------------

LEDGER_HEADER = """# 範囲外の機能への言及の凍結台帳（戦役 CMP-261201-2347・陣 A4-7 T9・試験 S16・受け入れ条件 AC-14）。
#
# 番人: docs/features/early_release/scripts/scope_out_mentions.py --check（PR 軽量検査）。現状をそのまま写した台帳で、
# 台帳に無い言及（新しい行・内容や件数の増減）と、台帳にあるのに実体が無い行（陳腐化）はどちらも赤。上限・基準線で緩めない。
# 種別: 文言（範囲内ページから届く i18n キーの ja の訳に範囲外の語。件数は参照する到達ファイル数）／動的キー（展開できない
#   テンプレートのキー。件数は出現数）／BE印漏れ（BE の分類表の印の漏れ）／権限名参照（範囲内パッケージが参照する範囲外の
#   権限名。S5d PermissionExtendedScopeUsageGuardTest#FROZEN と同じ走査）。
# 言及を直したら行を消す。新しい言及を足すなら、閉鎖中に出ない理由（_closed 版・出し分け・BE の絞り込み）を理由欄に書く。
# 再生成（既存行の理由は保つ。新しい行は既定の理由が入るので必ず書き直す）:
#   python3 docs/features/early_release/scripts/scope_out_mentions.py --write
# 照合キーは (種別, 対象)。理由欄は空にできない。
"""
COLUMNS = "種別\t対象\t内容\t件数\t理由"


def parse_ledger(text):
    """台帳の本文 → {(種別, 対象): (内容, 件数, 理由)}。"""
    rows = {}
    for raw in text.split("\n"):
        if not raw or raw.startswith("#") or raw == COLUMNS:
            continue
        cols = raw.split("\t")
        if len(cols) != 5:
            raise SystemExit(f"凍結台帳の列数が 5 でない: {raw!r}")
        kind, target, content, count, reason = cols
        if kind not in KINDS:
            raise SystemExit(f"凍結台帳の種別が不明: {raw!r}")
        if not reason.strip():
            raise SystemExit(f"凍結台帳の理由が空: {raw!r}")
        if (kind, target) in rows:
            raise SystemExit(f"凍結台帳に同じ (種別, 対象) が 2 行ある: {(kind, target)}")
        rows[(kind, target)] = (content, int(count), reason)
    return rows


def read_ledger(path):
    if not os.path.isfile(path):
        return {}
    with open(path, encoding="utf-8") as f:
        return parse_ledger(f.read())


def desc(content, count):
    return f"{content} / {count}"


def check(found, ledger):
    """(台帳に無い・内容か件数が違う行, 台帳にあるのに実体が無い行)。各要素は (種別, 対象, 実体, 台帳)。"""
    new, stale = [], []
    for k in sorted(set(found) | set(ledger)):
        have = desc(found[k]["content"], found[k]["count"]) if k in found else None
        want = desc(ledger[k][0], ledger[k][1]) if k in ledger else None
        if have == want:
            continue
        if have is None:
            stale.append((k[0], k[1], "（無し）", want))
        else:
            new.append((k[0], k[1], have, want or "（無し）"))
    return new, stale


def describe(new, stale):
    out = []
    for kind, target, have, want in new:
        out.append(f"新規・変化（台帳に無い）: {kind}\t{target}\t実体 {have} / 台帳 {want}")
    for kind, target, have, want in stale:
        out.append(f"陳腐化（台帳の行を消す）: {kind}\t{target}\t台帳 {want}")
    return out


# 名前空間ごとの既定の理由（--write が新しい行に入れる。行ごとに確かめて書き直すこと）。
OUT_NAMESPACES = {
    "payment", "billing", "match", "shift", "tournament", "tournamentFee", "reservation", "advertising", "chartRecord",
    "teamShiftSettings", "notificationCredit", "checkinLocationManager", "receipt", "parking", "equipment",
}


def default_reason(kind, target, msgs_keys=frozenset()):
    if kind == KIND_TEXT:
        if target + "_closed" in msgs_keys:
            return f"開放中だけ使う文言（閉鎖中は {target}_closed を引く）"
        if target.split(".")[0] in OUT_NAMESPACES:
            return "要確認: 範囲外機能の名前空間の文言（範囲内からの到達は部品名・自動 import の近似。閉鎖中の描画は未確認）"
        if target.startswith("landing."):
            return "要確認: 公開 LP の機能紹介（閉鎖中の出し分けは未確認）"
        return "要確認: 範囲内の画面に範囲外の語が出うる（閉鎖中の描画は未確認）"
    if kind == KIND_DYNAMIC:
        return "要確認: 先頭の変数が解けない動的キー（展開規則を足すか、展開できない理由を書く）"
    if kind == KIND_MARK:
        return "要確認: BE の分類表の印を確かめる"
    return "要確認: 範囲内での参照の実効を確かめる（S5d の凍結表と同じ）"


def render_ledger(found, ledger, msgs_keys=frozenset()):
    stale_rules = [t for (k, t) in found if k == KIND_STALE_RULE]
    if stale_rules:
        raise SystemExit("使われていない展開規則がある（EXPANSION_RULES から消すこと）: " + ", ".join(stale_rules))
    lines = [LEDGER_HEADER.rstrip("\n"), COLUMNS]
    order = {k: i for i, k in enumerate(KINDS)}
    for (kind, target) in sorted(found, key=lambda k: (order[k[0]], k[1])):
        row = found[(kind, target)]
        reason = ledger[(kind, target)][2] if (kind, target) in ledger else default_reason(kind, target, msgs_keys)
        for v in (target, row["content"]):
            if "\t" in v or "\n" in v:
                raise SystemExit(f"タブ・改行を含む（台帳に載せられない）: {v!r}")
        lines.append(f"{kind}\t{target}\t{row['content']}\t{row['count']}\t{reason}")
    return "\n".join(lines) + "\n"


def write_ledger(path, found, ledger, msgs_keys=frozenset()):
    text = render_ledger(found, ledger, msgs_keys)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)


def main(argv):
    out = open(sys.stdout.fileno(), "w", encoding="utf-8", newline="\n", closefd=False)
    found = scan(ROOT)
    if "--check" in argv:
        new, stale = check(found, read_ledger(LEDGER))
        if new or stale:
            out.write("scope-out-mentions.tsv が現在の言及と一致しない。\n"
                      "範囲外の語は閉鎖中に出さないこと（_closed 版・出し分け・BE の絞り込み）。"
                      f"直した行は台帳から消すこと（再生成: {REGEN}。新しい行の理由は書き直す）。\n")
            out.write("\n".join(describe(new, stale)) + "\n")
            out.flush()
            return 1
        counts = {}
        for kind, _t in found:
            counts[kind] = counts.get(kind, 0) + 1
        summary = "・".join(f"{k} {counts.get(k, 0)}" for k in KINDS)
        out.write(f"OK: 範囲外の言及 {len(found)} 行（{summary}）は凍結台帳と一致\n")
        out.flush()
        return 0
    if "--write" in argv:
        write_ledger(LEDGER, found, read_ledger(LEDGER), frozenset(load_messages(ROOT)))
        out.write(f"書き出し: {os.path.relpath(LEDGER, ROOT)}（{len(found)} 行）\n")
        out.flush()
        return 0
    for (kind, target), row in sorted(found.items()):
        refs = ", ".join(row["refs"][:5]) + (" ほか" if len(row["refs"]) > 5 else "")
        out.write(f"{kind}\t{target}\t{row['content']}\t{row['count']}\t{refs}\n")
    out.write(f"# 計 {len(found)} 行\n")
    out.flush()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
