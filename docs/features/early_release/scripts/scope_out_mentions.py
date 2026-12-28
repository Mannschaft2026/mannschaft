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
import collections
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
#
# 鍵を集める経路の棚卸し（どの経路も「展開した」か「動的キーとして台帳へ送った」かのどちらかになる。黙って捨てない）:
#   翻訳関数の呼び出し（t / $t / te / tm / tc / rt、`i18n.t` などの末尾が翻訳関数の名前のもの、`const { t: x } = useI18n()`
#     の別名、`.t` を代入した変数、型が Translate / ComposerTranslation の引数）の第 1 引数の式を resolve_text で解く。
#     解けたら照合し、解けなければ動的キーとして台帳へ送る。
#   i18n-t の keypath: 静的な値は翻訳関数の 1 語のキーと同じ扱い、束縛した値は第 1 引数の式と同じ扱い。
#   式の形: 文字列（1 語も可）・テンプレート文字列・`+` の連結・三項演算子の枝・`??` `||` の両辺・`computed(() => 式)`・
#     `as` の型注釈・`.value`・`!`。変数は (1) 展開規則の表、(2) 同じファイルの名前付き関数の第 1 引数なら全ての呼び出しの引数
#     （呼び出しの引数が 1 件でも解けない、関数を値として渡している、export している、のいずれかなら解けない）、
#     (3) 同じファイルの束縛（const / let / var と再代入。1 つでも解けなければ解けない）、(4) `x.prop` は同じファイルの
#     オブジェクトの `prop:` の値（1 つでも解けなければ解けない。型注釈の `prop: string` は除く）で解く。
#     先頭の変数が解けなければ全体が解けない（動的キー）。先頭以外の変数が解けなければ任意の文字列（`.` を含む）に展開する。
#   翻訳関数に渡さない文字列: `.` を含み実在のキーに一致すれば数える（対応表の labelKey など）。1 語・実在しないもの・
#     先頭が解けないテンプレートは数えない（その値が翻訳関数に届くなら、届いた先の呼び出しで解くか台帳へ送る）。
#   照合: 解けた型の `*` は `.` を含む任意の文字列。tm() は型の下の部分木も含む。

T_CALLS = {"t", "$t", "te", "$te", "tm", "$tm", "tc", "$tc", "rt", "$rt"}
CALL_RE = re.compile(r"(?<![\w$])([A-Za-z_$][\w$]*)\s*(?:<[^<>()]*>)?\s*(?:\?\.\s*)?\(")
SUBTREE_CALLS = {"tm"}
KEYPATH = "keypath"
MUSTACHE_RE = re.compile(r"\{\{(.*?)\}\}", re.S)
WILD = "\x03"
IDENT = r"[A-Za-z_$][\w$]*"
MEMBER_RE = re.compile(r"^%s(?:\s*\??\.\s*%s)*$" % (IDENT, IDENT))
TYPE_ONLY_RE = re.compile(r"^(?:string|number|boolean|unknown|any|null|undefined|never|void)\b")
MAX_COMBOS = 2000


class Seg:
    """コード片（本文・伏せた本文・文字列の一覧）。"""

    def __init__(self, text):
        self.text = text
        self.masked, self.lits = deps.lex(text)


_SEG_CACHE = {}


def seg_of(text):
    s = _SEG_CACHE.get(text)
    if s is None:
        if len(_SEG_CACHE) > 20000:
            _SEG_CACHE.clear()
        s = _SEG_CACHE[text] = Seg(text)
    return s


def code_segments(sf):
    """[(本文, 種類, 属性名, ファイルの中の位置)]。種類は "code"（スクリプト・束縛属性の式・{{ }}）、"static"（静的な属性値）、
    "keypath"（静的な keypath）、"keypath-bound"（束縛した keypath の式）、"script"（スクリプト）。"""
    if not sf.is_vue:
        return [(sf.text, "script", None, 0)]
    out = [(body, "script", None, off) for off, body in sf.scripts]
    tpl = sf.template
    for tm in scl.TAG_OPEN_RE.finditer(tpl):
        for am in scl.ATTR_RE.finditer(tm.group(2)):
            name = am.group(1)
            gi = 2 if am.group(2) is not None else 3
            val = am.group(gi)
            if val is None:
                continue
            off = tm.start(2) + am.start(gi)
            bound = name.startswith((":", "@", "v-", "#"))
            attr = name.split(":", 1)[-1] if bound and ":" in name else name
            if attr == KEYPATH:
                out.append((val, "keypath-bound" if bound else "keypath", name, off))
            else:
                out.append((val, "code" if bound else "static", name, off))
    masked_tags = scl.TAG_OPEN_RE.sub(lambda m: " " * len(m.group(0)), tpl)
    out += [(m.group(1), "code", None, m.start(1)) for m in MUSTACHE_RE.finditer(masked_tags)]
    return out


def bracket_pairs(masked):
    """{開き括弧の位置: 閉じ括弧の位置}（括弧の種類は区別しない。伏せた本文が前提）。"""
    out, stack = {}, []
    for k, ch in enumerate(masked):
        if ch in "([{":
            stack.append(k)
        elif ch in ")]}" and stack:
            out[stack.pop()] = k
    return out


def close_paren(masked, i):
    """masked[i] の開き括弧に対応する閉じ括弧の位置（無ければ末尾）。"""
    depth = 0
    for k in range(i, len(masked)):
        ch = masked[k]
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth -= 1
            if depth == 0:
                return k
    return len(masked)


def top_level_split(masked, start, end, sep_re):
    """[start, end) を深さ 0 の区切り（正規表現）で分けた [(a, b)]。"""
    parts, depth, last, k = [], 0, start, start
    while k < end:
        ch = masked[k]
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth -= 1
        elif depth == 0:
            m = sep_re.match(masked, k, end)
            if m:
                parts.append((last, k))
                last = k = m.end()
                continue
        k += 1
    parts.append((last, end))
    return parts


CANONICAL = {"$t": "t", "tc": "t", "$tc": "t", "$te": "te", "$tm": "tm", "$rt": "rt"}
ARRAY_METHODS = r"map|flatMap|forEach|filter|find|findLast|some|every|sort|reduce"


def canonical(name):
    """翻訳関数の名前 → 照合規則の元の名前（t / tm / te / rt）。"""
    return CANONICAL.get(name, name)


def i18n_aliases(code):
    """伏せた本文から {別名: 元の名前}。分割代入（`const { tm: m } = useI18n()`）・メンバーの代入（`const m = i18n.tm`）・
    型が Translate / ComposerTranslation の名前。番人の索引と数え合わせの素朴な走査の両方が使う。"""
    names = {}
    for m in re.finditer(r"\{([^{}]*)\}\s*(?::[^=\n]{0,80})?=\s*[^;\n]*?(?:useI18n|\$?i18n\b)", code):
        for k, alias in re.findall(r"(?<![\w$])(%s)\s*:\s*(%s)" % ("|".join(re.escape(x) for x in sorted(T_CALLS)), IDENT),
                                   m.group(1)):
            names[alias] = canonical(k)
    for m in re.finditer(r"\b(%s)\s*(?::[^=\n]{0,80})?=(?![=>])[^;\n]*\.\s*(%s)\b(?![\w$])(?!\s*\()"
                         % (IDENT, "|".join(re.escape(x) for x in sorted(T_CALLS))), code):
        names[m.group(1)] = canonical(m.group(2))
    for n in re.findall(r"\b(%s)\s*\??\s*:\s*(?:Translate|ComposerTranslation)\b" % IDENT, code):
        names[n] = "t"
    return names


def ident_names(text):
    return set(re.findall(r"(?<![\w$.])(%s)" % IDENT, text))


def param_names(masked, text, a, b):
    """引数の並び [a, b) が束縛する名前 [(名前, 位置, 素の名前か)]。分割代入の中の名前は素の名前ではない
    （型の名前などを拾いすぎても、未解決が増えるだけ）。"""
    out = []
    for k, (x, y) in enumerate(top_level_split(masked, a, b, re.compile(r","))):
        part = text[x:y].strip()
        if not part:
            continue
        part = re.sub(r"^\.\.\.", "", part)
        if part[:1] in "{[":
            out += [(n, k, False) for n in sorted(ident_names(part))]
            continue
        mm = re.match(r"(%s)(.*)$" % IDENT, part, re.S)
        if mm:
            plain = re.fullmatch(r"\??\s*(?::[^=]*)?", mm.group(2).strip(), re.S) is not None
            out.append((mm.group(1), k, plain))
    return out


def blank_type_decls(masked, text):
    """TypeScript の型の宣言（`type X = ...`・`interface X { ... }`）を伏せた本文（型の中の `(key: string) => string` を
    関数の引数と取り違えないため。伏せ損ねても、束縛が増えて未解決になるだけ）。"""
    out = list(masked)

    def blank(a, b):
        for k in range(a, b):
            if out[k] != "\n":
                out[k] = " "
    for m in re.finditer(r"\b(?:export\s+)?type\s+%s\s*(?:<[^<>=]*>)?\s*=" % IDENT, masked):
        blank(m.start(), statement_end(masked, m.end(), text=text))
    for m in re.finditer(r"\b(?:export\s+)?interface\s+%s[^{]*\{" % IDENT, masked):
        blank(m.start(), close_paren(masked, m.end() - 1) + 1)
    return "".join(out)


class Binder:
    """名前の束縛 1 件。kind は decl（右辺を持つ宣言・代入）・param（関数の引数）・loop（配列の要素）・other（辿らない）。"""

    def __init__(self, kind, seg_id, span=None, rhs=None, func=None, index=0, arr=None, template_only=False, const=False):
        self.kind = kind
        self.const = const
        self.seg_id = seg_id
        self.span = span
        self.rhs = rhs
        self.func = func
        self.index = index
        self.arr = arr
        self.template_only = template_only


class FileIndex:
    """1 つのファイルの翻訳関数の呼び出し・関数の呼び出し・名前の束縛の索引。

    名前で値を確定するのは、そのファイルの中のその名前の束縛を全て把握でき、かつ呼び出しの位置がその束縛の
    有効範囲だと示せるときだけ（示せなければ未解決）。"""

    def __init__(self, sf, rel):
        aliases = self._build(sf, rel, None)
        if aliases is not None:
            # 包みの名前が翻訳関数の別名になったので、索引を作り直す（包みの呼び出しを翻訳関数の呼び出しとして拾う）
            self._build(sf, rel, aliases)

    def _build(self, sf, rel, extra):
        self.rel = rel
        self.is_vue = sf.is_vue
        self.segs = []  # [(Seg, kind, attr, parent_id, pos_in_parent, ファイルの中の位置)]
        for text, kind, attr, off in code_segments(sf):
            self._add_seg(text, kind, attr, None, None, off)
        scripts = "\n".join(s.masked for s, kind, *_ in self.segs if kind == "script")
        self.aliases = {n: canonical(n) for n in T_CALLS}
        self.aliases.update(i18n_aliases(scripts))
        self.aliases.update(extra or {})
        # 直接代入の別名（`const msgs = tm`）。別名の別名も辿る
        for _ in range(6):
            grown = False
            for m in re.finditer(r"\b(?:const|let|var)\s+(%s)\s*(?::[^=\n]{0,80})?=\s*(%s)\s*(?=[;\n),}]|$)" % (IDENT, IDENT), scripts):
                if m.group(2) in self.aliases and self.aliases.get(m.group(1)) != self.aliases[m.group(2)]:
                    self.aliases[m.group(1)] = self.aliases[m.group(2)]
                    grown = True
            if not grown:
                break
        self.exported = set(re.findall(r"\bexport\s+(?:default\s+)?(?:async\s+)?(?:function\s*\*?|const|let|var)\s+(%s)"
                                       % IDENT, scripts))
        self.calls = {}        # 関数名 → [引数の本文の一覧]
        self.value_refs = set()
        self.binders = {}      # 名前 → [Binder]
        self.functions = {}    # 関数名 → [(seg_id, span)]
        self.t_args = []       # [(第 1 引数の本文, 元の翻訳関数名, seg_id, 位置, ファイルの中の位置)]
        self.t_callee = {}     # (seg_id, 位置) → 呼び出した名前
        for i, (s, kind, attr, _p, _q, off) in enumerate(self.segs):
            if kind == "static":
                continue
            if kind == "keypath":
                self.t_args.append((json.dumps(s.text), KEYPATH, i, 0, off))
                continue
            if kind == "keypath-bound":
                self.t_args.append((s.text, KEYPATH, i, 0, off))
            if attr is not None and (attr == "v-for"):
                self._vfor(s.text, i)  # 元の式の中の呼び出しは下の _index で拾う
            if attr is not None and (attr.startswith("#") or attr.startswith("v-slot") or attr == "slot-scope"):
                for n in ident_names(s.text):
                    self._bind(n, Binder("other", i, template_only=True))
                continue
            self._index(s, i)
        names = set(self.functions)
        for i, (s, kind, *_rest) in enumerate(self.segs):
            if kind in ("static", "keypath"):
                continue
            for m in re.finditer(r"(?<![\w$.])(%s)(?![\w$])" % "|".join(re.escape(n) for n in sorted(names)) if names else r"(?!)",
                                 s.masked):
                rest = s.masked[m.end():m.end() + 80]
                before = s.masked[max(0, m.start() - 12):m.start()]
                if re.match(r"\s*(?:<[^<>()]*>)?\s*\(", rest) or re.match(r"\s*(?::[^=\n]{0,80})?=(?![=>])", rest) \
                        or re.search(r"\b(?:function|const|let|var)\s*$", before):
                    continue
                self.value_refs.add(m.group(1))
        self.passthrough = set()
        before = dict(self.aliases)
        self._wrappers()
        if self.aliases != before and extra is None:
            return {k: v for k, v in self.aliases.items() if before.get(k) != v}
        # 包みの呼び出しは、中の翻訳関数の照合規則で照合する
        self.t_args = [(a, self.aliases.get(self.t_callee.get((sid, pos)), name), sid, pos, ab)
                       for a, name, sid, pos, ab in self.t_args]
        return None

    # --- 翻訳関数の包み -----------------------------------------------------------------------

    # 素通しにしてよい包みの形（許可リスト）。表に無い形の包みの中の呼び出しは、ふつうの呼び出しとして解く
    # （引数の束縛は関数の引数なので、包みの呼び出しの引数が全て解けなければ動的キー）。
    #   const W = (P[: 型][, 他の引数...]) => 翻訳関数(P[, 他の引数...])
    #   function W(P[: 型][, ...]) { return 翻訳関数(P[, ...]) }
    #   翻訳関数は別名・メンバー呼び出し（`useNuxtApp().$i18n.t`）を含む。呼び出しの後ろの `as 型` は許す（値は変わらない）。
    #   W は export も値渡しもせず、定義は 1 つ。
    # 包みの呼び出し W(...) は、中の翻訳関数の照合規則（tm なら部分木）で照合する。
    WRAP_CALL = r"(?:%s\s*(?:\(\s*\))?\s*\??\.\s*)*(%s)\s*(?:\?\.\s*)?\(\s*(%s)\s*(?:,[^()]*)?\)" % (IDENT, IDENT, IDENT)

    def _wrappers(self):
        forms = (
            re.compile(r"\b(?:const|let|var)\s+(%s)\s*=\s*(?:async\s*)?\(\s*(%s)\s*(?::[^,()=]{0,80})?(?:,[^()]*)?\)\s*"
                       r"(?::[^=;{}()]{0,80})?=>\s*(?P<call>%s)(?:\s+as\s+[\w$<>\[\]| ]+?)?\s*(?=[;\n]|$)" % (IDENT, IDENT, self.WRAP_CALL)),
            re.compile(r"\bfunction\s+(%s)\s*\(\s*(%s)\s*(?::[^,()]{0,80})?(?:,[^()]*)?\)\s*(?::[^{]{0,80})?\{\s*"
                       r"return\s+(?P<call>%s)(?:\s+as\s+[\w$<>\[\]| ]+?)?\s*;?\s*\}" % (IDENT, IDENT, self.WRAP_CALL)),
        )
        for sid, (s, kind, *_rest) in enumerate(self.segs):
            if kind != "script":
                continue
            masked = blank_type_decls(s.masked, s.text)
            for rx in forms:
                for m in rx.finditer(masked):
                    w, p, inner, arg = m.group(1), m.group(2), m.group(4), m.group(5)  # 3 は call の全体
                    member = re.match(r"\s*%s\s*\(" % re.escape(inner), m.group("call")) is None
                    if arg != p or inner not in self.aliases or (w == inner and not member) or w in self.exported \
                            or w in self.value_refs or len(self.functions.get(w, ())) != 1:
                        continue
                    self.aliases[w] = self.aliases[inner]
                    self.passthrough.add((sid, m.start(4)))

    # --- 変更の可能性 -------------------------------------------------------------------------

    READ_METHODS = {"map", "flatMap", "forEach", "filter", "find", "findIndex", "findLast", "findLastIndex", "some",
                    "every", "includes", "indexOf", "lastIndexOf", "slice", "concat", "join", "at", "reduce", "entries",
                    "keys", "values", "toString", "length"}

    def may_mutate(self, name, loop=False):
        """ファイルの中で name の指すものが変わりうるか。参照が全て読むだけだと示せなければ True。
        loop は配列のメソッドの引数（ループ変数）で、引数の位置そのものも読むだけとみなす。"""
        rx = re.compile(r"(?<![\w$.])%s(?![\w$])" % re.escape(name))
        for s, kind, attr, *_rest in self.segs:
            if kind in ("static", "keypath"):
                continue
            m_text = blank_type_decls(s.masked, s.text)
            for m in rx.finditer(m_text):
                if attr is not None and attr.startswith("v-model"):
                    return True
                before = m_text[max(0, m.start() - 20):m.start()]
                rest = m_text[m.end():m.end() + 200]
                if re.search(r"\b(?:const|let|var)\s+$", before) and re.match(r"\s*(?::[^=\n]{0,80})?=(?![=>])", rest):
                    continue  # 宣言そのもの
                if re.search(r"\b(?:in|of)\s+$", before):
                    continue  # v-for / for-of の元
                if loop and re.match(r"\s*(?:,[^)]*\))?\s*(?:in|of)\b", rest):
                    continue  # v-for の変数そのもの
                if loop and (re.match(r"\s*(?:[,)]|=>|:)", rest) and re.search(r"[(,]\s*$|^\s*$", before)
                             or re.match(r"\s*=>", rest)):
                    continue  # ループ変数の引数の位置
                if re.search(r"(?:\+\+|--)\s*$", before):
                    return True
                k = 0
                ok = False
                while True:
                    mm = re.match(r"\s*\??\.\s*(%s)" % IDENT, rest[k:])
                    if not mm:
                        break
                    member = mm.group(1)
                    k += mm.end()
                    tail = rest[k:]
                    if re.match(r"\s*(?:=(?![=>])|\+\+|--|(?:\*\*|<<|>>>?|\?\?|\|\||&&|[-+*/%&|^])=)", tail):
                        return True
                    if re.match(r"\s*(?:\?\.\s*)?\(", tail):
                        if member in self.READ_METHODS:
                            ok = True
                            break
                        return True
                    if member == "value":
                        continue
                    # 宣言でない分割代入の的（`({ k: x.k } = y)`）
                    if re.match(r"\s*[,}\]]", tail) and re.search(r"[}\]]\s*\)?\s*=(?![=>])", tail.split("\n")[0]):
                        return True
                    ok = True
                    break
                if not ok:
                    return True  # 値として渡す・返す・添字・再代入など
        return False

    def prop_assigned(self, prop):
        """ファイルの中に `.prop = ...`・`['prop'] = ...` などの代入があるか（どのオブジェクトかは問わない）。"""
        rx = re.compile(r"\.\s*%s\s*(?:=(?![=>])|\+\+|--|(?:\*\*|<<|>>>?|\?\?|\|\||&&|[-+*/%%&|^])=)" % re.escape(prop))
        for s, kind, *_rest in self.segs:
            if kind in ("static", "keypath"):
                continue
            if rx.search(s.masked):
                return True
            for la, lb, v in s.lits:
                if v == prop and re.match(r"\s*\]\s*=(?![=>])", s.masked[lb:lb + 20]):
                    return True
        return False

    # --- 片 -----------------------------------------------------------------------------------

    def _add_seg(self, text, kind, attr, parent, pos, off):
        sid = len(self.segs)
        s = seg_of(text)
        self.segs.append((s, kind, attr, parent, pos, off))
        if kind in ("static", "keypath"):
            return
        # テンプレート文字列の補間の中も、別の片として同じ規則で調べる（入れ子も）
        for la, _lb, v in s.lits:
            for expr in re.findall(r"\x00([^\x01]*)\x01", v):
                if expr.strip():
                    at = s.text.find(expr, la)
                    self._add_seg(expr, "code", None, sid, la, off + at if off is not None and at >= 0 else None)

    def root_pos(self, seg_id, pos):
        """[(seg_id, 位置)]: 片から親へ辿った位置の列。"""
        out = []
        while seg_id is not None:
            out.append((seg_id, pos))
            parent, ppos = self.segs[seg_id][3], self.segs[seg_id][4]
            seg_id, pos = parent, ppos
        return out

    def inside(self, binder, seg_id, pos):
        if binder.span is None:
            return False
        a, b = binder.span
        return any(sid == binder.seg_id and a <= p < b for sid, p in self.root_pos(seg_id, pos))

    def in_template(self, seg_id):
        root = self.root_pos(seg_id, 0)[-1][0]
        return self.is_vue and self.segs[root][1] != "script"

    def _bind(self, name, binder):
        self.binders.setdefault(name, []).append(binder)

    # --- 索引 ---------------------------------------------------------------------------------

    def _vfor(self, text, sid):
        m = re.match(r"^\s*(?:\(([^()]*)\)|(%s))\s+(?:in|of)\s+(.+?)\s*$" % IDENT, text, re.S)
        if not m:
            for n in ident_names(text):
                self._bind(n, Binder("other", sid, template_only=True))
            return
        names = m.group(1) if m.group(1) is not None else m.group(2)
        arr = m.group(3).strip()
        arr = arr if re.fullmatch(r"%s(?:\.value)?" % IDENT, arr) else None
        parts = [x.strip() for x in names.split(",")]
        for k, part in enumerate(parts):
            if k == 0 and re.fullmatch(IDENT, part):
                self._bind(part, Binder("loop", sid, arr=arr and arr.split(".")[0], template_only=True))
            else:
                for n in ident_names(part):
                    self._bind(n, Binder("other", sid, template_only=True))

    def _index(self, s, sid):
        masked, text = blank_type_decls(s.masked, s.text), s.text
        # 呼び出し
        off = self.segs[sid][5]
        for m in CALL_RE.finditer(masked):
            name = m.group(1)
            member = re.search(r"\.\s*$", masked[max(0, m.start() - 40):m.start()]) is not None
            before = masked[max(0, m.start() - 12):m.start()]
            if re.search(r"\bfunction\s*\*?\s*$", before):
                continue
            open_idx = m.end() - 1
            end = close_paren(masked, open_idx)
            args = [text[x:y] for x, y in top_level_split(masked, open_idx + 1, end, re.compile(r","))]
            args = [] if len(args) == 1 and not args[0].strip() else args
            if name in self.aliases:
                if args:
                    self.t_callee[(sid, m.start(1))] = name
                    self.t_args.append((args[0], self.aliases[name], sid, m.start(1),
                                        off + m.start(1) if off is not None else None))
                continue
            if not member:
                self.calls.setdefault(name, []).append(args)
        # 関数の定義と引数
        loops = set()
        for m in re.finditer(r"(%s)(?:\s*\.\s*value)?\s*\??\.\s*(?:%s)\s*\(\s*(?:async\s*)?(?:\(([^()]*)\)|(%s))\s*(?::[^=]{0,80})?=>"
                             % (IDENT, ARRAY_METHODS, IDENT), masked):
            pstart = m.start(2) if m.group(2) is not None else m.start(3)
            pend = m.end(2) if m.group(2) is not None else m.end(3)
            body_end = self._arrow_end(masked, m.end())
            for n, k, plain in param_names(masked, text, pstart, pend):
                kind = "loop" if k == 0 and plain else "other"
                self._bind(n, Binder(kind, sid, span=(pstart, body_end), arr=m.group(1) if kind == "loop" else None))
            loops.add(pstart)
        for m in re.finditer(r"\bfunction\s*\*?\s*(%s)?\s*(?:<[^<>()]*>)?\s*\(" % IDENT, masked):
            open_idx = m.end() - 1
            close = close_paren(masked, open_idx)
            brace = masked.find("{", close)
            body_end = close_paren(masked, brace) if brace >= 0 else len(masked)
            self._params(masked, text, sid, m.group(1), open_idx + 1, close, (open_idx, body_end))
            if m.group(1):
                self.functions.setdefault(m.group(1), []).append((sid, (open_idx, body_end)))
                self._bind(m.group(1), Binder("other", sid))
        for m in re.finditer(r"(?:\b(?:const|let|var)\s+(%s)\s*(?::[^=\n]{0,80})?=\s*)?(?:async\s*)?(?:\(([^()]*)\)|(?<![\w$.])(%s))\s*(?::[^=;{}]{0,80})?=>"
                             % (IDENT, IDENT), masked):
            pstart = m.start(2) if m.group(2) is not None else m.start(3)
            pend = m.end(2) if m.group(2) is not None else m.end(3)
            if pstart in loops:
                continue
            body_end = self._arrow_end(masked, m.end())
            fname = m.group(1)
            self._params(masked, text, sid, fname, pstart, pend, (pstart, body_end))
            if fname:
                self.functions.setdefault(fname, []).append((sid, (pstart, body_end)))
        # 宣言・代入
        for m in re.finditer(r"(?<![\w$.])(?:(const|let|var)\s+)?(%s)\s*(?::[^=\n;]{0,80})?=(?![=>])" % IDENT, masked):
            name = m.group(2)
            if name in ("const", "let", "var"):
                continue
            a = m.end()
            end = statement_end(masked, a, text=text)
            rhs = text[a:end]
            if re.match(r"\s*(?:async\s*)?(?:\([^()]*\)|%s)\s*(?::[^=;{}]{0,80})?=>" % IDENT, masked[a:end]) \
                    or re.match(r"\s*(?:async\s+)?function\b", masked[a:end]):
                self._bind(name, Binder("other", sid))  # 関数の名前は値として辿らない
                continue
            self._bind(name, Binder("decl", sid, rhs=rhs, const=m.group(1) == "const"))
        # 複合代入・増減（`x += ...`・`x++`）は右辺を辿れない
        for m in re.finditer(r"(?<![\w$.])(%s)\s*(?:\*\*|<<|>>>?|\?\?|\|\||&&|[-+*/%%&|^])=(?!=)|(?<![\w$.])(%s)\s*(?:\+\+|--)|(?:\+\+|--)\s*(%s)"
                             % (IDENT, IDENT, IDENT), masked):
            self._bind(m.group(1) or m.group(2) or m.group(3), Binder("other", sid))
        # 宣言でない分割代入（`({ k: x.k } = y)`・`[a, b] = y`）の中の名前は辿らない
        pairs = bracket_pairs(masked)
        for m in re.finditer(r"[{\[]", masked):
            close = pairs.get(m.start(), len(masked))
            if re.match(r"\s*\)?\s*=(?![=>])", masked[close + 1:close + 20]) \
                    and not re.search(r"\b(?:const|let|var)\s*$", masked[max(0, m.start() - 8):m.start()]):
                for n in ident_names(text[m.start():close + 1]):
                    self._bind(n, Binder("other", sid))
        for m in re.finditer(r"\b(?:const|let|var)\s*([{\[])", masked):
            close = close_paren(masked, m.start(1))
            if re.match(r"\s*(?::[^=\n]{0,80})?=", masked[close + 1:close + 100]):
                for n in ident_names(text[m.start(1):close + 1]):
                    self._bind(n, Binder("other", sid))
        for m in re.finditer(r"\b(?:const|let|var)\s+(%s)\s+(?:of|in)\b" % IDENT, masked):
            self._bind(m.group(1), Binder("other", sid))
        for m in re.finditer(r"\bcatch\s*\(\s*(%s)" % IDENT, masked):
            self._bind(m.group(1), Binder("other", sid))
        for m in re.finditer(r"\bimport\s+([^;]*?)\s+from\b", masked):
            for n in ident_names(re.sub(r"\b\w+\s+as\b", "", m.group(1))):
                self._bind(n, Binder("other", sid))

    def _arrow_end(self, masked, after):
        k = after
        while k < len(masked) and masked[k].isspace():
            k += 1
        if k < len(masked) and masked[k] == "{":
            return close_paren(masked, k) + 1
        return statement_end(masked, k)

    def _params(self, masked, text, sid, fname, a, b, span):
        for n, k, plain in param_names(masked, text, a, b):
            self._bind(n, Binder("param" if plain else "other", sid, span=span, func=fname, index=k))


def statement_end(masked, a, stop_at_close=False, text=None):
    """a から始まる式の終わり（深さ 0 の `;`・改行の後に続かない行末、または外側の閉じ括弧）。"""
    depth, k, n = 0, a, len(masked)
    while k < n:
        ch = masked[k]
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            if depth == 0:
                return k
            depth -= 1
        elif depth == 0 and ch == ";":
            return k
        elif depth == 0 and ch == "\n":
            nxt = masked[k + 1:k + 200].lstrip()
            prev = (text if text is not None else masked)[a:k].rstrip()
            if prev and not (nxt[:1] in ("?", ":", "+", ".", "|", "&") or prev[-1:] in ("?", ":", "+", "=", "(", ",", "|", "&")):
                return k
        elif stop_at_close and depth == 0 and ch == ",":
            return k
        k += 1
    return n


def ternary_split(masked, a, b):
    """深さ 0 の最初の三項演算子の (真の枝, 偽の枝)。無ければ None。"""
    depth, k, q = 0, a, None
    nested = 0
    while k < b:
        ch = masked[k]
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth -= 1
        elif depth == 0 and ch == "?":
            nxt = masked[k + 1:k + 2]
            prev = masked[k - 1:k] if k > a else ""
            if nxt in (".", "?") or prev == "?" or nxt == "=" :
                k += 2 if nxt in (".", "?", "=") else 1
                continue
            if q is None:
                q = k
            else:
                nested += 1
        elif depth == 0 and ch == ":" and q is not None:
            if nested == 0:
                return (q + 1, k), (k + 1, b)
            nested -= 1
        k += 1
    return None


# 型の演算子（値を変えない）を外してよい形（許可リスト）。`式 as 型` / `式 satisfies 型` の型は、次の形の並びを
# `|` でつないだものとして読む: `const`・識別子（`.` でつないだ名前・`<...>` の型引数・`[]` を含む）・文字列の型。
# 型の後ろは式の終わりか、式を続ける演算子（`+`・`??`・`||`・`?`・`:`・次の `as` / `satisfies`）でなければならない。
# 読み切れなければ None（呼び出し側は未解決にする）。`as` から後ろを切り捨てることはしない。
TYPE_ATOM_RE = re.compile(r"const\b|%s(?:\s*\.\s*%s)*" % (IDENT, IDENT))
TYPE_OP_RE = re.compile(r"\s+(?:as|satisfies)\s+")
TYPE_FOLLOW_RE = re.compile(r"\+(?![+=])|\?\?|\|\||\?|:|(?:as|satisfies)\s")


def type_end(s, q, b):
    """s.text[q:b] の先頭の型の終わりの位置。表の形で読めなければ None。"""
    m = s.masked
    k = q
    while True:
        while k < b and m[k].isspace():
            k += 1
        lit = next((lb for la, lb, _v in s.lits if la == k), None)
        if lit is not None:
            k = lit
        else:
            mm = TYPE_ATOM_RE.match(m, k, b)
            if not mm:
                return None
            k = mm.end()
            j = k
            while j < b and m[j].isspace():
                j += 1
            if j < b and m[j] == "<":
                depth = 0
                while j < b:
                    depth += m[j] == "<"
                    depth -= m[j] == ">"
                    if m[j] in ";{}()=" and not (m[j] == "=" and j + 1 < b and m[j + 1] == ">"):
                        return None
                    j += 1
                    if depth == 0:
                        break
                if depth:
                    return None
                k = j
        while True:
            mm = re.compile(r"\s*\[\s*\]").match(m, k, b)
            if not mm:
                break
            k = mm.end()
        j = k
        while j < b and m[j].isspace():
            j += 1
        if j < b and m[j] == "|" and not (j + 1 < b and m[j + 1] == "|"):
            k = j + 1
            continue
        return k


def strip_type_ops(text):
    """深さ 0 の `as 型` / `satisfies 型` を全て外した本文。型が表の形で読み切れなければ None。"""
    for _ in range(16):
        s = seg_of(text)
        m = s.masked
        parts = top_level_split(m, 0, len(m), TYPE_OP_RE)
        if len(parts) == 1:
            return text
        op_start, q = parts[0][1], parts[1][0]
        e = type_end(s, q, len(m))
        if e is None:
            return None
        rest = m[e:].lstrip()
        if rest and not TYPE_FOLLOW_RE.match(rest):
            return None
        text = text[:op_start] + " " + text[e:]
    return None


def unwrap(text):
    """右辺から `as const`・`satisfies`・`as 型`・括弧・computed(() => X)・ref(X) を外した本文。"""
    t = text.strip()
    for _ in range(6):
        s = seg_of(t)
        m = s.masked
        if len(top_level_split(m, 0, len(m), TYPE_OP_RE)) > 1:
            stripped = strip_type_ops(t)
            if stripped is None:
                return t  # 読み切れない型は外さない（呼び出し側のリテラルの判定で確定しない）
            t = stripped.strip()
            continue
        mm = re.match(r"(?:computed|ref|shallowRef|readonly|reactive)\s*(?:<[^<>()]*>)?\s*\(", m)
        if mm and close_paren(m, mm.end() - 1) == len(m.rstrip()) - 1:
            inner = t[mm.end():len(m.rstrip()) - 1].strip()
            inner = re.sub(r"^\(\s*\)\s*=>\s*", "", inner)
            t = inner
            continue
        if m[:1] == "(" and close_paren(m, 0) == len(m.rstrip()) - 1:
            t = t[1:len(m.rstrip()) - 1].strip()
            continue
        break
    return t


# オブジェクト・配列のリテラルで値を確定してよい形（許可リスト）。表に無い形が 1 つでも混ざれば確定しない。
#   プロパティ: `識別子: リテラルの値` / `'文字列': リテラルの値` / `"文字列": リテラルの値`
#     （計算プロパティ・展開・短縮形・getter / setter・メソッド・async / ジェネレータは表に無い）
#   リテラルの値: 文字列（補間の無いテンプレート文字列を含む）・数・true / false / null / undefined・
#     この表の形のオブジェクト・配列のリテラル
#   配列の要素: リテラルの値（展開・穴は表に無い）
LITERAL_SCALAR_RE = re.compile(r"-?\d+(?:\.\d+)?|true|false|null|undefined")
LITERAL_KEY_RE = re.compile(r"\s*(?:(%s)|'([^'\\]*)'|\"([^\"\\]*)\")\s*:(?!:)" % IDENT)


def literal_parts(text, opener):
    """`{...}` / `[...]` のリテラルの、深さ 0 のカンマで分けた (本文, Seg, a, b) の一覧。リテラルでなければ None。"""
    t = unwrap(text)
    s = seg_of(t)
    m = s.masked
    end = len(m.rstrip()) - 1
    if not t.startswith(opener) or close_paren(m, 0) != end:
        return None
    parts = []
    spans = top_level_split(m, 1, end, re.compile(r","))
    for k, (a, b) in enumerate(spans):
        if not t[a:b].strip():
            if k == len(spans) - 1 and k > 0:
                continue  # 末尾のカンマ
            if len(spans) == 1:
                continue  # 空のリテラル
            return None  # 配列の穴
        parts.append((t, s, a, b))
    return parts


def is_literal_value(text):
    v = text.strip()
    if LITERAL_SCALAR_RE.fullmatch(v):
        return True
    s = seg_of(v)
    if len(s.lits) == 1 and s.lits[0][0] == 0 and s.lits[0][1] == len(v):
        return "\x00" not in s.lits[0][2]
    if v.startswith("{"):
        return literal_object(v) is not None
    if v.startswith("["):
        return literal_array(v) is not None
    return False


def literal_object(text):
    """許可リストの形のオブジェクトのリテラルの {プロパティ: 値の本文}。表に無い形なら None。"""
    parts = literal_parts(text, "{")
    if parts is None:
        return None
    out = {}
    for t, _s, a, b in parts:
        mm = LITERAL_KEY_RE.match(t, a, b)
        if not mm:
            return None
        key = mm.group(1) or mm.group(2) or mm.group(3)
        value = t[mm.end():b]
        if key in out or not is_literal_value(value):
            return None
        out[key] = value
    return out


def literal_array(text):
    """許可リストの形の配列のリテラルの要素の本文の一覧。表に無い形なら None。"""
    parts = literal_parts(text, "[")
    if parts is None:
        return None
    out = []
    for t, _s, a, b in parts:
        if not is_literal_value(t[a:b]):
            return None
        out.append(t[a:b].strip())
    return out


# 字句の許可リスト（JS / TS / Vue のテンプレート）:
#   確定してよい文字列・テンプレートの固定部分は、中身が KEY_TEXT_RE の文字（キーに使う英数字・`.`・`_`・`-`）だけのもの。
#   エスケープ（`\`）・HTML の文字参照（テンプレートの中。Vue が戻す）は復号せず、確定しない。
#   翻訳関数に渡さない文字列は、キーになりえない（エスケープの外にキーに使わない文字がある・改行などに戻るエスケープ
#   がある）と字句だけで示せるもの以外で、復号しないと分からないものは動的キーの「要対応」にする。
#   識別子のエスケープ（`\uXXXX`）は正規表現のリテラルの中のもの以外を動的キーの「要対応」にする。
KEY_TEXT_RE = re.compile(r"[A-Za-z0-9_.\-]*")
KEY_CHARS = set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-")
HTML_REF_RE = re.compile(r"&(?:#[0-9]+|#[xX][0-9A-Fa-f]+|[A-Za-z][A-Za-z0-9]*);")


def lexical_class(text, html):
    """文字列の固定部分の字句の判定: "plain"（エスケープ無し）/ "nokey"（キーになりえない）/ "unknown"（復号しないと分からない）。"""
    unknown = False
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if c == "\\":
            nxt = text[i + 1:i + 2]
            if nxt in ("n", "r", "t", "b", "f", "v") or (nxt and nxt not in KEY_CHARS and nxt not in "\r\n\u2028\u2029"):
                return "nokey"  # 制御文字かキーに使わない文字に戻る
            unknown = True  # \u・\x・数字・行の継続・キーの文字に戻るエスケープ
            i += 2
            continue
        if html and c == "&":
            m = HTML_REF_RE.match(text, i)
            if m:
                unknown = True
                i = m.end()
                continue
        if c not in KEY_CHARS:
            return "nokey"
        i += 1
    return "unknown" if unknown else "plain"


def regex_literal_spans(masked):
    """正規表現のリテラルらしい範囲（同じ行の中で、式の始まりの位置の `/` から閉じる `/` まで）。"""
    spans = []
    for m in re.finditer(r"(?:^|(?<=[(,=:\[!&|?{};\n])|(?<=return))\s*(/(?![/*])(?:\\.|\[(?:\\.|[^\]\n])*\]|[^/\\\n\[])+/[a-z]*)",
                         masked):
        spans.append((m.start(1), m.end(1)))
    return spans


class Resolver:
    """式 → 照合の型の一覧（WILD は任意の文字列）か、解けなければ None。"""

    def __init__(self, idx, ctx):
        self.idx = idx
        self.ctx = ctx
        self.site = None  # 今解いている翻訳関数の呼び出しの (片, 位置)。位置で効く束縛の有効範囲の判定に使う

    def text(self, text, depth=0, seen=frozenset()):
        if text is None or depth > 8:
            return None
        s = seg_of(text.strip())
        return self.expr(s, 0, len(s.masked), depth, seen)

    def expr(self, s, a, b, depth, seen):
        m, t = s.masked, s.text
        while a < b and t[a].isspace():
            a += 1
        while b > a and t[b - 1].isspace():
            b -= 1
        if a >= b:
            return None
        # 型注釈・非 null・括弧
        if len(top_level_split(m, a, b, TYPE_OP_RE)) > 1:
            stripped = strip_type_ops(t[a:b])
            return None if stripped is None else self.text(stripped, depth, seen)
        if m[b - 1] == "!":
            return self.expr(s, a, b - 1, depth, seen)
        if m[a] == "(" and close_paren(m, a) == b - 1:
            return self.expr(s, a + 1, b - 1, depth, seen)
        # 三項演算子（入れ子は右の枝で再帰する）
        split = ternary_split(m, a, b)
        if split is not None:
            (x1, y1), (x2, y2) = split
            left = self.expr(s, x1, y1, depth, seen)
            right = self.expr(s, x2, y2, depth, seen)
            return None if left is None or right is None else sorted(set(left) | set(right))
        # 既定値の両辺
        alt = top_level_split(m, a, b, re.compile(r"\?\?|\|\|"))
        if len(alt) > 1:
            out = set()
            for x, y in alt:
                r = self.expr(s, x, y, depth, seen)
                if r is None:
                    return None
                out |= set(r)
            return sorted(out)
        # 連結
        plus = top_level_split(m, a, b, re.compile(r"\+(?![+=])"))
        if len(plus) > 1:
            return self.concat([self.piece(s, x, y) for x, y in plus], depth, seen)
        # computed(() => 式) / () => 式
        mm = re.match(r"(computed\s*(?:<[^<>()]*>)?\s*\(\s*)?\(\s*\)\s*=>\s*", t[a:b])
        if mm and m[a:a + mm.end()] == t[a:a + mm.end()]:  # 文字列の中ではない
            if mm.group(1):
                # computed( の括弧が式の末尾で閉じること（途中で閉じるなら `computed(...)(...)` などで、表に無い）
                if close_paren(m, a + mm.group(1).rstrip().rindex("(")) != b - 1:
                    return None
                return self.expr(s, a + mm.end(), b - 1, depth, seen)
            return self.expr(s, a + mm.end(), b, depth, seen)
        return self.concat([self.piece(s, a, b)], depth, seen)

    def piece(self, s, a, b):
        """("lit", 値) か ("expr", 本文)。"""
        for la, lb, v in s.lits:
            if la == a and lb == b:
                return ("lit", v)
        return ("expr", s.text[a:b].strip())

    def concat(self, pieces, depth, seen):
        """断片の列（文字列・テンプレート・式）を型の一覧にする。先頭の式が解けなければ None。
        文字列・テンプレートの固定部分は、中身が許可リストの文字（KEY_TEXT_RE）だけのときに限って確定する。"""
        alts = []
        first = True
        for kind, v in pieces:
            parts = re.split(r"(\x00[^\x01]*\x01)", v) if kind == "lit" else ["\x00" + v + "\x01"]
            for part in (p for p in parts if p != ""):
                if not part.startswith("\x00"):
                    if not KEY_TEXT_RE.fullmatch(part):
                        return None  # エスケープ・文字参照・許可リストに無い文字（復号しない）
                    alts.append([part])
                    first = False
                    continue
                values = self.placeholder(part[1:-1], depth, seen)
                if values is None:
                    if first:
                        return None
                    values = [WILD]
                alts.append(values)
                first = False
        total = 1
        for x in alts:
            total *= max(1, len(x))
        if total > MAX_COMBOS:
            alts = [x if len(x) == 1 else [WILD] for x in alts]
        return sorted({"".join(c) for c in itertools.product(*alts)})

    def placeholder(self, raw, depth, seen):
        """${式} の値の一覧。解けなければ None。名前・`名前.プロパティ` でなければ、式として読み直す（読み切れなければ None）。"""
        ctx, idx = self.ctx, self.idx
        raw = raw.strip()
        expr = re.sub(r"\s+", "", raw)  # 展開規則の表・台帳の表示と同じ、空白を除いた形
        rule = ctx.rules.get((idx.rel, expr))
        if rule is not None:
            ctx.used_rules.add((idx.rel, expr))
            return [str(v) for v in rule.resolve(ctx.catalogs)]
        if expr in seen:
            return None
        seen = seen | {expr}
        if not MEMBER_RE.match(raw):
            # 名前でない式（文字列・テンプレート・型の演算子・非 null・連結など）は、式の許可リストで読み直す
            return self.text(raw, depth + 1, seen)
        parts = re.sub(r"\.value$", "", expr.replace("?.", ".")).split(".")
        if len(parts) == 1:
            return self.name_values(parts[0], depth, seen)
        if len(parts) == 2:
            objs = self.object_sources(parts[0], depth, seen)
            return None if objs is None else self.prop_values(objs, parts[1], depth, seen)
        return None

    def usable(self, b, depth):
        """位置で効く束縛（引数・ループ変数）が、今の翻訳関数の呼び出しの位置で有効だと示せるか。"""
        if depth != 0 or self.site is None:
            return False
        if b.template_only:
            return self.idx.in_template(self.site[0])
        return self.idx.inside(b, *self.site)

    def name_values(self, name, depth, seen):
        idx = self.idx
        bs = idx.binders.get(name)
        if not bs:
            return None
        if all(b.kind == "decl" for b in bs):
            return self.union([b.rhs for b in bs], depth, seen)
        if len(bs) != 1:
            return None
        b = bs[0]
        if b.kind == "param" and b.func and self.usable(b, depth) and b.func not in idx.exported \
                and b.func not in idx.value_refs and len(idx.functions.get(b.func, ())) == 1:
            calls = idx.calls.get(b.func)
            if not calls or any(len(args) <= b.index for args in calls):
                return None
            return self.union([args[b.index] for args in calls], depth, seen)
        if b.kind == "loop" and b.arr and self.usable(b, depth):
            elements = self.array_elements(b.arr, seen)
            return None if elements is None else self.union(elements, depth, seen)
        return None

    def union(self, texts, depth, seen):
        out = set()
        for t in texts:
            r = self.text(t, depth + 1, seen)
            if r is None:
                return None
            out |= set(r)
        return sorted(out)

    def decl_values(self, name):
        """名前の束縛が全て右辺を持つ宣言なら右辺の一覧、そうでなければ None。"""
        bs = self.idx.binders.get(name)
        if not bs or not all(b.kind == "decl" for b in bs):
            return None
        return [b.rhs for b in bs]

    def frozen_rhs(self, name):
        """変更の可能性が無いと示せる束縛の右辺: 束縛がちょうど 1 つの const の宣言で、ファイルの中の参照が全て
        読むだけ（`x.prop` の読み出し・読むだけの配列のメソッド・`in x` / `of x`）のとき。そうでなければ None。"""
        bs = self.idx.binders.get(name) or []
        if len(bs) != 1 or bs[0].kind != "decl" or not bs[0].const or self.idx.may_mutate(name):
            return None
        return bs[0].rhs

    def array_elements(self, name, seen):
        rhs = self.frozen_rhs(name)
        return None if rhs is None else literal_array(rhs)

    def object_sources(self, name, depth, seen):
        """`name.prop` の name が指すオブジェクトのリテラルの一覧。同じ束縛で、変更の可能性が無いと示せなければ None。"""
        rhs = self.frozen_rhs(name)
        if rhs is not None:
            return [unwrap(rhs)]
        bs = self.idx.binders.get(name) or []
        if len(bs) == 1 and bs[0].kind == "loop" and bs[0].arr and self.usable(bs[0], depth) \
                and not self.idx.may_mutate(name, loop=True):
            return self.array_elements(bs[0].arr, seen)
        return None

    def prop_values(self, objs, prop, depth, seen):
        if self.idx.prop_assigned(prop):
            return None
        out = set()
        for o in objs:
            props = literal_object(o)
            if props is None or prop not in props:
                return None
            r = self.text(props[prop], depth + 1, seen)
            if r is None:
                return None
            out |= set(r)
        return sorted(out)


def display_of(text):
    """翻訳関数の引数の式を台帳に載せる形（文字列は中身、テンプレートは ${..}、それ以外の断片は ${式}）にする。"""
    s = seg_of(text.strip())
    m, t = s.masked, s.text
    out = []
    for a, b in top_level_split(m, 0, len(m), re.compile(r"\+(?![+=])")):
        while a < b and t[a].isspace():
            a += 1
        while b > a and t[b - 1].isspace():
            b -= 1
        lit = [v for la, lb, v in s.lits if (la, lb) == (a, b)]
        out.append(display(lit[0]) if lit else "${" + re.sub(r"\s+", "", t[a:b]) + "}")
    return "".join(out)


def display(v):
    return v.replace("\x00", "${").replace("\x01", "}").replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t")


class Ctx:
    def __init__(self, msgs, catalogs, rules):
        self.msgs = msgs
        self.catalogs = catalogs
        self.rules = rules
        self.used_rules = set()
        self.keys = sorted(msgs)
        self.by_top = {}
        for k in self.keys:
            self.by_top.setdefault(k.split(".")[0], []).append(k)

    def match(self, pat, subtree=False):
        """照合の型 pat（WILD は `.` を含む任意の文字列）に当たる実在のキー。subtree は pat の下の全キーも含む。"""
        body = re.escape(pat).replace(re.escape(WILD), ".*")
        rx = re.compile("^" + body + (r"(?:\..*)?$" if subtree else "$"), re.S)
        top = pat.split(".")[0]
        pool = self.by_top.get(top, []) if WILD not in top else self.keys
        return [k for k in pool if rx.match(k)]


# ---------------------------------------------------------------------------------------------
# 数え合わせ: 翻訳関数への参照を、番人の索引とは独立した素朴な走査で数える
# ---------------------------------------------------------------------------------------------
#
# 番人の索引（片の切り出し・字句の伏せ・別名の解決・呼び出しの取り出し）の部品は一つも使わない。ここでは
# useI18n() などの戻り値の関数（t・tm・te・rt・tc・d・n）と、その別名・`$t` などの全体の関数・`$i18n` などの
# オブジェクトへの参照を字句の上で全て数え、参照ごとに「番人が照合した」と説明できるかを確かめる。
#   呼び出し（`f(`・`f?.(`・`f<T>(`・`obj.f(`・`obj.f?.(`）: 同じ位置の呼び出しが番人の索引にあること
#   別名を作る（`const m = tm`・`const m = i18n.tm`・分割代入の別名）: 番人も同じ元の関数の別名として追えていること
#   値として使う（引数・戻り値・オブジェクトの値など、上のどれでもない参照）: 番人には説明できないので常に「要対応」
#   書式の関数（d・n）はメッセージのキーを取らないので数えるだけ
# 番人の索引にある呼び出しが、ここで数えた参照より多いのはかまわない（番人は名前だけで翻訳関数とみなす分、広い）。

NAIVE_FUNCS = {"t": "t", "tc": "t", "tm": "tm", "te": "te", "rt": "rt", "d": "d", "n": "n"}
NAIVE_GLOBALS = {"$t": "t", "$tc": "t", "$tm": "tm", "$te": "te", "$rt": "rt", "$d": "d", "$n": "n"}
NAIVE_FORMAT = {"d", "n"}
NAIVE_ID = r"[A-Za-z_$][\w$]*"
NAIVE_ID_RE = re.compile(NAIVE_ID)


def naive_clean(text):
    """同じ長さの本文。コメントと文字列の中身（テンプレート文字列の地の部分を含む）を空白にし、補間の中の式は残す。"""
    out = list(text)
    n = len(text)

    def blank(a, b):
        for k in range(a, min(b, n)):
            if out[k] != "\n":
                out[k] = " "

    def code(i, interp):
        depth = 0
        while i < n:
            c = text[i]
            if text.startswith("//", i):
                j = text.find("\n", i)
                j = n if j < 0 else j
                blank(i, j)
                i = j
                continue
            if text.startswith("/*", i):
                j = text.find("*/", i + 2)
                j = n if j < 0 else j + 2
                blank(i, j)
                i = j
                continue
            if c in "'\"":
                j = i + 1
                while j < n and text[j] != c and text[j] != "\n":
                    j += 2 if text[j] == "\\" else 1
                blank(i, j + 1)
                i = j + 1
                continue
            if c == "`":
                i = template(i)
                continue
            if interp:
                if c == "{":
                    depth += 1
                elif c == "}":
                    if depth == 0:
                        blank(i, i + 1)
                        return i + 1
                    depth -= 1
            i += 1
        return i

    def template(i):
        blank(i, i + 1)
        i += 1
        while i < n and text[i] != "`":
            if text[i] == "\\":
                blank(i, i + 2)
                i += 2
                continue
            if text.startswith("${", i):
                blank(i, i + 2)
                i = code(i + 2, True)
                continue
            blank(i, i + 1)
            i += 1
        blank(i, i + 1)
        return i + 1

    code(0, False)
    return "".join(out)


def _naive_skip_ws(s, i):
    while i < len(s) and s[i].isspace():
        i += 1
    return i


def _naive_prev(s, i):
    """i より前の空白でない文字の位置（無ければ -1）。"""
    i -= 1
    while i >= 0 and s[i].isspace():
        i -= 1
    return i


def _naive_parens_end(s, i):
    """s[i] == '(' の対応する閉じ括弧の次の位置。"""
    depth = 0
    for k in range(i, len(s)):
        if s[k] in "([{":
            depth += 1
        elif s[k] in ")]}":
            depth -= 1
            if depth == 0:
                return k + 1
    return len(s)


def _naive_expr_end(s, i):
    """矢印関数の本体（i から）の終わり。`{` なら対応する `}` の次、式なら深さ 0 の `,` `;` か外側の閉じ括弧まで。"""
    k = _naive_skip_ws(s, i)
    if k < len(s) and s[k] == "{":
        return _naive_parens_end(s, k)
    depth = 0
    while k < len(s):
        c = s[k]
        if c in "([{":
            depth += 1
        elif c in ")]}":
            if depth == 0:
                return k
            depth -= 1
        elif depth == 0 and c in ",;":
            return k
        k += 1
    return len(s)


def _naive_block_end(s, i):
    """i を囲むブロック（`{ ... }`）の終わり。囲むブロックが無ければ本文の終わり。"""
    depth = 0
    for k in range(i - 1, -1, -1):
        c = s[k]
        if c in ")]}":
            depth += 1
        elif c in "([{":
            if depth == 0:
                return _naive_parens_end(s, k) if c == "{" else len(s)
            depth -= 1
    return len(s)


def _naive_after_callee(s, i):
    """関数の名前の直後 i からの、呼び出しの開き括弧の位置（`?.(`・`<T>(` を含む）。呼び出しでなければ None。"""
    k = _naive_skip_ws(s, i)
    if s.startswith("?.", k):
        k = _naive_skip_ws(s, k + 2)
    elif k < len(s) and s[k] == "<":
        depth, j = 0, k
        while j < len(s):
            if s[j] == "<":
                depth += 1
            elif s[j] == ">":
                depth -= 1
                if depth == 0:
                    break
            elif s[j] in ";\n{}":
                return None
            j += 1
        k = _naive_skip_ws(s, j + 1)
    return k if k < len(s) and s[k] == "(" else None


def _naive_member(s, i):
    """オブジェクトの名前の直後 i からの `.名前` / `?.名前`（`.global` は飛ばす）。(名前, 名前の位置, 名前の後) か None。"""
    while True:
        k = _naive_skip_ws(s, i)
        if s.startswith("?.", k):
            k += 2
        elif k < len(s) and s[k] == ".":
            k += 1
        else:
            return None
        k = _naive_skip_ws(s, k)
        m = NAIVE_ID_RE.match(s, k)
        if not m:
            return None
        if m.group(0) == "global":
            i = m.end()
            continue
        return m.group(0), m.start(), m.end()


class NaiveScope:
    """1 つのファイルの素朴な束縛: 翻訳関数の名前 {名前: 元の関数}・オブジェクトの名前・束縛の位置・別名の右辺の位置。"""

    def __init__(self):
        self.funcs = dict(NAIVE_GLOBALS)
        self.objs = {"$i18n"}
        self.sites = set()       # 束縛する名前の位置（参照として数えない）
        self.sources = []        # [(a, b)]: 束縛の右辺の useI18n() などの範囲（参照として数えない）
        self.alias_rhs = {}      # 右辺の参照の位置 → 別名
        self.alias_sites = {}    # 分割代入の別名の位置 → 別名（`{ tm: m }` の m）
        self.shadows = []        # [(名前, a, b)]: 同じ名前を別の値に束縛し直した範囲（`(t) => t.id` など）

    def obj_expr(self, s, i):
        """s[i:] が useI18n(...) / ...$i18n / オブジェクトの名前で始まるなら、その終わり。"""
        m = NAIVE_ID_RE.match(s, i)
        if not m:
            return None
        k = m.end()
        name = m.group(0)
        if name == "await":
            return self.obj_expr(s, _naive_skip_ws(s, k))
        if name == "useI18n":
            p = _naive_skip_ws(s, k)
            return _naive_parens_end(s, p) if p < len(s) and s[p] == "(" else None
        if name in self.objs:
            end = k
            while True:
                mem = _naive_member(s, end)
                if mem is None or mem[0] in NAIVE_FUNCS:
                    return end
                if mem[0] in self.objs:
                    end = mem[2]
                    continue
                return end
        # useNuxtApp().$i18n / nuxtApp.$i18n
        end = k
        while True:
            p = _naive_skip_ws(s, end)
            if p < len(s) and s[p] == "(":
                end = _naive_parens_end(s, p)
                continue
            mem = _naive_member(s, end)
            if mem is None:
                return None
            if mem[0] == "$i18n":
                return mem[2]
            end = mem[2]

    def learn(self, s, base):
        changed = False
        for m in re.finditer(r"\b(?:const|let|var)\s+", s):
            k = m.end()
            if k < len(s) and s[k] == "{":
                close = s.find("}", k)
                if close < 0:
                    continue
                eq = _naive_skip_ws(s, close + 1)
                if eq < len(s) and s[eq] == ":":
                    tm_ = re.compile(r":[^=;\n]{0,120}").match(s, eq)
                    eq = tm_.end() if tm_ else -1
                if eq < 0 or eq >= len(s) or s[eq] != "=" or s[eq + 1:eq + 2] in ("=", ">"):
                    continue
                src = _naive_skip_ws(s, eq + 1)
                for dm in re.finditer(r"(?<![\w$])\$i18n(?![\w$])(?!\s*:)", s[k + 1:close]):
                    self.sites.add(base + k + 1 + dm.start())
                    if "$i18n" not in self.objs:
                        self.objs.add("$i18n")
                end = self.obj_expr(s, src)
                if end is None:
                    continue
                self.sources.append((base + src, base + end))
                for em in re.finditer(r"(%s)\s*(?::\s*(%s))?" % (NAIVE_ID, NAIVE_ID), s[k + 1:close]):
                    key, alias = em.group(1), em.group(2) or em.group(1)
                    pos = base + k + 1 + (em.start(2) if em.group(2) else em.start(1))
                    self.sites.add(base + k + 1 + em.start(1))
                    self.sites.add(pos)
                    if key in NAIVE_FUNCS and alias != key and NAIVE_FUNCS[key] not in NAIVE_FORMAT:
                        self.alias_sites[pos] = alias
                    if key in NAIVE_FUNCS and self.funcs.get(alias) != NAIVE_FUNCS[key]:
                        self.funcs[alias] = NAIVE_FUNCS[key]
                        changed = True
                continue
            nm = NAIVE_ID_RE.match(s, k)
            if not nm:
                continue
            eq = _naive_skip_ws(s, nm.end())
            if eq < len(s) and s[eq] == ":":
                tm_ = re.compile(r":[^=;\n]{0,120}").match(s, eq)
                eq = tm_.end() if tm_ else -1
            if eq < 0 or eq >= len(s) or s[eq] != "=" or s[eq + 1:eq + 2] in ("=", ">"):
                continue
            src = _naive_skip_ws(s, eq + 1)
            name = nm.group(0)
            rm = NAIVE_ID_RE.match(s, src)
            # const m = tm（翻訳関数の別名）
            if rm and rm.group(0) in self.funcs and self._ends(s, rm.end()):
                self.sites.add(base + nm.start())
                self.alias_rhs[base + rm.start()] = name
                if self.funcs.get(name) != self.funcs[rm.group(0)]:
                    self.funcs[name] = self.funcs[rm.group(0)]
                    changed = True
                continue
            end = self.obj_expr(s, src)
            if end is None:
                continue
            mem = _naive_member(s, end)
            # const m = i18n.tm（オブジェクトの翻訳関数の別名）
            if mem and mem[0] in NAIVE_FUNCS and self._ends(s, mem[2]):
                self.sites.add(base + nm.start())
                self.sources.append((base + src, base + end))
                self.alias_rhs[base + mem[1]] = name
                if self.funcs.get(name) != NAIVE_FUNCS[mem[0]]:
                    self.funcs[name] = NAIVE_FUNCS[mem[0]]
                    changed = True
                continue
            # const i18n = useI18n()（オブジェクト）
            if self._ends(s, end):
                self.sites.add(base + nm.start())
                self.sources.append((base + src, base + end))
                if name not in self.objs:
                    self.objs.add(name)
                    changed = True
        return changed

    def learn_shadows(self, s, base):
        """翻訳関数・オブジェクトと同じ名前を、関数の引数や入れ子の宣言で束縛し直した範囲を集める。"""
        names = {n for n in self.funcs if not n.startswith("$")} | {n for n in self.objs if not n.startswith("$")}
        if not names:
            return
        alt = "|".join(re.escape(n) for n in sorted(names))
        for m in re.finditer(r"(?<![\w$.])(%s)\s*=>" % alt, s):
            if base + m.start() not in self.sites:
                self.shadows.append((m.group(1), base + m.start(), base + _naive_expr_end(s, m.end())))
        for m in re.finditer(r"\(([^()]*)\)\s*(?::[^=;()]{0,120})?=>", s):
            for pm in re.finditer(r"(?<![\w$.:])(%s)(?![\w$])" % alt, m.group(1)):
                self.shadows.append((pm.group(1), base + m.start(), base + _naive_expr_end(s, m.end())))
        for m in re.finditer(r"\bfunction\b[^(]*\(([^()]*)\)", s):
            brace = s.find("{", m.end())
            end = _naive_parens_end(s, brace) if brace >= 0 else len(s)
            for pm in re.finditer(r"(?<![\w$.:])(%s)(?![\w$])" % alt, m.group(1)):
                self.shadows.append((pm.group(1), base + m.start(), base + end))
        for m in re.finditer(r"\b(?:const|let|var)\s+(%s)(?![\w$])|\bcatch\s*\(\s*(%s)(?![\w$])" % (alt, alt), s):
            g = 1 if m.group(1) else 2
            if base + m.start(g) in self.sites:
                continue
            self.shadows.append((m.group(g), base + m.start(), base + _naive_block_end(s, m.start())))

    def shadowed(self, name, p):
        return any(n == name and a <= p < b for n, a, b in self.shadows)

    @staticmethod
    def _ends(s, i):
        k = i
        while k < len(s) and s[k] in " \t\r!":
            k += 1
        if re.match(r"(?:as|satisfies)\b", s[k:k + 10]):
            return True  # 型の注釈（値は変わらない）
        return k >= len(s) or s[k] in ";\n),}"

    def events(self, s, base):
        """[(位置, 種類, 名前)]。"""
        out = []
        for m in NAIVE_ID_RE.finditer(s):
            name, p = m.group(0), base + m.start()
            if p in self.alias_sites:
                out.append((p, "alias", self.alias_sites[p]))
                continue
            if p in self.alias_rhs:
                out.append((p, "alias", self.alias_rhs[p]))
                continue
            if p in self.sites or any(a <= p < b for a, b in self.sources) or self.shadowed(name, p):
                continue
            if re.search(r"\btypeof\s+$", s[max(0, m.start() - 10):m.start()]):
                continue  # 型の問い合わせ（関数を渡さない）
            prev = _naive_prev(s, m.start())
            if prev >= 0 and s[prev] == "." and name not in ("$i18n",):
                continue
            nxt = _naive_skip_ws(s, m.end())
            if prev >= 0 and s[prev] in "{," and nxt < len(s) and s[nxt] == ":" and not s.startswith("::", nxt):
                continue  # オブジェクトのキー
            if name in self.funcs:
                c = self.funcs[name]
                if _naive_after_callee(s, m.end()) is not None:
                    out.append((p, "format" if c in NAIVE_FORMAT else "call", c))
                elif p in self.alias_rhs:
                    out.append((p, "alias", self.alias_rhs[p]))
                elif c not in NAIVE_FORMAT:
                    out.append((p, "value", name))
                continue
            if name in self.objs or name == "useI18n":
                end = m.end()
                if name == "useI18n":
                    q = _naive_skip_ws(s, end)
                    if q >= len(s) or s[q] != "(":
                        continue  # import の名前など
                    end = _naive_parens_end(s, q)
                mem = _naive_member(s, end)
                while mem is not None and mem[0] in self.objs:
                    mem = _naive_member(s, mem[2])
                if mem is not None:
                    if mem[0] in NAIVE_FUNCS:
                        c = NAIVE_FUNCS[mem[0]]
                        mp = base + mem[1]
                        if _naive_after_callee(s, mem[2]) is not None:
                            out.append((mp, "format" if c in NAIVE_FORMAT else "call", c))
                        elif mp in self.alias_rhs:
                            out.append((mp, "alias", self.alias_rhs[mp]))
                        elif c not in NAIVE_FORMAT:
                            out.append((mp, "value", name + "." + mem[0]))
                    continue  # locale など翻訳関数でないプロパティ
                out.append((p, "value", name))
        return out


def naive_script_events(code, scope=None, base=0):
    """スクリプト 1 つの参照の一覧（試験用の入口。scope を渡せばファイルの束縛を共有する）。"""
    scope = scope or NaiveScope()
    s = naive_clean(code)
    for _ in range(6):
        if not scope.learn(s, base):
            break
    scope.learn_shadows(s, base)
    return scope.events(s, base)


NAIVE_TAG_RE = re.compile(r"""<[A-Za-z][\w\-.:]*((?:[^>"']|"[^"]*"|'[^']*')*)>""")
NAIVE_ATTR_RE = re.compile(r"""([^\s=/>"']+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")


def naive_template_events(tpl, funcs, objs, scope=None):
    """テンプレートの参照の一覧。HTML のコメント・静的な属性値（keypath を除く）・地の文は数えない。"""
    scope = scope or NaiveScope()
    scope.funcs.update(funcs)
    scope.objs.update(objs)
    out = []
    tpl = re.sub(r"<!--.*?-->", lambda m: " " * len(m.group(0)), tpl, flags=re.S)
    for tm in NAIVE_TAG_RE.finditer(tpl):
        for am in NAIVE_ATTR_RE.finditer(tm.group(1)):
            name = am.group(1)
            gi = 2 if am.group(2) is not None else 3
            value, vpos = am.group(gi), tm.start(1) + am.start(gi)
            if re.sub(r"^(?::|v-bind:)", "", name) == KEYPATH:
                out.append((vpos, "keypath", KEYPATH))
            if name.startswith((":", "@", "#", "v-")):
                c = naive_clean(value)
                scope.learn_shadows(c, vpos)
                out += scope.events(c, vpos)
    rest = NAIVE_TAG_RE.sub(lambda m: " " * len(m.group(0)), tpl)
    for mm in re.finditer(r"\{\{(.*?)\}\}", rest, re.S):
        c = naive_clean(mm.group(1))
        scope.learn_shadows(c, mm.start(1))
        out += scope.events(c, mm.start(1))
    return out


def naive_file_events(sf):
    scope = NaiveScope()
    chunks = [(naive_clean(body), off) for off, body in sf.scripts]
    for _ in range(6):
        if not any([scope.learn(s, off) for s, off in chunks]):
            break
    for s, off in chunks:
        scope.learn_shadows(s, off)
    out = []
    for s, off in chunks:
        out += scope.events(s, off)
    if sf.is_vue:
        out += naive_template_events(sf.template, {}, set(), scope)
    return out, scope


def reconcile(rel, idx, sf):
    """{(ファイル, 対象): 件数}: 素朴な走査で数えた参照のうち、番人が照合したと説明できないもの。"""
    guard = {a[4] for a in idx.t_args if a[4] is not None}
    events, _scope = naive_file_events(sf)
    out = {}

    def add(target):
        out[(rel, target)] = out.get((rel, target), 0) + 1
    for pos, kind, name in events:
        if kind in ("call", "keypath"):
            if pos not in guard:
                add(f"<数え合わせ {name}: 番人が取りこぼした呼び出し>")
        elif kind == "alias":
            if idx.aliases.get(name) != canonical(_scope.funcs.get(name, "")):
                add(f"<数え合わせ 別名 {name}: 番人が追えない>")
        elif kind == "value":
            add(f"<数え合わせ 参照 {name}: 値として使う>")
    return out


def is_passthrough(idx, arg, sid, pos):
    """許可リストの形の包み（下の FileIndex._wrappers）の中の、引数をそのまま渡す呼び出しか。"""
    return (sid, pos) in idx.passthrough


def scan_fe(root, ctx):
    """({キー: 参照する到達ファイルの集合}, {(ファイル, 式): 件数})。"""
    fe = os.path.normpath(os.path.join(root, FE_REL))
    files = scl.load_files(fe)
    widgets = os.path.join(root, WIDGETS_REL)
    skip = scl.widget_files(fe, scl._read(root, WIDGETS_REL)) if os.path.isfile(widgets) else set()
    entries = scl.entry_files(fe, scl._read(root, SCOPE_IN_ROUTES_REL))
    refs, dynamic = {}, {}
    for p in sorted(scl.reached_files(fe, files, entries, skip)):
        sf = files[p]
        rel = os.path.relpath(p, fe).replace(os.sep, "/")
        idx = FileIndex(sf, rel)
        res = Resolver(idx, ctx)
        keys = set()
        # 翻訳関数・keypath: 解けたら照合、解けなければ動的キー
        for arg, name, sid, pos, _abs in idx.t_args:
            res.site = (sid, pos)
            if is_passthrough(idx, arg, sid, pos):
                continue  # 翻訳関数の包みの中の素通し（包みの呼び出し側を翻訳関数の呼び出しとして照合している）
            pats = res.text(arg)
            if pats is None:
                k = (rel, display_of(arg))
                dynamic[k] = dynamic.get(k, 0) + 1
                continue
            for pat in pats:
                keys.update(ctx.match(pat, subtree=name in SUBTREE_CALLS))
        res.site = None
        # 数え合わせ: 素朴な走査と件数が合わない呼び出しは、全て動的キーとして台帳へ
        for k, n in reconcile(rel, idx, sf).items():
            dynamic[k] = dynamic.get(k, 0) + n
        # 翻訳関数に渡さない文字列: `.` を含み実在のキーに当たるもの（テンプレートは解けたものだけ）
        for sid, (s, kind, *_rest) in enumerate(idx.segs):
            if kind in ("keypath", "keypath-bound"):
                continue
            lits = [(0, len(s.text), s.text)] if kind == "static" else s.lits
            html = kind == "static" or idx.in_template(sid)
            if kind in ("script", "code"):
                regexes = regex_literal_spans(s.masked)
                for m in re.finditer(r"\\u", s.masked):
                    if not any(a <= m.start() < b for a, b in regexes):
                        k = (rel, "<字句 識別子のエスケープ>")
                        dynamic[k] = dynamic.get(k, 0) + 1
            for la, _b, v in lits:
                res.site = (sid, la)
                classes = {lexical_class(part, html) for part in re.split(r"\x00[^\x01]*\x01", v)}
                if "nokey" in classes:
                    continue
                if "unknown" in classes:
                    if (rel, display(v)) in dynamic:
                        continue  # 同じ文字列を翻訳関数の引数として動的キー（要対応）に載せている
                    k = (rel, "<字句 復号しない文字列: " + display(v) + ">")
                    dynamic[k] = dynamic.get(k, 0) + 1
                    continue
                if "\x00" not in v:
                    if "." in v and v in ctx.msgs:
                        keys.add(v)
                    continue
                pats = res.concat([("lit", v)], 0, frozenset())
                for pat in pats or ():
                    if "." in pat.split(WILD)[0] or ("." in pat and WILD not in pat.split(".")[0]):
                        keys.update(ctx.match(pat))
        for k in keys:
            refs.setdefault(k, set()).add(rel)
    return refs, dynamic


# ---------------------------------------------------------------------------------------------
# BE: 分類表
# ---------------------------------------------------------------------------------------------



def read_rel(root, rel):
    path = os.path.join(root, rel)
    if not os.path.isfile(path):
        raise SystemExit(f"BE の分類表を読めない: {rel}（移動・改名したら scope_out_mentions.py も直すこと）")
    with open(path, encoding="utf-8") as f:
        return f.read()


# Java の分類表は、解釈できる宣言の形を表にする（許可リスト）。表に無い形なら検査を止める。
#   Set.of("a", ...) / List.of("a", ...) / Stream.of("a", ...)                       → 文字列の集合
#   Map.ofEntries(Map.entry(キー, "値"), ...) / Map.of("キー", "値", ...)           → キーの集合（キーは文字列か enum 定数）
#   EnumSet.of(定数, ...)                                                             → enum 定数の集合
#   Stream.concat(同じファイルの定数.stream(), 上のどれか).toList()                   → 両方の和集合
#   enum の定数の並び: `定数`・`定数(引数)`・`定数 { 本体 }` をカンマで並べ、`;` で終わる
JAVA_TOKEN_RE = re.compile(r'"""(?:.|\n)*?"""|"(?:[^"\\\n]|\\.)*"|\'(?:[^\'\\\n]|\\.)*\'|//[^\n]*|/\*.*?\*/'
                           r'|[A-Za-z_$][\w$]*|\d[\w.]*|\S', re.S)


class JavaShapeError(Exception):
    pass


def java_tokens(text):
    return [t for t in JAVA_TOKEN_RE.findall(text) if not t.startswith(("//", "/*"))]


JAVA_ESCAPES = {"b": "\b", "t": "\t", "n": "\n", "f": "\f", "r": "\r", "s": " ", '"': '"', "'": "'", "\\": "\\"}


def java_unicode_pretranslate(text):
    """JLS 3.3: 字句の前に `\\uXXXX`（直前の `\\` が偶数個のとき）を置き換える。"""
    def sub(m):
        if len(m.group(1)) % 2:
            return m.group(0)
        return m.group(1) + chr(int(m.group(2), 16))
    return re.sub(r"(\\*)\\u+([0-9A-Fa-f]{4})", sub, text)


def java_decode(body, rel):
    """文字列の中身のエスケープを JLS 3.10.7 のとおり戻す。表に無いエスケープなら止める。"""
    out, i = [], 0
    while i < len(body):
        c = body[i]
        if c != "\\":
            out.append(c)
            i += 1
            continue
        nxt = body[i + 1:i + 2]
        if nxt in JAVA_ESCAPES:
            out.append(JAVA_ESCAPES[nxt])
            i += 2
            continue
        m = re.match(r"[0-3][0-7]{0,2}|[0-7]{1,2}", body[i + 1:])
        if m:
            out.append(chr(int(m.group(0), 8)))
            i += 1 + m.end()
            continue
        if nxt == "\n":  # テキストブロックの行の継続
            i += 2
            continue
        raise SystemExit(f"解釈できない Java のエスケープ: {rel}: \\{nxt}")
    return "".join(out)


def java_string_values(text, rel):
    """Java のソースの文字列リテラルの値（コメントの中は除く。文字列とコメントは同じ字句処理で切り分ける）。
    テキストブロックは中身の前後の空白を除いた値も入れる（等しいかの判定を広く当てる側）。"""
    out = []
    for tok in JAVA_TOKEN_RE.findall(java_unicode_pretranslate(text)):
        if tok.startswith('"""'):
            body = tok[3:-3]
            body = body[body.index("\n") + 1:] if "\n" in body else body
            out.append(java_decode(body, rel).strip())
        elif tok.startswith('"'):
            out.append(java_decode(tok[1:-1], rel))
    return out


def java_string(tok):
    if len(tok) >= 2 and tok[0] == '"' and tok[-1] == '"' and not tok.startswith('"""'):
        return re.sub(r"\\(.)", r"\1", tok[1:-1])
    return None


def java_expect(toks, i, *words):
    for k, w in enumerate(words):
        if i + k >= len(toks) or toks[i + k] != w:
            raise JavaShapeError(f"{' '.join(words)} の形でない: {' '.join(toks[i:i + 6])}")
    return i + len(words)


def java_args(toks, i):
    """toks[i] == '(' の引数を深さ 0 のカンマで分けた [[字句]] と、閉じ括弧の次の位置。"""
    i = java_expect(toks, i, "(")
    items, cur, depth = [], [], 0
    while i < len(toks):
        tok = toks[i]
        if tok in "([{":
            depth += 1
        elif tok in ")]}":
            if depth == 0:
                if cur or items:
                    items.append(cur)
                return items, i + 1
            depth -= 1
        if tok == "," and depth == 0:
            items.append(cur)
            cur = []
        else:
            cur.append(tok)
        i += 1
    raise JavaShapeError("括弧が閉じていない")


def java_atom(item, allow_ident):
    if len(item) == 1 and java_string(item[0]) is not None:
        return java_string(item[0])
    if allow_ident and len(item) == 1 and re.fullmatch(r"[A-Z][A-Z0-9_]*", item[0]):
        return item[0]
    raise JavaShapeError(f"文字列{'か定数' if allow_ident else ''}でない: {' '.join(item)}")


def java_expr(toks, i):
    """(値の集合, 参照する同じファイルの定数の集合, 次の位置)。"""
    head = toks[i:i + 3]
    if head in (["Set", ".", "of"], ["List", ".", "of"], ["Stream", ".", "of"]):
        items, i = java_args(toks, i + 3)
        return {java_atom(x, False) for x in items}, set(), i
    if head == ["EnumSet", ".", "of"]:
        items, i = java_args(toks, i + 3)
        return {java_atom(x, True) for x in items if not java_string(x[0] if x else "")}, set(), i
    if head == ["Map", ".", "ofEntries"]:
        items, i = java_args(toks, i + 3)
        keys = set()
        for x in items:
            if x[:3] != ["Map", ".", "entry"]:
                raise JavaShapeError("Map.entry でない要素")
            pair, k = java_args(x, 3)
            if k != len(x) or len(pair) != 2:
                raise JavaShapeError("Map.entry(キー, 値) の形でない")
            keys.add(java_atom(pair[0], True))
            java_atom(pair[1], False)
        return keys, set(), i
    if head == ["Map", ".", "of"]:
        items, i = java_args(toks, i + 3)
        if len(items) % 2:
            raise JavaShapeError("Map.of の引数が対になっていない")
        for x in items[1::2]:
            java_atom(x, False)
        return {java_atom(x, True) for x in items[0::2]}, set(), i
    if head == ["Stream", ".", "concat"]:
        items, k = java_args(toks, i + 3)
        if len(items) != 2 or len(items[0]) != 5 or items[0][1:] != [".", "stream", "(", ")"]:
            raise JavaShapeError("Stream.concat(定数.stream(), ...) の形でない")
        values, refs, j = java_expr(items[1], 0)
        if j != len(items[1]):
            raise JavaShapeError("Stream.concat の 2 つ目を読めない")
        k = java_expect(toks, k, ".", "toList", "(", ")")
        return values, refs | {items[0][0]}, k
    raise JavaShapeError(f"表に無い宣言の形: {' '.join(toks[i:i + 6])}")


def java_values(text, name, rel, seen=frozenset()):
    """宣言 `name = ...;` の値（同じファイルの定数の参照は辿る）。表に無い形なら止まる。"""
    if "\\" in text:
        # 字句の許可リスト: 分類表にエスケープ（`\\uXXXX` は字句の前に置き換わる）があれば、復号せずに止める
        raise SystemExit(f"BE の分類表にエスケープ（\\）がある（復号しない）: {rel}")
    toks = java_tokens(text)
    assigns = [k for k in range(len(toks) - 1) if toks[k] == name and toks[k + 1] == "="]
    if len(assigns) > 1:
        raise SystemExit(f"BE の分類表の {name} に代入が 2 つ以上ある（解釈できない）: {rel}")
    for k in assigns:
            try:
                values, refs, j = java_expr(toks, k + 2)
                if j >= len(toks) or toks[j] != ";":
                    raise JavaShapeError("宣言が ; で終わらない")
            except JavaShapeError as e:
                raise SystemExit(f"解釈できない BE の分類表の形: {rel} の {name}: {e}。"
                                 "scope_out_mentions.py の Java の許可リストに形を足すこと")
            for r in refs:
                if r in seen:
                    raise SystemExit(f"BE の分類表の参照が循環している: {rel} の {name}")
                values |= java_values(text, r, rel, seen | {name})
            return values
    raise SystemExit(f"BE の分類表に {name} が無い: {rel}")


def java_strings(text, name, rel, keys_only=False):
    """宣言の文字列（Map はキー）。keys_only は呼び出し側の意図の印（Map 以外でも同じ値を返す）。"""
    return java_values(text, name, rel)


def java_idents(text, name, rel):
    """宣言の中の enum 定数（EnumSet.of(A, B) / Map.entry(A, "x")）。"""
    return java_values(text, name, rel)


def enum_constants(text):
    """enum の定数の並び。表に無い形（注釈の付いた定数など）なら止まる。"""
    toks = java_tokens(text)
    try:
        k = toks.index("enum")
        k = toks.index("{", k) + 1
    except ValueError:
        raise SystemExit("enum の宣言が無い")
    out = []
    while k < len(toks) and toks[k] != ";":
        if not re.fullmatch(r"[A-Z][A-Z0-9_]*", toks[k]):
            raise SystemExit(f"解釈できない enum の定数の形: {' '.join(toks[k:k + 6])}")
        out.append(toks[k])
        k += 1
        if k < len(toks) and toks[k] == "(":
            _items, k = java_args(toks, k)
        if k < len(toks) and toks[k] == "{":
            depth = 0
            while k < len(toks):
                depth += toks[k] == "{"
                depth -= toks[k] == "}"
                k += 1
                if depth == 0:
                    break
        if k < len(toks) and toks[k] == ",":
            k += 1
            continue
        if k < len(toks) and toks[k] in (";", "}"):
            break
        raise SystemExit(f"解釈できない enum の定数の形: {' '.join(toks[k:k + 6])}")
    return out


# SQL は解釈できる形を表にする（許可リスト）。文の識別は文の種類ではなく対象の表名で行う: 対象の表名
# （大文字小文字・バッククォート・スキーマ名の修飾を問わない）が字句として出てくる文を全て拾い、下の表の形として
# 解釈できた文だけを通す。それ以外は検査を止める。拾った文の数は、別の数え方（コメントと文字列を伏せて `;` で
# 分けた塊のうち表名が出てくるもの）と数え合わせる。
# 対象の表へ書く文:
#   INSERT [IGNORE] [INTO] 表 (列, ...) VALUES (値, ...)[, (値, ...)]* [ON DUPLICATE KEY UPDATE 対象の列以外 = ...]
#   INSERT [IGNORE] [INTO] 表 (列, ...) SELECT 値, ... [FROM DUAL] [WHERE [NOT] EXISTS (...)]
#                                      [UNION [ALL] SELECT 値, ... [FROM DUAL] [WHERE [NOT] EXISTS (...)]]*
#   UPDATE 表 SET 対象の列以外 = ... [WHERE ...]（別名・JOIN の無い単表の UPDATE だけ）
#   CREATE TABLE [IF NOT EXISTS] 表 (定義) [表の設定]（行は入らない。SELECT・LIKE・AS を含むものは表に無い）
#   対象の列の値は文字列のリテラルであること。値の数は列の数と同じであること。
# 対象の表を読むだけの文（表名は FROM / JOIN / REFERENCES の直後か、`表.列` の修飾としてだけ出てくること）:
#   INSERT / REPLACE [INTO] 別の表 ...、CREATE TABLE 別の表 ...、ALTER TABLE 別の表 ...、SELECT ...、SET ...
#   UPDATE 別の表 [別名] JOIN 表 ... SET 別名.列 = ...（代入は全て、対象の表以外の別名で修飾すること）
#   DELETE FROM 別の表 ... / DELETE 別名[, ...] FROM ...（消す先に対象の表・その別名を含まないこと）
# 字句の許可リスト（SQL）:
#   消してよいコメントは `--`・`#`・`/* */` のうち `/*!`（実行されるコメント）と `/*+`（ヒント）で始まらないものだけ。
#   `/*!` / `/*+` は、中に対象の表名があるか、対象の表に触れる文の中にあれば止める。それ以外は読み飛ばす。
#   文字列は `'...'`（値として読むのは中身が SQL_VALUE_RE の文字だけのもの。`\`・`''` があれば止める）。
#   `"..."` は値として読まない。文字列の中に対象の表名があれば、information_schema の `table_name = '表'` の形でなければ止める。
#   識別子の引用は `` `...` ``（中の `` `` `` も含める）。Flyway のプレースホルダ `${...}` が本文にあれば止める。
SQL_TOKEN_RE = re.compile(r"'(?:[^'\\]|''|\\.)*'|\"(?:[^\"\\]|\"\"|\\.)*\"|`(?:[^`]|``)*`"
                          r"|/\*[!+].*?\*/|/\*.*?\*/|--[^\n]*|#[^\n]*|\$\{[^}]*\}"
                          r"|[A-Za-z_][\w$]*|\d+(?:\.\d+)?|\S", re.S)
SQL_VALUE_RE = re.compile(r"[A-Za-z0-9_.\-]*")


def sql_tokens(text):
    """全ての字句（コメントを含む）。"""
    return SQL_TOKEN_RE.findall(text)


def sql_is_comment(tok):
    """消してよい普通のコメントか。"""
    if tok.startswith(("/*!", "/*+")):
        return False
    return tok.startswith(("--", "#")) or (tok.startswith("/*") and tok.endswith("*/") and len(tok) >= 4)


def sql_statements(text):
    """普通のコメントを除いた字句の列を文ごとに分ける（実行されるコメント・ヒントは字句として残す）。"""
    out, cur = [], []
    for tok in sql_tokens(text):
        if sql_is_comment(tok):
            continue
        if tok == ";":
            if cur:
                out.append(cur)
            cur = []
        else:
            cur.append(tok)
    if cur:
        out.append(cur)
    return out


def sql_name(tok):
    """識別子の名前（`` `...` `` の引用を外し、中の `` `` `` を戻し、小文字にする）。"""
    return tok[1:-1].replace("``", "`").lower() if tok.startswith("`") and len(tok) >= 2 else tok.lower()


def sql_string(tok):
    """`'...'` の中身。中身が許可リストの文字（SQL_VALUE_RE）でなければ（`\\`・`''` を含む）SqlShapeError。"""
    if len(tok) >= 2 and tok[0] == "'" and tok[-1] == "'":
        if not SQL_VALUE_RE.fullmatch(tok[1:-1]):
            raise SqlShapeError(f"値の文字列が許可リストの文字でない（復号しない）: {tok[:40]}")
        return tok[1:-1]
    return None


class SqlShapeError(Exception):
    pass


def sql_group(toks, i):
    """toks[i] == '(' の括弧の中を、深さ 0 のカンマで分けた [[字句]] と、閉じ括弧の次の位置。"""
    if i >= len(toks) or toks[i] != "(":
        raise SqlShapeError("括弧が無い")
    items, cur, depth, k = [], [], 0, i + 1
    while k < len(toks):
        tok = toks[k]
        if tok == "(":
            depth += 1
        elif tok == ")":
            if depth == 0:
                items.append(cur)
                return items, k + 1
            depth -= 1
        elif tok == "," and depth == 0:
            items.append(cur)
            cur = []
            k += 1
            continue
        cur.append(tok)
        k += 1
    raise SqlShapeError("括弧が閉じていない")


def sql_assigned(toks, i, keyword):
    """toks[i:] の `[SET] [修飾.]列 = 式, ...`（WHERE まで）で書き換える (修飾か None, 列) の一覧。"""
    if keyword is not None:
        i = sql_kw(toks, i, keyword)
        if i is None:
            raise SqlShapeError(f"{keyword} が無い")
    names, depth, start = [], 0, True
    for k in range(i, len(toks)):
        tok = toks[k]
        if depth == 0 and tok.upper() == "WHERE":
            break
        if start:
            if k + 3 < len(toks) and toks[k + 1] == "." and toks[k + 3] == "=":
                names.append((sql_name(tok), sql_name(toks[k + 2])))
            elif k + 1 < len(toks) and toks[k + 1] == "=":
                names.append((None, sql_name(tok)))
            else:
                raise SqlShapeError("代入の形でない")
            start = False
        if tok == "(":
            depth += 1
        elif tok == ")":
            depth -= 1
        elif tok == "," and depth == 0:
            start = True
    return names


def sql_kw(toks, i, *words):
    if i + len(words) <= len(toks) and all(toks[i + k].upper() == w for k, w in enumerate(words)):
        return i + len(words)
    return None


def sql_value(item, what):
    if len(item) != 1 or sql_string(item[0]) is None:
        raise SqlShapeError(f"{what}が文字列のリテラルでない: {' '.join(item)}")
    return sql_string(item[0])


def sql_select_list(toks, i, ncols, idx):
    """SELECT の後ろの選択リストを、深さ 0 の FROM / WHERE / UNION / 文の終わりまで読む。"""
    items, cur, depth, k = [], [], 0, i
    while k < len(toks):
        tok = toks[k]
        if depth == 0 and tok.upper() in ("FROM", "WHERE", "UNION"):
            break
        if tok == "(":
            depth += 1
        elif tok == ")":
            depth -= 1
        if tok == "," and depth == 0:
            items.append(cur)
            cur = []
        else:
            cur.append(tok)
        k += 1
    items.append(cur)
    if len(items) != ncols:
        raise SqlShapeError("選択リストの数が列の数と合わない")
    value = sql_value(items[idx], "対象の列の値")
    if (j := sql_kw(toks, k, "FROM")) is not None:
        if j >= len(toks) or sql_name(toks[j]) != "dual":
            raise SqlShapeError("FROM DUAL 以外の SELECT（別の表から写す）")
        k = j + 1
    if (j := sql_kw(toks, k, "WHERE")) is not None:
        j2 = sql_kw(toks, j, "NOT")
        j = j2 if j2 is not None else j
        j = sql_kw(toks, j, "EXISTS")
        if j is None:
            raise SqlShapeError("WHERE [NOT] EXISTS (...) 以外の条件")
        _items, k = sql_group(toks, j)
    return value, k


def sql_insert_values(toks, column):
    """INSERT 文の字句 → 対象の列の値の一覧（対象の列が無ければ空）。表に無い形は SqlShapeError。"""
    k = sql_kw(toks, 0, "INSERT")
    if k is None:
        raise SqlShapeError("INSERT の形でない")
    k = sql_kw(toks, k, "IGNORE") or k
    k = sql_kw(toks, k, "INTO") or k
    _name, k, _pos = sql_table_ref(toks, k)
    cols_items, k = sql_group(toks, k)
    cols = [sql_name(c[0]) if len(c) == 1 else None for c in cols_items]
    if None in cols:
        raise SqlShapeError("列の並びを読めない")
    if column not in cols:
        return []
    idx = cols.index(column)
    values = []
    if (j := sql_kw(toks, k, "VALUES")) is not None:
        k = j
        while True:
            items, k = sql_group(toks, k)
            if len(items) != len(cols):
                raise SqlShapeError("値の数が列の数と合わない")
            values.append(sql_value(items[idx], "対象の列の値"))
            if k < len(toks) and toks[k] == ",":
                k += 1
                continue
            break
        if (j := sql_kw(toks, k, "ON", "DUPLICATE", "KEY", "UPDATE")) is not None:
            if sql_depth0(toks, j, {"WHERE"}):
                raise SqlShapeError("ON DUPLICATE KEY UPDATE の後ろに WHERE がある")
            if column in {c for _q, c in sql_assigned(toks, j, None)}:
                raise SqlShapeError("ON DUPLICATE KEY UPDATE で対象の列を書き換える")
            k = len(toks)
    elif sql_kw(toks, k, "SELECT") is not None:
        while True:
            k = sql_kw(toks, k, "SELECT")
            value, k = sql_select_list(toks, k, len(cols), idx)
            values.append(value)
            j = sql_kw(toks, k, "UNION")
            if j is None:
                break
            k = sql_kw(toks, j, "ALL") or j
            if sql_kw(toks, k, "SELECT") is None:
                raise SqlShapeError("UNION の後ろが SELECT でない")
    else:
        raise SqlShapeError("VALUES でも SELECT でもない")
    if k != len(toks):
        raise SqlShapeError(f"解釈できない続き: {' '.join(toks[k:k + 6])}")
    return values


SQL_IDENT_RE = re.compile(r"`(?:[^`]|``)*`|[A-Za-z_][\w$]*")
SQL_KEYWORDS = {"ON", "JOIN", "INNER", "LEFT", "RIGHT", "CROSS", "STRAIGHT_JOIN", "NATURAL", "SET", "WHERE", "USING",
                "FROM", "GROUP", "ORDER", "LIMIT", "UNION", "SELECT", "VALUES", "PARTITION", "USE", "FORCE", "IGNORE"}


def sql_table_ref(toks, i):
    """toks[i:] の `[スキーマ.]表` → (表名, 次の位置, 表名の字句の位置)。"""
    if i >= len(toks) or not SQL_IDENT_RE.fullmatch(toks[i]):
        raise SqlShapeError("表名が無い")
    if i + 2 < len(toks) and toks[i + 1] == "." and SQL_IDENT_RE.fullmatch(toks[i + 2]):
        return sql_name(toks[i + 2]), i + 3, i + 2
    return sql_name(toks[i]), i + 1, i


def sql_mentions(toks, table):
    """表名として出てくる字句の位置（文字列・`別名.表名` の列ではない識別子）。"""
    return [k for k, tok in enumerate(toks) if SQL_IDENT_RE.fullmatch(tok) and sql_name(tok) == table]


def sql_is_read(toks, k):
    """位置 k の表名が読むだけの位置か: FROM / JOIN / REFERENCES の直後（スキーマ名の修飾を含む）か、`表.列` の修飾。"""
    if k + 1 < len(toks) and toks[k + 1] == ".":
        return True
    h = k - 2 if k >= 2 and toks[k - 1] == "." else k
    return h >= 1 and toks[h - 1].upper() in ("FROM", "JOIN", "REFERENCES")


def sql_aliases(toks, table, mentions):
    """対象の表の名前と別名の集合（`表 [AS] 別名`）。"""
    out = {table}
    for k in mentions:
        j = k + 1
        if j < len(toks) and toks[j].upper() == "AS":
            j += 1
        if j < len(toks) and SQL_IDENT_RE.fullmatch(toks[j]) and toks[j].upper() not in SQL_KEYWORDS:
            out.add(sql_name(toks[j]))
    return out


def sql_depth0(toks, start, words):
    """toks[start:] の深さ 0 に words のどれかがあるか。"""
    depth = 0
    for tok in toks[start:]:
        depth += tok == "("
        depth -= tok == ")"
        if depth == 0 and tok.upper() in words:
            return True
    return False


def sql_statement_values(toks, table, column):
    """対象の表名が出てくる 1 つの文 → 対象の列に入る値の一覧。表に無い形は SqlShapeError。"""
    mentions = sql_mentions(toks, table)
    head = toks[0].upper()
    targets = set()  # 対象の表へ書く位置として解釈した表名の位置
    values = []
    if head in ("INSERT", "REPLACE"):
        k = 1
        if head == "INSERT":
            k = sql_kw(toks, k, "IGNORE") or k
        k = sql_kw(toks, k, "INTO") or k
        name, _next, pos = sql_table_ref(toks, k)
        if name == table:
            if head == "REPLACE":
                raise SqlShapeError("REPLACE で対象の表へ書く")
            values = sql_insert_values(toks, column)
            targets.add(pos)
    elif head == "UPDATE":
        name, k, pos = sql_table_ref(toks, 1)
        set_at = next((p for p in range(k, len(toks)) if toks[p].upper() == "SET"), None)
        if set_at is None:
            raise SqlShapeError("UPDATE に SET が無い")
        assigned = sql_assigned(toks, set_at, "SET")
        if name == table:
            if set_at != k:
                raise SqlShapeError("対象の表の UPDATE に別名・JOIN がある")
            if column in {c for _q, c in assigned}:
                raise SqlShapeError("UPDATE で対象の列を書き換える")
            targets.add(pos)
        elif any(m < set_at for m in mentions):
            aliases = sql_aliases(toks, table, [m for m in mentions if m < set_at])
            for q, _c in assigned:
                if q is None:
                    raise SqlShapeError("対象の表を JOIN した UPDATE に修飾の無い代入がある")
                if q in aliases:
                    raise SqlShapeError("UPDATE で対象の表を書き換える")
    elif head == "DELETE":
        # 許すのは `DELETE FROM 別の表 [[AS] 別名] [WHERE ...]` と `DELETE 別名[, 別名]* FROM ... [WHERE ...]` だけ
        if sql_depth0(toks, 1, {"USING"}):
            raise SqlShapeError("DELETE ... USING（表に無い形）")
        if sql_kw(toks, 1, "FROM") is not None:
            name, k, _pos = sql_table_ref(toks, 2)
            if name == table:
                raise SqlShapeError("DELETE で対象の表から消す")
            if k < len(toks) and toks[k].upper() == "AS":
                k += 1
            if k < len(toks) and toks[k].upper() != "WHERE":
                if not SQL_IDENT_RE.fullmatch(toks[k]) or toks[k].upper() in SQL_KEYWORDS:
                    raise SqlShapeError("DELETE FROM の後ろが表に無い形")
                k += 1
            if k < len(toks) and toks[k].upper() != "WHERE":
                raise SqlShapeError("DELETE FROM 表 の後ろが WHERE でない（表に無い形）")
        else:
            from_at = next((p for p in range(1, len(toks)) if toks[p].upper() == "FROM"), None)
            if from_at is None:
                raise SqlShapeError("DELETE に FROM が無い")
            doomed, expect_name = set(), True
            for tok in toks[1:from_at]:
                if expect_name:
                    if not SQL_IDENT_RE.fullmatch(tok) or tok.upper() in SQL_KEYWORDS | {"LOW_PRIORITY", "QUICK"}:
                        raise SqlShapeError(f"DELETE の消す先が表に無い形: {tok}")
                    doomed.add(sql_name(tok))
                    expect_name = False
                elif tok == ",":
                    expect_name = True
                else:
                    raise SqlShapeError(f"DELETE の消す先が表に無い形: {tok}")
            if expect_name:
                raise SqlShapeError("DELETE の消す先が無い")
            if doomed & sql_aliases(toks, table, mentions):
                raise SqlShapeError("DELETE で対象の表から消す")
    elif head in ("CREATE", "ALTER") and len(toks) > 1 and toks[1].upper() == "TABLE":
        k = 2
        if head == "CREATE":
            k = sql_kw(toks, k, "IF", "NOT", "EXISTS") or k
        name, k, pos = sql_table_ref(toks, k)
        if name == table:
            if head == "ALTER":
                raise SqlShapeError("ALTER TABLE で対象の表を変える")
            _items, j = sql_group(toks, k)
            if sql_depth0(toks, j, {"SELECT", "AS", "LIKE"}):
                raise SqlShapeError("CREATE TABLE ... SELECT / AS / LIKE")
            targets.add(pos)
    elif head not in ("SELECT", "SET"):
        raise SqlShapeError(f"表に無い文の種類 {head}")
    for k in mentions:
        if k not in targets and not sql_is_read(toks, k):
            raise SqlShapeError(f"対象の表名が読むだけの位置に無い: {' '.join(toks[max(0, k - 3):k + 3])}")
    return values


def sql_naive_count(text, table):
    """数え合わせの側（番人の字句処理と別の書き方）: 1 文字ずつ状態を追い、普通のコメントの外にある対象の表名の出現を数える。
    文字列・識別子の引用・実行されるコメント（`/*!` / `/*+`）の中も数える。"""
    rx = re.compile(r"(?<![\w$])%s(?![\w$])" % re.escape(table), re.I)
    keep = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        two = text[i:i + 2]
        if two == "--" or c == "#":
            j = text.find("\n", i)
            i = n if j < 0 else j
            keep.append(" ")
            continue
        if two == "/*" and text[i + 2:i + 3] not in ("!", "+"):
            j = text.find("*/", i + 2)
            i = n if j < 0 else j + 2
            keep.append(" ")
            continue
        if c in "'\"`":
            j = i + 1
            while j < n:
                if text[j] == "\\" and c != "`":
                    j += 2
                    continue
                if text[j] == c:
                    if text[j + 1:j + 2] == c:
                        j += 2
                        continue
                    break
                j += 1
            keep.append(" " + text[i:j + 1] + " ")
            i = j + 1
            continue
        keep.append(c)
        i += 1
    return len(rx.findall("".join(keep)))


def sql_string_mention_ok(toks, k, table):
    """位置 k の文字列が対象の表名を含むとき、許してよい形か: information_schema の `[修飾.]table_name = '表'`。"""
    if toks[k][1:-1].lower() != table or toks[k][0] != "'":
        return False
    return k >= 2 and toks[k - 1] == "=" and sql_name(toks[k - 2]) == "table_name"


def sql_column_values(text, table, column, rel):
    """1 つの migration の、表 table の列 column に入る値の集合。対象の表名が出てくる文が表に無い形なら止まる。"""
    rx = re.compile(r"(?<![\w$])%s(?![\w$])" % re.escape(table), re.I)
    values = set()
    seen = 0  # 番人の側で数えた、普通のコメントの外の表名の出現
    try:
        if "${" in text:
            raise SqlShapeError("Flyway のプレースホルダ ${...} がある（置き換わった後の本文を番人は読めない）")
        for toks in sql_statements(text):
            for k, tok in enumerate(toks):
                hits = len(rx.findall(tok))
                if not hits:
                    continue
                seen += hits
                if tok.startswith(("/*!", "/*+")):
                    raise SqlShapeError("実行されるコメント・ヒントの中に対象の表名がある")
                if tok[0] in "'\"" and not sql_string_mention_ok(toks, k, table):
                    raise SqlShapeError(f"文字列の中に対象の表名がある（動的 SQL を番人は読めない）: {tok[:40]}")
            if not sql_mentions(toks, table):
                continue
            if any(t.startswith(("/*!", "/*+")) for t in toks):
                # 対象の表に触れる文の実行されるコメント・ヒントは、中身にかかわらず読まない（行や句を足せる）
                raise SqlShapeError("対象の表に触れる文に実行されるコメント・ヒント（/*! /*+）がある")
            values.update(sql_statement_values(toks, table, column))
    except SqlShapeError as e:
        raise SystemExit(f"解釈できない SQL の形（{table}.{column}）: {rel}: {e}。"
                         "scope_out_mentions.py の SQL の許可リストに形を足すか、migration を表の形で書くこと")
    naive = sql_naive_count(text, table)
    if naive != seen:
        raise SystemExit(f"SQL の数え合わせが合わない（{table}）: {rel}: 普通のコメントの外の表名 {naive} 件のうち、"
                         f"番人の字句処理で見たのは {seen} 件")
    return values


# Flyway が読む場所は application.yml の spring.flyway.locations の正本から取る（classpath: だけを許す）。
# 場所の下は再帰で読み、Flyway の命名（V / B / R + `__`）に合う .sql だけを適用されるものとして読む。
FLYWAY_CONFIG_REL = "backend/src/main/resources/application.yml"
FLYWAY_RESOURCES_REL = "backend/src/main/resources"
FLYWAY_NAME_RE = re.compile(r"(?:[VB][0-9][0-9A-Za-z._]*|R)__.+\.sql")


def flyway_locations(root):
    text = read_rel(root, FLYWAY_CONFIG_REL)
    found = re.findall(r"(?m)^\s+locations:\s*(\S.*?)\s*$", text)
    if len(found) != 1:
        raise SystemExit(f"Flyway の locations を 1 つに決められない: {FLYWAY_CONFIG_REL}")
    out = []
    for item in found[0].split(","):
        item = item.strip()
        if not item.startswith("classpath:") or "$" in item or "*" in item:
            raise SystemExit(f"解釈できない Flyway の location: {item}")
        out.append(os.path.join(FLYWAY_RESOURCES_REL, item[len("classpath:"):].strip("/")))
    return out


def migration_column(root, table, column):
    """Flyway が適用する migration で table.column に入る値の集合（SQL の形は上の許可リストのとおり）。"""
    values = set()
    for loc in flyway_locations(root):
        d = os.path.join(root, loc)
        if not os.path.isdir(d):
            raise SystemExit(f"Flyway の location が無い: {loc}")
        for dp, ds, fs in os.walk(d):
            ds.sort()
            for name in sorted(fs):
                if not name.endswith(".sql") or not FLYWAY_NAME_RE.fullmatch(name):
                    continue  # Flyway の命名に合わないファイルは適用されない
                with open(os.path.join(dp, name), encoding="utf-8") as f:
                    rel = os.path.relpath(os.path.join(dp, name), root).replace(os.sep, "/")
                    values |= sql_column_values(f.read(), table, column, rel)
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
        keys = java_strings(text, keys_name, rel)  # Stream.concat(COMMON.stream(), ...) は COMMON を含む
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
                strings = java_string_values(fh.read(), rel)
            for name in sorted({s for s in strings if s in out_names}):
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
        why = dynamic_reason(target.split(" ", 1)[1] if " " in target else target)
        return why if why.startswith("要対応") else "要確認: 展開できない。" + why
    if kind == KIND_MARK:
        return "要確認: BE の分類表の印を確かめる"
    return "要確認: 範囲内での参照の実効を確かめる（S5d の凍結表と同じ）"


def dynamic_reason(expr):
    """展開できない動的キーの式の形ごとの理由（キー文字列そのものが到達ファイルに書かれていれば、文言として別に数えている）。"""
    tail = "（式に入るキー文字列が到達ファイルに書かれていれば文言として別に数えている。BE から届くキーは未確認）"
    if expr.startswith("<字句 識別子のエスケープ"):
        return "要対応: 正規表現の外に識別子のエスケープ（\\u）がある。番人は復号しないので、翻訳関数の呼び出しかを示せない"
    if expr.startswith("<字句"):
        return "要対応: 復号しないと分からない文字列（エスケープ・文字参照）。番人は復号しないので、キーかを示せない"
    if "${" not in expr and not KEY_TEXT_RE.fullmatch(expr):
        return "要対応: 翻訳関数の引数の文字列にエスケープ・文字参照・許可リストに無い文字がある（番人は復号しないので確定しない）"
    if expr.startswith("<数え合わせ") and "値として使う" in expr:
        return ("要対応: 翻訳関数・i18n のオブジェクトを値として渡す・返す・代入する（受け取った側での呼び出しは、"
                "その名前が翻訳関数の名前のときだけ番人が照合する。番人はそれを示せない）")
    if expr.startswith("<数え合わせ") and "別名" in expr:
        return "要対応: 素朴な走査は翻訳関数の別名と認めたが、番人の索引が同じ元の関数の別名として追えない"
    if expr.startswith("<数え合わせ"):
        return "要対応: 素朴な走査で数えた翻訳関数の呼び出しが番人の索引に無い（番人の索引の穴。直すまで台帳に載せる）"
    if "asParameters<typeofrt>" in expr:
        return "tm() で取った配列の要素を rt() で描く（取った部分木は tm() の照合で文言として数えている）"
    if re.search(r"(?i)error|errors\.|failure|STALE_MESSAGE_KEYS|UNKNOWN_OUTCOME_KEYS|OUTCOME_KEYS|REASON_KEYS", expr):
        return "検証・API の失敗の文言キー（変数・ストア・別ファイルの対応表）" + tail
    if "(" in expr:
        return "関数の戻り値（別ファイルの関数や引数ごとの分岐）" + tail
    if re.search(r"\.(?:labelKey|descriptionKey|noteKey|scopeNameKey|key|path)\}$|\[", expr):
        return "対応表の要素（ループ変数・props・別ファイルの表）" + tail
    return "変数（props・ref・引数・別ファイルの値）" + tail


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
