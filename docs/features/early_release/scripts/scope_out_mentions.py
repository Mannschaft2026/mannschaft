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
   どの規則も、当てる記号の宣言（Decl: 名前・種類・関数やループの右辺）に結び付け、その記号への参照のときだけ当てる。
   閉鎖中に BE が範囲外を応答から除く一覧（モジュール・権限）は、範囲内の値だけに展開する。表の規則が使われなくなったら赤。
2. 式が同じファイルの名前付き関数の第 1 引数なら、その関数の呼び出しの第 1 引数のリテラルに展開する
   （例: `sidebarKey('receipts')`、`resolveSteps('blog_guide.create.steps')`）。
3. それ以外は、実在するキーの 1 段（`.` を含まない任意の文字列）に展開する（保守側）。
4. 先頭の式が 1・2 で解けず、翻訳関数に渡しているものは展開できない（種別「動的キー」として台帳に理由付きで載せる）。
   変数は同じファイルの束縛を TypeScript の記号で辿り（書き込みが初期化の 1 回だけの名前に限る）、解けなければ動的キー。

判定は近似で、閉鎖中に実際に描画されるかまでは見ない。開放中だけ使う文言（`_closed` 版がある）などは台帳の理由欄で吸収する。

使い方（リポジトリルートで）:
    python3 docs/features/early_release/scripts/scope_out_mentions.py           # 言及の一覧（参照元つき）
    python3 docs/features/early_release/scripts/scope_out_mentions.py --check   # 凍結台帳と完全一致しなければ非 0
    python3 docs/features/early_release/scripts/scope_out_mentions.py --write   # 台帳を再生成（既存行の理由は保つ）

FE の .vue / .ts は ast/extract.mjs（TypeScript のコンパイラ API と @vue/compiler-sfc。版は frontend/package-lock.json と同じに
固定し、ast/check_versions.mjs が検査する）で構文解析する。先に次で依存を入れる（PR 軽量検査も同じ手順）:
    npm ci --ignore-scripts --no-audit --no-fund --prefix docs/features/early_release/scripts/ast
それ以外（BE の Java・SQL・凍結台帳）は標準ライブラリのみ。出力は UTF-8・LF。
"""
import json
import os
import re
import subprocess
import sys
import tempfile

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
# 「ファイル」は単独でもファイル共有（filesharing）を指す（「スケジュール・ファイル・投稿の管理」のような機能名の列挙・
# サイドバーの項目名）。範囲内の files パッケージ（添付ファイル）などの複合語は WORD_EXCLUSIONS で先に取り除く。
# 複合語（ファイル共有 など）に含まれる「ファイル」は重ねて数えない（words_in）。
# 陣 A4-7 T13: 当初は「ファイル」を複合語に限っていたため、権限グループ作成ダイアログの注記
# teamAffiliations.group_form.member_group_notice（「スケジュール・ファイル・投稿の管理など」）を取りこぼし、
# 閉鎖中に範囲外の語が出た（実機 E2E A47R-09a）。
# 陣 A4-7 T15: 「札立て」は募集（recruitment・F22.1）の利用者向けの呼び名。「募集」だけでは
# チーム基本情報の所在地の注記 team.regionCode.help（「地域検索や札立ての初期値に使われます」）を取りこぼした（アリシゼーション）。
WORDS = {
    "試合": "match", "大会": "tournament", "トーナメント": "tournament", "リーグ": "league-transfers", "移籍": "league-transfers",
    "ファイル共有": "filesharing", "共有ファイル": "filesharing", "ファイルを共有": "filesharing", "ファイル管理": "filesharing",
    "マイファイル": "filesharing", "ファイル": "filesharing",
    "有料": "billing", "プラン": "billing", "料金": "billing", "契約": "billing", "課金": "billing", "請求": "billing",
    "サブスク": "billing", "決済": "payment", "支払": "payment", "領収書": "receipt",
    "予約": "reservation", "店舗": "reservation",
    "シフト": "shift", "時給": "shift", "当番": "duties",
    "求人": "jobmatching", "募集": "recruitment", "札立て": "recruitment",
    "駐車": "parking", "カルテ": "chart", "設備": "equipment", "備品": "equipment", "施設": "facilities",
    "委員会": "committee", "予算": "budget", "ポイントカード": "pointcard", "マーケット": "market", "フリマ": "market",
    "ワークフロー": "workflow", "インシデント": "incident", "時間割": "timetable", "広告": "advertising",
    "ダイレクトメール": "directmail", "サイネージ": "signage", "翻訳": "translation", "ナレッジ": "knowledgebase",
    "修繕": "repairplan", "物件": "property", "住民": "resident", "チケット": "ticket",
    "電子印鑑": "seal",
}
# 語を含むが範囲内の機能を指す複合語（この出現の内側にある語は数えない。位置で判定し、文字列からは消さない）。
#   予約投稿・予約配信・予約送信・予約公開・予約日時: タイムライン・ブログ・お知らせの公開時刻の指定（範囲内）
#   予約語・予約済み: スラッグの使用禁止語（予約機能ではない）
#   出欠募集: 予定の出欠の回収（範囲内の schedule。募集機能 recruitment ではない）
#   解決済: 「決済」の誤検出（解・決済 ではなく 解決・済）
#   添付ファイル・ファイル添付・画像ファイル・動画ファイル・ファイルを選択・ファイル名・ファイル形式・ファイルサイズ:
#     投稿・回覧板・掲示板・活動記録の添付とアップロード（範囲内の files パッケージ。ファイル共有ではない）
#   ログファイル・関連ファイル: 運営のログ・エラー報告の解析（ファイル共有ではない）
#   プロファイル: 「ファイル」の誤検出（行動プロファイル）
WORD_EXCLUSIONS = ("予約投稿", "予約配信", "予約送信", "予約公開", "予約日時", "予約語", "予約済み", "出欠募集", "解決済",
                   "添付ファイル", "ファイル添付", "画像ファイル", "動画ファイル", "ファイルを選択", "ファイル名", "ファイル形式",
                   "ファイルサイズ", "ログファイル", "関連ファイル", "プロファイル")
# 採らなかった語（範囲内の機能と区別できない）: 申請（参加申請は範囲内）・イベント（予定の総称）・フォーム（入力欄）・
# 家族（CareLink は範囲内）・分析・振り返り（行動メモの振り返りは範囲内）・スキル（入力の一般語）・
# 押印（回覧板の押印は範囲内）。


def _spans(text, word):
    """text の中の word の出現の [開始, 終了) の一覧（重なる出現も数える）。"""
    out, k = [], text.find(word)
    while k >= 0:
        out.append((k, k + len(word)))
        k = text.find(word, k + 1)
    return out


def _inside(span, spans):
    return any(a <= span[0] and span[1] <= b for a, b in spans)


def words_in(text):
    """text に含まれる範囲外の語（WORDS の順）。出現の位置で判定する（文字列から先に消さない）。
    語の出現は、(1) 範囲内の複合語（WORD_EXCLUSIONS）の出現の内側にあるか、(2) その語を含む長い範囲外の語（ファイル共有 の
    ファイル など）の出現の内側にあるときは数えない。除外語は語を丸ごと含むときだけ効くので、除外語に重なる範囲外の複合語
    （共有ファイルを選択 の 共有ファイル）は消えない（陣 A4-7 T13・Codex 検分 P2）。"""
    excluded = [sp for x in WORD_EXCLUSIONS for sp in _spans(text, x)]
    found = []
    for w in WORDS:
        longer = [sp for v in WORDS if w in v and v != w for sp in _spans(text, v)]
        if any(not _inside(sp, excluded) and not _inside(sp, longer) for sp in _spans(text, w)):
            found.append(w)
    return found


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

class Decl:
    """展開規則を当てる記号の宣言（規則のファイルの中）。式の先頭の名前がこの宣言の記号を指すときだけ規則を当てる。

    kind: "const"（const の変数）・"function"（関数宣言）・"param"（scope は関数の名前）・
          "loop"（for...of・v-for のループ変数。scope はループの右辺の式）。
    """

    KINDS = ("const", "function", "param", "loop")

    def __init__(self, name, kind, scope=None):
        if kind not in self.KINDS or (kind in ("param", "loop")) != (scope is not None):
            raise ValueError(f"展開規則の宣言の書き方が違う: {name} {kind} {scope}")
        self.name, self.kind, self.scope = name, kind, scope

    def to_json(self):
        return {"name": self.name, "kind": self.kind, "scope": self.scope}


class Values:
    """値の一覧で展開する。"""

    def __init__(self, *values, decl):
        self.values = values
        self.decl = decl

    def resolve(self, cat):
        return list(self.values)


class Catalog:
    """BE の分類表の範囲内の値で展開する（閉鎖中に BE がその一覧から範囲外を除くもの）。"""

    def __init__(self, name, dots_to_underscores=False, *, decl):
        self.name = name
        self.dots_to_underscores = dots_to_underscores
        self.decl = decl

    def resolve(self, cat):
        values = sorted(cat[self.name]["in"])
        return [v.replace(".", "_") for v in values] if self.dots_to_underscores else values


# (frontend/app からのファイル, ${} の式) → 値の出所。式は空白を除いて書く。
# 規則は decl の記号に結び付ける（Codex 検分 11 回目 P2-2）。同じファイル・同じ式の文字列でも、式の先頭の名前が別の記号を
# 指すなら規則を当てずに普通に解く。宣言がファイルに無い・1 つに決まらない規則は、古くなったとして検査を止める。
EXPANSION_RULES = {
    # ガイド（陣立て書 §7「T9 の方法」の scopeGuide.${scopeKey}.*）。scopeKey は scopeType から team／organization を選ぶ computed
    ("components/ScopeGuideContent.vue", "scopeKey"): Values("team", "organization", decl=Decl("scopeKey", "const")),
    ("components/ScopeGuideContent.vue", "scopeKey.value"): Values("team", "organization", decl=Decl("scopeKey", "const")),
    # 既定権限（memberPermissions.permissions.${name}・scopeGuide.setup.${name}）。閉鎖中の GET は範囲内の 2 件だけ（T3a）
    ("components/MemberPermissionSetupDialog.vue", "permission.name"):
        Catalog("permission", decl=Decl("permission", "loop", "permissions")),
    ("pages/admin/member-permissions.vue", "name"): Catalog("permission", decl=Decl("name", "param", "permissionLabel")),
    # 権限カタログ・権限グループの名前。閉鎖中は BE が範囲外の名前を出さない（T3b）。キーは `.` を `_` に替える
    ("utils/permissionLabel.ts", "permissionKey(code)"):
        Catalog("permission", dots_to_underscores=True, decl=Decl("permissionKey", "function")),
    # モジュールの訳。閉鎖中は BE が範囲外のモジュールを一覧から除く（T1）。field は 'name' | 'description'
    ("composables/useModuleCatalogI18n.ts", "item.slug"): Catalog("module", decl=Decl("item", "param", "translated")),
    ("composables/useModuleCatalogI18n.ts", "field"): Values("name", "description", decl=Decl("field", "param", "translated")),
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
# FE: キーの参照（構文解析は ast/extract.mjs。TypeScript のコンパイラ API と @vue/compiler-sfc で読む）
# ---------------------------------------------------------------------------------------------
#
# 手書きの字句解析はしない。到達ファイルの一覧と展開規則の表を ast/extract.mjs に渡し、構文木から次を受け取る:
#   calls: 翻訳関数の呼び出し（t / $t / te / tm / tc / rt の名前、`x.t` などの末尾が翻訳関数の名前のもの、useI18n() などの
#     分割代入の別名・`.t` を代入した変数・型が Translate / ComposerTranslation の名前・許可リストの形の包み）と
#     i18n-t の keypath の第 1 引数を、値を確定してよい形（許可リスト。extract.mjs の冒頭）で解いた照合の型。
#     解けなければ動的キーとして台帳へ送る。束縛とスコープは TypeScript の型検査器の記号で取る（宣言・関数とメソッドの
#     引数・ループ変数・代入・分割代入・catch・import。名前は、書き込みが初期化の 1 回だけのときに限り値を確定する）。
#   refs: 数え合わせ。翻訳関数・i18n のオブジェクトへの識別子の参照を、上の取り出しとは別の走査（名前と、分割代入・代入で
#     受け取った記号の素朴な追跡）で数え、呼び出しは同じ位置の calls があること、別名は番人も同じ元の関数として追えている
#     こと、値として使う参照は常に「要対応」として台帳へ送る。
#   census: 翻訳関数に渡さない文字列（パーサーが復号した値）と、テンプレート文字列を解いた照合の型、テンプレートの静的な
#     属性値（コンパイラが文字参照を復号した値）。`.` を含み実在のキーに一致すれば数える。
#   照合: 解けた型の WILD は `.` を含む任意の文字列。tm() は型の下の部分木も含む。
T_CALLS = {"t", "$t", "te", "$te", "tm", "$tm", "tc", "$tc", "rt", "$rt"}
SUBTREE_CALLS = {"tm"}
WILD = "\x03"
KEY_TEXT_RE = re.compile(r"[A-Za-z0-9_.\-]*")
AST_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "ast")
EXTRACT = os.path.join(AST_DIR, "extract.mjs")
AST_SETUP = "npm ci --ignore-scripts --no-audit --no-fund --prefix docs/features/early_release/scripts/ast"


class Ctx:
    def __init__(self, msgs, catalogs, rules):
        self.msgs = msgs
        self.catalogs = catalogs
        self.rules = rules
        self.used_rules = set()
        self.rule_problems = {}  # (ファイル, 式) → 宣言が見つからない・1 つに決まらない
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


def extract(files, rules_values, fault=None):
    """ast/extract.mjs を走らせる。files は [(絶対パス, frontend/app からのパス)]。"""
    if not os.path.isdir(os.path.join(AST_DIR, "node_modules", "typescript")):
        raise SystemExit(f"構文解析の依存が無い。リポジトリルートで次を実行する: {AST_SETUP}")
    req = {"files": [{"path": p, "rel": r} for p, r in files],
           "rules": {f"{rel}\x00{expr}": vals for (rel, expr), vals in rules_values.items()}}  # {values, decl}
    if fault:
        req["fault"] = fault  # 試験だけが使う（番人の索引に穴を開けて、数え合わせが赤になることを確かめる）
    with tempfile.TemporaryDirectory() as tmp:
        path = os.path.join(tmp, "request.json")
        with open(path, "w", encoding="utf-8") as f:
            json.dump(req, f)
        proc = subprocess.run(["node", EXTRACT, path], capture_output=True, text=True, encoding="utf-8")
    if proc.returncode != 0:
        raise SystemExit("FE の構文解析に失敗した: " + (proc.stderr.strip() or f"終了コード {proc.returncode}"))
    return json.loads(proc.stdout)


def scan_fe(root, ctx, fault=None):
    """({キー: 参照する到達ファイルの集合}, {(ファイル, 式): 件数})。"""
    fe = os.path.normpath(os.path.join(root, FE_REL))
    files = scl.load_files(fe)
    widgets = os.path.join(root, WIDGETS_REL)
    skip = scl.widget_files(fe, scl._read(root, WIDGETS_REL)) if os.path.isfile(widgets) else set()
    entries = scl.entry_files(fe, scl._read(root, SCOPE_IN_ROUTES_REL))
    reached = [(p, os.path.relpath(p, fe).replace(os.sep, "/")) for p in sorted(scl.reached_files(fe, files, entries, skip))]
    rules_values = {k: {"values": [str(v) for v in src.resolve(ctx.catalogs)], "decl": src.decl.to_json()}
                    for k, src in ctx.rules.items()}
    out = extract(reached, rules_values, fault)
    for k in out["usedRules"]:
        rel, expr = k.split("\x00", 1)
        ctx.used_rules.add((rel, expr))
    for k, reason in out["ruleProblems"].items():
        rel, expr = k.split("\x00", 1)
        ctx.rule_problems[(rel, expr)] = reason
    refs, dynamic = {}, {}

    def add(rel, target, n=1):
        dynamic[(rel, target)] = dynamic.get((rel, target), 0) + n
    for _p, rel in reached:
        got = out["files"][rel]
        keys = set()
        # 翻訳関数・keypath: 解けたら照合、解けなければ動的キー
        for c in got["calls"]:
            if c["pass"]:
                continue  # 翻訳関数の包みの中の素通し（包みの呼び出し側を翻訳関数の呼び出しとして照合している）
            if c["pats"] is None:
                add(rel, c["display"])
                continue
            for pat in c["pats"]:
                keys.update(ctx.match(pat, subtree=c["canon"] in SUBTREE_CALLS))
        # 数え合わせ: 別の走査で数えた参照のうち、番人が照合したと説明できないもの
        guard = {c["pos"] for c in got["calls"]}
        for r in got["refs"]:
            if r["kind"] == "call" and r["pos"] not in guard:
                add(rel, f"<数え合わせ {r['name']}: 番人が取りこぼした呼び出し>")
            elif r["kind"] == "value":
                add(rel, f"<数え合わせ 参照 {r['name']}: 値として使う>")
            elif r["kind"] == "computed":
                add(rel, f"<数え合わせ 計算されたメンバー {r['name']}: 番人が照合できない>")
            elif r["kind"] == "alias" and r["guard"] != r["canon"]:
                add(rel, f"<数え合わせ 別名 {r['name']}: 番人が追えない>")
        # 翻訳関数に渡さない文字列: `.` を含み実在のキーに当たるもの（テンプレートは解けたものだけ）
        for v in got["census"]["strings"]:
            if "." in v and v in ctx.msgs:
                keys.add(v)
        for pat in got["census"]["pats"]:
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


def scan(root=ROOT, rules=None, fault=None):
    """{(種別, 対象): {"content": 内容, "count": 件数, "refs": 参照元}}。"""
    rules = EXPANSION_RULES if rules is None else rules
    cats = load_catalogs(root)
    ctx = Ctx(load_messages(root), cats, rules)
    refs, dynamic = scan_fe(root, ctx, fault)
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
        why = ctx.rule_problems.get((rel, expr), "展開規則が使われていない")
        found[(KIND_STALE_RULE, f"{rel} ${{{expr}}}")] = dict(content=why, count=1, refs=[])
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
    if expr.startswith("<読めない形"):
        return ("要対応: テンプレートの番人が読めない形（i18n-t の一括の束縛・動的な引数、式の無いディレクティブ、"
                "解析できない v-for、外部ファイル・HTML 以外のテンプレート）。キーかを示せない")
    if expr.startswith("<包み"):
        return ("要対応: 翻訳関数の包みを素通しにできない（値として使う・export・既定値・残余の引数・引数の無い呼び出し・"
                "展開の引数のどれか）。包みの中の呼び出しに届くキーを示せない")
    if expr.startswith("<引数の無い呼び出し") or expr.startswith("<展開の引数"):
        return "要対応: 翻訳関数の呼び出しの第 1 引数が無いか展開で、キーを示せない"
    if "${" not in expr and not KEY_TEXT_RE.fullmatch(expr):
        return "要対応: 翻訳関数の引数の文字列に、キーに使わない文字（許可リスト [A-Za-z0-9_.-] の外）がある"
    if expr.startswith("<数え合わせ 計算されたメンバー"):
        return ("要対応: i18n のオブジェクトのメンバーを、名前を示せない計算（`i18n[method]` など）で取り出している。"
                "どの翻訳関数を呼ぶか・どのキーを渡すかを番人は示せない")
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
        raise SystemExit("使われていない・宣言に結び付かない展開規則がある（EXPANSION_RULES を直すこと）: " + ", ".join(stale_rules))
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
