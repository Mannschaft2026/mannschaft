#!/usr/bin/env python3
"""範囲外機能の棚卸し（戦役 CMP-261201-2347）を機械抽出して inventory.md を生成する。

使い方（リポジトリルートで）:
    python3 docs/features/early_release/scripts/extract_inventory.py > docs/features/early_release/inventory.md

標準ライブラリのみ。ファイルは一切書き換えず、標準出力へ Markdown を出す。
範囲の定義を変えるときは docs/features/early_release/scope-in.txt だけを直し、再生成すること（手作業で数値を書き換えない）。
"""
import json
import os
import re
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "..", ".."))
APP = os.path.join(ROOT, "backend/src/main/java/com/mannschaft/app")
FE_PAGES = os.path.join(ROOT, "frontend/app/pages")
SECURITY_CONFIG = os.path.join(APP, "config", "SecurityConfig.java")
YAML = os.path.join(ROOT, "docs/inventory/feature-inventory.yaml")

# --- 範囲（マスター裁可 2026-12-01、補正 2026-12-01、A1 裁可 2026-12-04）-----------------
# 範囲内パッケージと Controller 単位の例外の正本は scope-in.txt（番人 EarlyReleaseClosureGuardTest・
# 閉鎖キーの一括付与スクリプト apply_closure_annotation.py と共通）。範囲を変えるときは scope-in.txt だけを直す。
SCOPE_IN_FILE = os.path.join(ROOT, "docs/features/early_release/scope-in.txt")


def read_scope_in(path=SCOPE_IN_FILE):
    """scope-in.txt を読む。/ を含まない行＝範囲内パッケージ、含む行＝Controller 単位の例外。# 以降はコメント。"""
    packages, exceptions = set(), set()
    with open(path, encoding="utf-8") as f:
        for raw in f:
            line = raw.split("#", 1)[0].strip()
            if not line:
                continue
            (exceptions if "/" in line else packages).add(line)
    return packages, exceptions


SCOPE_IN, SCOPE_CONTROLLER_EXCEPTIONS = read_scope_in()

# 範囲外のまま閉じる受信口（補正 2: 決済・LINE を使わないため、A1 で他の範囲外と同じく 403 で閉じる）。
# 判定には使わず、表の注記にだけ使う。
CLOSED_RECEIVER_PATHS = ["/api/v1/webhooks/stripe", "/api/v1/line/webhook/*", "/api/v1/webhooks/incoming/*"]

# permitAll のうち @RestController を持たない入口（照合先が無い）の手動判定（陣 A3-6 で確定）。
# パス → (判定, 理由)。判定は「範囲内」「範囲外」「基盤（範囲判定の対象外）」のいずれか。
# SecurityConfig に無い行・照合先の Controller が見つかる行を残すと test_extract_inventory.py が赤にする。
_SPRINGDOC = ("基盤（範囲判定の対象外）",
              "springdoc の OpenAPI 文書・Swagger UI。機能ではなく開発用の文書。本番は `application-prod.yml` の "
              "`springdoc.api-docs.enabled=false`・`springdoc.swagger-ui.enabled=false` で無効"
              "（[`docs/security/01_authorization_baseline.md`](../../security/01_authorization_baseline.md) §8）")
PERMIT_NON_CONTROLLER = {
    "/swagger-ui/**": _SPRINGDOC,
    "/swagger-ui.html": _SPRINGDOC,
    "/v3/api-docs/**": _SPRINGDOC,
    "/ws/**": ("範囲内",
               "`config/WebSocketConfig` の STOMP 端点（`/ws`。範囲内の chat・通知などが使う）。範囲外の宛先の購読・送信・配信は"
               "陣 A2 の `config/websocket/ExtendedScopeStompClosureInterceptor` が閉鎖中に `FEATURE_DISABLED` で拒否する"),
}

# frontend/app/pages の名前→パッケージ写像（名前から判定。確信が持てないものは要確認）
FE_MAP = {
    "account": ("user(推定)", "user"), "action-memo": ("actionmemo", "actionmemo"),
    "activities": ("activity", "activity"), "activity": ("activity", "activity"), "admin": ("admin", "admin"),
    "ads": ("advertising", "advertising"), "auth": ("auth", "auth"), "billing": ("billing", "billing"),
    "blog": ("要確認（パッケージ不明）", None), "care-links": ("要確認（パッケージ不明）", None),
    "chat": ("chat", "chat"), "committee-invitations": ("committee", "committee"), "committees": ("committee", "committee"),
    "contact-invite": ("contact", "contact"), "contracts": ("jobmatching(推定)", "jobmatching"),
    "corkboard": ("corkboard", "corkboard"), "discover": ("要確認（パッケージ不明）", None),
    "e2e": ("テスト用", "SKIP"), "families": ("family", "family"), "features": ("要確認（パッケージ不明）", None),
    "help": ("要確認（静的ページ）", None), "inbox": ("inbox", "inbox"), "invite": ("要確認（招待系 推定）", None),
    "jobs": ("jobmatching", "jobmatching"), "market": ("market", "market"), "matching": ("matching", "matching"),
    "me": ("要確認（profile 推定）", None), "mentions": ("mention", "mention"), "my": ("要確認（profile 推定）", None),
    "notifications": ("notification", "notification"), "organizations": ("organization", "organization"),
    "parental-consent": ("auth(推定)", "auth"), "payments": ("payment", "payment"), "profile": ("profile", "profile"),
    "property-disclosure": ("property", "property"), "property-history": ("property", "property"),
    "provisioning": ("provisioning", "provisioning"), "public": ("publicview", "publicview"),
    "quick-memos": ("quickmemo", "quickmemo"), "recruitment-listings": ("recruitment", "recruitment"),
    "reflections": ("reflection", "reflection"), "residents": ("resident", "resident"),
    "scopes": ("scopefolder(推定)", "scopefolder"), "search": ("search", "search"),
    "settings": ("navsettings(推定)", "navsettings"), "shared": ("要確認（パッケージ不明）", None),
    "shift": ("shift", "shift"), "social": ("social", "social"), "surveys": ("survey", "survey"),
    "sync": ("sync", "sync"), "system-admin": ("admin(推定)", "admin"), "teams": ("team", "team"),
    "timeline": ("timeline", "timeline"), "todos": ("todo", "todo"), "use-cases": ("要確認（静的ページ）", None),
    "users": ("user", "user"), "villages": ("village", "village"), "wallet": ("要確認（パッケージ不明）", None),
}

CLASS_RE = re.compile(r'^\s*(public\s+)?(abstract\s+|final\s+)?class\s', re.M)
MAP_RE = re.compile(r'@(Get|Post|Put|Patch|Delete|Request)Mapping\s*(\(([^()]*)\))?', re.S)


def rd(p):
    with open(p, encoding="utf-8") as f:
        return f.read()


def is_annot(line, name):
    s = line.strip()
    return s.startswith("@" + name) and not s.startswith("*") and not s.startswith("//")


def rel_of(p):
    return os.path.relpath(p, APP).replace(os.sep, "/")


def scan_java():
    files = []
    for dp, _, fs in os.walk(APP):
        for f in fs:
            if f.endswith(".java"):
                files.append(os.path.join(dp, f))
    return sorted(files)


def segs(p):
    return [x for x in p.strip("/").split("/") if x]


def seg_eq(a, b):
    """エンドポイントの 1 セグメント a（`{var}` を含み得る）と permitAll パターンの 1 セグメント b を照合する。

    b の `*` は Spring の AntPathMatcher と同じく 1 セグメント内の任意の文字列（`/` を含まない）。
    a の `{var}` は任意の値が入る位置なので、b のどの文字列にも当たり得るものとして扱う
    （陣 A3-6: `/api/v1/webhooks/stripe/*` が `/connect` に、`/sitemap-*.xml` が `/sitemap-{page}.xml` に当たる）。
    """
    if a == b:
        return True
    if b.startswith("{") and b.endswith("}") and a == "*":
        return True
    if "*" not in b:
        # ワイルドカードの無い b は文字列として完全一致のときだけ当たる（上の a == b で判定済み）
        return False
    pattern = "^" + "[^/]*".join(re.escape(x) for x in b.split("*")) + "$"
    concrete = re.sub(r"\{[^}]*\}", "x", a)
    return re.match(pattern, concrete) is not None


def seg_match(pat, path):
    ps, qs = segs(pat), segs(path)
    if qs and qs[-1] == "**":
        qs = qs[:-1]
        if len(ps) < len(qs):
            return False
        return all(seg_eq(a, b) for a, b in zip(ps[:len(qs)], qs))
    return len(ps) == len(qs) and all(seg_eq(a, b) for a, b in zip(ps, qs))


def permit_all_paths(security_config_text=None):
    """SecurityConfig の requestMatchers(...).permitAll() に書かれた文字列パス（重複込み・出現順）。"""
    sc = rd(SECURITY_CONFIG) if security_config_text is None else security_config_text
    permit = []
    for m in re.finditer(r'requestMatchers\(((?:[^()]|\([^()]*\))*)\)\s*\.permitAll\(\)', sc, re.S):
        for s in re.findall(r'"([^"]+)"', m.group(1)):
            permit.append(s)
    return permit


def rest_endpoints():
    """全 @RestController のエンドポイント [(pkg, rel, path, in_scope)]（extract_screen_api_deps と同じ連結規則）。"""
    import extract_screen_api_deps as deps  # 循環 import を避けるため遅延
    return [(e["pkg"], e["rel"], e["path"], e["in_scope"]) for e in deps.be_endpoints()]


def classify_permit_all(endpoints, permit=None):
    """permitAll パスを範囲外・範囲内・手動判定（Controller を持たない入口）・照合不能に分ける。

    endpoints は (pkg, rel, path, in_scope_flag)。1 本でも範囲内の Controller に照合すれば範囲内、全部範囲外なら範囲外。
    照合先が無いパスは PERMIT_NON_CONTROLLER の手動判定に載っていればそれを使い、載っていなければ照合不能に残す。
    """
    permit = permit_all_paths() if permit is None else permit
    out, inn, manual, unmatched = [], [], [], []
    seen = set()
    for p in permit:
        if p == "/**" or p in seen:
            continue
        seen.add(p)
        hits = [e for e in endpoints if seg_match(e[2], p)]
        if not hits:
            if p in PERMIT_NON_CONTROLLER:
                manual.append((p,) + PERMIT_NON_CONTROLLER[p])
            else:
                unmatched.append(p)
            continue
        if any(h[3] or h[0] in SCOPE_IN for h in hits):
            inn.append(p)
        else:
            out.append((p, sorted({h[0] for h in hits})))
    return dict(permit=permit, out=out, manual=manual, unmatched=unmatched, **{"in": inn})


def main():
    existing = {d for d in os.listdir(APP) if os.path.isdir(os.path.join(APP, d))}
    out_pkgs = sorted(existing - SCOPE_IN)
    missing_scope = sorted(SCOPE_IN - existing)
    java = scan_java()

    per = {p: dict(controllers=0, cls_gated=0, mth_gated=0, closure=0, sched=0, sched_pol=0, sched_closure_skip=0,
                   sched_always=0, listeners=0, gates=set())
           for p in out_pkgs}
    sched_unpolicied = 0

    for fp in java:
        rel = rel_of(fp)
        pkg = rel.split("/")[0]
        text = rd(fp)
        lines = text.split("\n")
        for k in re.findall(r'@RequireFeature\(\s*(?:\{)?\s*"([A-Z_]+)"', text):
            if pkg in per:
                per[pkg]["gates"].add(k)
        m = CLASS_RE.search(text)
        cls_idx = text[:m.start()].count("\n") if m else len(lines)
        head = lines[:cls_idx]
        is_ctrl = any(is_annot(l, "RestController") for l in lines)
        exempt = rel in SCOPE_CONTROLLER_EXCEPTIONS
        if is_ctrl:
            if pkg in per and not exempt:
                st = per[pkg]
                st["controllers"] += 1
                cls_g = any(is_annot(l, "RequireFeature") for l in head)
                mth_g = any(is_annot(l, "RequireFeature") for l in lines[cls_idx:])
                if cls_g:
                    st["cls_gated"] += 1
                    if re.search(r'@RequireFeature\(\s*\{?[^)]*"FEATURE_EXTENDED_SCOPE_ENABLED"', "\n".join(head)):
                        st["closure"] += 1
                elif mth_g:
                    st["mth_gated"] += 1
        if pkg in per:
            st = per[pkg]
            class_pol = any(is_annot(x, "BackgroundFeaturePolicy") for x in head)
            for i, l in enumerate(lines):
                if not is_annot(l, "Scheduled"):
                    continue
                st["sched"] += 1
                j = i - 1
                while j >= 0 and not (lines[j].strip().endswith(("}", ";", "{")) and not lines[j].strip().startswith("@")):
                    j -= 1
                k = i
                while k < len(lines) and not re.search(r'\)\s*(throws [\w, .]+)?\s*\{', lines[k]) and k - i < 15:
                    k += 1
                region = lines[j + 1:k + 1]
                if class_pol or any(x.strip().startswith("@BackgroundFeaturePolicy") for x in region):
                    st["sched_pol"] += 1
                else:
                    sched_unpolicied += 1
                # (b'') 陣 A2: 閉鎖キー入りの SKIP_WHEN_DISABLED と、閉鎖中も動かし続ける ALWAYS（keep-running 一覧）
                region_text = "\n".join(region)
                if "SKIP_WHEN_DISABLED" in region_text and '"FEATURE_EXTENDED_SCOPE_ENABLED"' in region_text:
                    st["sched_closure_skip"] += 1
                elif re.search(r'\bBackgroundFeatureMode\.ALWAYS\b', region_text):
                    st["sched_always"] += 1
            st["listeners"] += sum(1 for l in lines if re.match(r'\s*@(Transactional)?EventListener\b', l))

    # permitAll
    # 照合先は extract_screen_api_deps と同じエンドポイント表（素の @Controller の HTTP 入口も含む。陣 A3-6）
    pc = classify_permit_all(rest_endpoints())
    permit, permit_out, permit_in = pc["permit"], pc["out"], pc["in"]
    permit_manual, permit_unmatched = pc["manual"], pc["unmatched"]

    # FE pages
    fe_out, fe_unknown, fe_in = [], [], []
    for d in sorted(os.listdir(FE_PAGES)):
        if not os.path.isdir(os.path.join(FE_PAGES, d)):
            continue
        basis, pkg = FE_MAP.get(d, ("未分類", None))
        if pkg == "SKIP":
            continue
        if pkg is None:
            fe_unknown.append((d, basis))
        elif pkg in SCOPE_IN:
            fe_in.append((d, pkg))
        else:
            fe_out.append((d, pkg, basis))

    # gate_key -> feature_key
    g2f = {}
    cur = None
    for l in rd(YAML).split("\n"):
        m = re.match(r'\s*-?\s*feature_key:\s*(\S+)', l)
        if m:
            cur = m.group(1)
        m2 = re.match(r'\s*gate_key:\s*([A-Z_]+)', l)
        if m2 and cur:
            g2f.setdefault(m2.group(1), []).append(cur)

    tot = {k: sum(v[k] for v in per.values()) for k in ["controllers", "cls_gated", "mth_gated", "closure", "sched", "sched_pol",
                                                "sched_closure_skip", "sched_always", "listeners"]}
    data = dict(out_pkgs=out_pkgs, scope_in_existing=len(existing & SCOPE_IN), missing_scope=missing_scope,
                per=per, tot=tot, sched_unpolicied=sched_unpolicied,
                permit_total=len(permit), permit_out=permit_out, permit_in=len(permit_in),
                permit_manual=permit_manual, permit_unmatched=permit_unmatched, fe_out=fe_out, fe_unknown=fe_unknown, fe_in=len(fe_in), g2f=g2f)
    import page_inventory  # 循環 import を避けるため遅延（page_inventory は本モジュールの補助関数を使う）
    data["pages_md"], data["pages_total_row"] = page_inventory.markdown_section()
    emit(data)


def emit(d):
    per, tot, g2f = d["per"], d["tot"], d["g2f"]
    n_out = len(d["out_pkgs"])
    o = []
    o.append("# 範囲外機能の棚卸し（戦役 CMP-261201-2347）\n")
    o.append("本表は範囲外パッケージの閉鎖作業（陣 A1〜A4）の出発点である。数値は `scripts/extract_inventory.py` の機械抽出結果で、手作業で書き換えない。"
             "範囲の定義を変えたら [`scope-in.txt`](scope-in.txt) を直して再生成する。全体の位置づけは [README](README.md) を参照。\n")
    o.append("## 抽出規則\n")
    o.append(f"- 範囲内: `backend/src/main/java/com/mannschaft/app/` 直下のうち、[`scope-in.txt`](scope-in.txt) に載るパッケージ（補正後の {d['scope_in_existing']} 実在）。"
             "`publicview`、`landing`、`postal` は補正で範囲内へ移した。`matching/controller/MasterDataController.java` は都道府県マスタ API だけ範囲内とし、`matching` の他は範囲外。"
             "陣 A3-6（マスター裁可 2026-12-06）で `scopefolder`・`proxy`・`mail`・`health` を範囲内へ編入し、`family` は CareLink 系の 3 Controller"
             "（`CareLinkController`・`PublicCareLinkController`・`TeamCareOverrideController`）だけを Controller 単位で範囲内にした。"
             "陣 A4-5（マスター裁可 2026-12-17 Q1）で `seal` の `SealController` を Controller 単位で範囲内にした（一覧・再生成の 2 メソッドだけ。残りは [`scope-in-method-closures.txt`](scope-in-method-closures.txt) でメソッド単位に閉じる）。"
             "`i18n` は直下に実在せず `common/i18n` が実体のため `common` に含まれる。"
             "`supportaccess`（F10.9 サポート閲覧）は戦役 Z-B で本人側（マスター裁可 2026-12-06）・運営側（同 2026-12-07）とも範囲内へ加えた。")
    o.append(f"- 対象: 範囲外パッケージ {n_out} 件。")
    o.append("- (a) `@RestController` を付けた Java ファイル数（ファイル＝クラスとして数える）。(a') クラス宣言より前の注釈に `@RequireFeature` があるもの。(a'') メソッドにだけ付いているもの。")
    o.append("- (b) 行頭の `@Scheduled` の数。(b') そのメソッドの注釈ブロック、またはクラス単位に `@BackgroundFeaturePolicy` があるもの。"
             "(b'') 陣 A2 の閉鎖: `SKIP_WHEN_DISABLED` で gateKeys に閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` を含むもの（閉鎖中は止まる）と、"
             "`ALWAYS` のもの（閉鎖中も動かし続ける。陣 A2b で F 区分 25 件を監査し、21 件を前者へ切り替え 4 件を K2 へ移したため、区分 F の行は 0。[`background-keep-running.txt`](background-keep-running.txt) と完全一致。番人 `EarlyReleaseBackgroundClosureGuardTest`）。")
    o.append("- (c) 行頭の `@EventListener` / `@TransactionalEventListener` の数。")
    o.append("- (d) `config/SecurityConfig.java` の `requestMatchers(...).permitAll()` の文字列パスを、全 `@RestController` のエンドポイント（クラスの `@RequestMapping` とメソッドの `*Mapping` の連結）とセグメント単位で照合した結果。"
             "照合先が範囲外のものだけを範囲外とした（1 本でも範囲内の Controller に照合すれば範囲内）。`/**`（全体共通の OPTIONS）は対象外。")
    o.append("- 既存 gate_key: 範囲外パッケージの Controller が使う `@RequireFeature(\"…\")` のキーと、`feature-inventory.yaml` 上の `feature_key`。")
    o.append("- (e) `frontend/app/pages/` 直下のディレクトリを名前から対応パッケージへ写像した結果。確信が持てないものは「要確認」に分け、件数に含めない。`e2e/` はテスト用のため除外。")
    o.append("- (g) `frontend/app/pages/` の全ページをルートパターン単位で判定した結果（陣 A4-0。`scripts/page_inventory.py`）。規則は (g) 節に書く。\n")
    o.append("## (a)〜(c)（範囲外パッケージ別）\n")
    o.append("| パッケージ | (a) @RestController | (a') クラス単位 @RequireFeature 済 | (a'') メソッド単位のみ | (b) @Scheduled | (b') @BackgroundFeaturePolicy 済 | (c) EventListener | (d) permitAll 範囲外パス | 既存 gate_key（台帳 feature_key） |")
    o.append("|---|---:|---:|---:|---:|---:|---:|---:|---|")
    permit_count = {}
    for p, pk in d["permit_out"]:
        for x in pk:
            permit_count.setdefault(x, set()).add(p)
    for p in d["out_pkgs"]:
        v = per[p]
        gk = v["gates"]
        gk_txt = "<br>".join(f"`{k}`" + (f" → {', '.join(f'`{x}`' for x in g2f[k])}" if g2f.get(k) else " → 台帳に無し")
                             for k in sorted(gk)) or "—"
        pm = len(permit_count.get(p, set()))
        o.append(f"| `{p}` | {v['controllers']} | {v['cls_gated']} | {v['mth_gated']} | {v['sched']} | {v['sched_pol']} | {v['listeners']} | {pm} | {gk_txt} |")
    o.append(f"| **合計（{n_out} パッケージ）** | **{tot['controllers']}** | **{tot['cls_gated']}** | **{tot['mth_gated']}** | **{tot['sched']}** | **{tot['sched_pol']}** | **{tot['listeners']}** | **{len(d['permit_out'])}** | |")
    o.append("")
    o.append("## (d) SecurityConfig.java の permitAll に載る範囲外パス\n")
    o.append("| 公開パス | 所属パッケージ（照合先） |\n|---|---|")
    for p, pk in d["permit_out"]:
        o.append(f"| `{p}` | {', '.join('`'+x+'`' for x in pk)} |")
    o.append("")
    o.append("Controller を持たない permitAll パスの手動判定（陣 A3-6 で確定。`PERMIT_NON_CONTROLLER`）:\n")
    o.append("| 公開パス | 判定 | 理由 |\n|---|---|---|")
    for p, verdict, reason in d["permit_manual"]:
        o.append(f"| `{p}` | {verdict} | {reason} |")
    o.append("")
    o.append("照合できなかった permitAll パス（手動判定にも無い。`test_extract_inventory.py` が赤にする）: "
             + (", ".join(f"`{x}`" for x in d["permit_unmatched"]) or "なし") + "\n")
    o.append("範囲外のまま閉じる受信口（補正 2: 決済・LINE・受信口。A1 で他の範囲外と同じくクラス単位の閉鎖キーで 403）: "
             + ", ".join(f"`{x}`" for x in CLOSED_RECEIVER_PATHS) + "\n")
    o.append("## (e) frontend/app/pages 配下の範囲外ページディレクトリ\n")
    o.append("| ディレクトリ | 対応パッケージ | 判定根拠 |\n|---|---|---|")
    for dname, pk, basis in d["fe_out"]:
        o.append(f"| `pages/{dname}/` | `{pk}` | {basis} |")
    o.append("")
    o.append("判定保留（件数に含めない）: " + ", ".join(f"`pages/{x}/`（{b}）" for x, b in d["fe_unknown"]) + "\n")
    # (f) 範囲内画面が叩く範囲外 API（陣 A3-0）。抽出は extract_screen_api_deps.py（循環を避けて遅延 import）
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    import extract_screen_api_deps as deps
    o.append(deps.emit_section(deps.analyze()))
    o.append("(e) は A0 のディレクトリ名からの写像で、保留を含む。ページ単位の判定の正本は (g)（陣 A4-0）。\n")
    o += d["pages_md"]
    o.append("## 全体合計\n")
    o.append("| 項目 | 件数 | 内訳・備考 |\n|---|---:|---|")
    o.append(f"| 範囲外パッケージ数 | {n_out} | 補正後の範囲内（実在 {d['scope_in_existing']}）を除く全 top-level パッケージ |")
    o.append(f"| (a) 範囲外 `@RestController` ファイル数 | {tot['controllers']} | クラス単位 `@RequireFeature` 済 {tot['cls_gated']}、メソッド単位のみ {tot['mth_gated']}、未付与 {tot['controllers']-tot['cls_gated']-tot['mth_gated']} |")
    o.append(f"| (b) 範囲外 `@Scheduled` メソッド数 | {tot['sched']} | `@BackgroundFeaturePolicy` 済 {tot['sched_pol']}（未付与 {d['sched_unpolicied']}）。(b'') 閉鎖キー入り SKIP {tot['sched_closure_skip']}、keep-running {tot['sched_always']}（ALWAYS。[一覧](background-keep-running.txt)） |")
    o.append(f"| (c) 範囲外 EventListener 数 | {tot['listeners']} | |")
    o.append(f"| (d) permitAll の範囲外パス | {len(d['permit_out'])} | 重複を除いた数。範囲内と判定したパス {d["permit_in"]} は除く。手動判定 {len(d['permit_manual'])}、照合不能 {len(d['permit_unmatched'])} |")
    o.append(f"| (e) 範囲外ページディレクトリ | {len(d['fe_out'])} | 判定保留 {len(d['fe_unknown'])} は件数に含めない。範囲内ページ {d['fe_in']} |")
    o.append(d["pages_total_row"] + "\n")
    o.append("### 注意事項\n")
    o.append("- (b') が全件 policy 済みかどうかは注釈ブロックの検出結果。閉鎖（A2）の前に実ファイルで `DROP_WHEN_DISABLED` の動作を確認すること。")
    o.append(f"- (a') の {tot['cls_gated']} 件はクラス単位の付与がある。うち閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` を含むもの {tot['closure']} 件（A1 の完了条件は (a) と同数。番人 `EarlyReleaseClosureGuardTest`）。")
    o.append("- `matching` は都道府県マスタ API のみ範囲内。残りの `matching` Controller と `matching` ページ（`pages/matching/`）は範囲外として数える。")
    o.append("- Controller を持たない permitAll パス（Swagger・OpenAPI 文書・STOMP 端点）は (d) 節の手動判定表で範囲を確定した（陣 A3-6）。"
             "新しい permitAll パスが照合不能のまま増えると `test_extract_inventory.py` が赤にする。")
    print("\n".join(o))


if __name__ == "__main__":
    main()
