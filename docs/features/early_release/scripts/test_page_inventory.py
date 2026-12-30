#!/usr/bin/env python3
"""page_inventory.py の単体テストと、正本 2 ファイル（scope-in-routes.txt / scope-out-routes.txt）の整合検査。

実行（リポジトリルートで）:
    python3 -m unittest discover -s docs/features/early_release/scripts -p 'test_*.py'

PR 軽量検査は `python3 docs/features/early_release/scripts/run_light_tests.py` で自動発見し、
必須チェックで実行する test_screen_api_deps.py のみ除く。ページを足した・消したのに正本を再生成していない、
1 ページが両方に載る・どちらにも載らない、範囲外パターンが範囲内パターンの前置きになる、を赤にする。
"""
import os
import sys
import tempfile
import textwrap
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import page_inventory as pi  # noqa: E402
from page_route_rules import CONCRETE_OUT, IN, OUT, ROUTE_RULES, UNDECIDED  # noqa: E402


class RoutePatternTest(unittest.TestCase):
    def test_index_は親のルートになる(self):
        self.assertEqual(pi.route_pattern("index.vue"), "/")
        self.assertEqual(pi.route_pattern("todos/index.vue"), "/todos")
        self.assertEqual(pi.route_pattern("teams/[slug]/index.vue"), "/teams/*")

    def test_動的セグメントは星_catch_allは二重星(self):
        self.assertEqual(pi.route_pattern("teams/[slug].vue"), "/teams/*")
        self.assertEqual(pi.route_pattern("scopes/[scopeType]/[scopeId]/no-shows.vue"), "/scopes/*/*/no-shows")
        self.assertEqual(pi.route_pattern("docs/[...path].vue"), "/docs/**")
        self.assertEqual(pi.route_pattern("a/[[opt]].vue"), "/a/*")

    def test_e2e_を除いて列挙する(self):
        with tempfile.TemporaryDirectory() as d:
            for rel in ("index.vue", "e2e/x.vue", "e2e/sub/y.vue", "teams/[slug].vue", "teams/a.spec.ts"):
                p = os.path.join(d, rel)
                os.makedirs(os.path.dirname(p), exist_ok=True)
                open(p, "w").close()
            self.assertEqual(pi.list_pages(d), ["index.vue", "teams/[slug].vue"])


class PatternMatchTest(unittest.TestCase):
    def test_星は1セグメント_二重星は自身を含む配下(self):
        self.assertTrue(pi.pattern_matches("/teams/*", "/teams/*"))
        self.assertFalse(pi.pattern_matches("/teams/*", "/teams/*/bulletin"))
        self.assertTrue(pi.pattern_matches("/villages/**", "/villages"))
        self.assertTrue(pi.pattern_matches("/villages/**", "/villages/*/admin"))
        self.assertFalse(pi.pattern_matches("/villages/**", "/village"))
        self.assertTrue(pi.pattern_matches("/teams/*/matches/**", "/teams/*/matches/*/live"))

    def test_具体値と前置き(self):
        self.assertTrue(pi.is_instance_of("/features/shift", "/features/*"))
        self.assertFalse(pi.is_instance_of("/features/*", "/features/*"))
        self.assertFalse(pi.is_instance_of("/features/shift/x", "/features/*"))
        self.assertTrue(pi.is_segment_prefix("/teams/*/advertiser", "/teams/*/advertiser/register"))
        self.assertTrue(pi.is_segment_prefix("/my", "/my/files"))
        self.assertFalse(pi.is_segment_prefix("/my/files", "/my/files"))
        self.assertFalse(pi.is_segment_prefix("/my/files", "/my"))


class ApiPathsTest(unittest.TestCase):
    def test_テンプレートとクエリを正規化する(self):
        text = textwrap.dedent("""
            api(`/api/v1/teams/${teamId}/events/${eventId}/dismissal`)
            api('/api/v1/contacts')
            api(`/api/v1/contacts?${query}`)
            api(`${base}/analytics${qs ? `?${qs}` : ''}`)
            api(`${buildBase(scopeType, scopeId)}/direct-mails/${id}`)
            const u = `${a}/${b}`
        """)
        self.assertEqual(pi.api_paths(text), {
            "/api/v1/teams/*/events/*/dismissal",
            "/api/v1/contacts",
            pi.SUFFIX + "/analytics",
            pi.SUFFIX + "/direct-mails/*",
        })


def ep(pkg, in_scope, path):
    return (pkg, in_scope, [s for s in path.strip("/").split("/") if s])


class PackagesOfTest(unittest.TestCase):
    ENDPOINTS = [
        ep("bulletin", True, "/api/v1/bulletin/threads/{id}"),
        ep("forms", False, "/api/v1/{scopeType}/{scopeId}/{x}/{y}"),
        ep("directmail", False, "/api/v1/teams/{id}/direct-mails/{mailId}"),
        ep("directmail", False, "/api/v1/organizations/{id}/direct-mails/{mailId}"),
        ep("team", True, "/api/v1/teams/{id}"),
        ep("payment", False, "/api/v1/teams/{id}/content-payment-gates"),
        ep("a", True, "/api/v1/x/{id}/one"),
        ep("b", False, "/api/v1/y/{id}/one"),
        ep("c", False, "/api/v1/z/{id}/one"),
    ]

    def test_具体セグメントの一致が多いものだけを採る(self):
        self.assertEqual(pi.packages_of("/api/v1/bulletin/threads/*", self.ENDPOINTS), {("bulletin", True)})

    def test_後置き照合(self):
        self.assertEqual(pi.packages_of(pi.SUFFIX + "/direct-mails/*", self.ENDPOINTS), {("directmail", False)})

    def test_前置き照合(self):
        # 組立途中のベース URL。汎用の {scopeType}/{scopeId} 側より具体的な bulletin を採る
        self.assertEqual(pi.packages_of("/api/v1/bulletin", self.ENDPOINTS), {("bulletin", True)})

    def test_決済ゲートは判定に使わない(self):
        self.assertEqual(pi.packages_of("/api/v1/teams/*/content-payment-gates", self.ENDPOINTS), set())

    def test_3パッケージ以上に割れる汎用パスは捨てる(self):
        self.assertEqual(pi.packages_of("/api/v1/*/*/one", self.ENDPOINTS), set())


class MachineVerdictTest(unittest.TestCase):
    def test_判定(self):
        self.assertEqual(pi.machine_verdict(set())[0], UNDECIDED)
        self.assertEqual(pi.machine_verdict({("bulletin", True), ("team", True)})[0], IN)
        self.assertEqual(pi.machine_verdict({("village", False), ("team", True)})[0], OUT)
        self.assertEqual(pi.machine_verdict({("village", False), ("bulletin", True)})[0], UNDECIDED)
        # 範囲外パッケージ内の範囲内例外（都道府県マスタ）は基盤として扱う
        self.assertEqual(pi.machine_verdict({("matching", False), (pi.MASTER_DATA, True)})[0], OUT)

    def test_同じルートの複数ページで割れたら要判断(self):
        rows = [("teams/[slug].vue", "/teams/*", IN, "a", "api", set()),
                ("teams/[slug]/index.vue", "/teams/*", OUT, "b", "api", set()),
                ("todos/index.vue", "/todos", IN, "c", "api", set())]
        g = pi.group_by_route(rows)
        self.assertEqual(g["/teams/*"][0], UNDECIDED)
        self.assertEqual(g["/todos"][0], IN)


class ClassifyFixtureTest(unittest.TestCase):
    """小さな FE ツリーで、composable・コンポーネントの辿り方と人手判定の優先を確かめる。"""

    FILES = {
        "pages/feat.vue": "<script setup>const { list } = useFeatApi()</script>",
        "pages/mixed.vue": "<script setup>useFeatApi(); useOutApi()</script>",
        "pages/shell.vue": "<template><FeatPanel /></template><script setup>useTeamApi()</script>",
        "pages/static.vue": "<template><p>static</p></template>",
        "pages/ruled.vue": "<script setup>useOutApi()</script>",
        "pages/outonly.vue": "<script setup>useOutApi()</script>",
        "composables/useFeatApi.ts": "export function useFeatApi() { return api('/api/v1/feat') }",
        "composables/useOutApi.ts": "export function useOutApi() { useApi(); return api('/api/v1/out') }",
        "composables/useTeamApi.ts": "export function useTeamApi() { return api(`/api/v1/teams/${id}`) }",
        "composables/useApi.ts": "export function useApi() { return api('/api/v1/everything') }",
        "components/FeatPanel.vue": "<script setup>useOutApi()</script>",
    }
    ENDPOINTS = [ep("bulletin", True, "/api/v1/feat"), ep("village", False, "/api/v1/out"),
                 ep("team", True, "/api/v1/teams/{id}"), ep("bulletin", True, "/api/v1/everything")]

    def test_分類(self):
        with tempfile.TemporaryDirectory() as d:
            for rel, body in self.FILES.items():
                p = os.path.join(d, rel)
                os.makedirs(os.path.dirname(p), exist_ok=True)
                with open(p, "w", encoding="utf-8") as f:
                    f.write(body)
            rules = [("/ruled", IN, "人手判定が優先")]
            rows = pi.classify(pages_dir=os.path.join(d, "pages"), fe_app=d, rules=rules, endpoints=self.ENDPOINTS)
            got = {route: (v, src) for _, route, v, _, src, _ in rows}
        self.assertEqual(got["/feat"], (IN, "api"))
        self.assertEqual(got["/mixed"], (UNDECIDED, "api"))
        self.assertEqual(got["/shell"], (OUT, "api"), "基盤 API しか無いページはコンポーネントまで辿る")
        self.assertEqual(got["/static"], (UNDECIDED, "api"))
        self.assertEqual(got["/ruled"], (IN, "rule"))
        self.assertEqual(got["/outonly"], (OUT, "api"), "基盤 useApi の中は辿らない")


class RoutesFileFormatTest(unittest.TestCase):
    def test_render_と_parse_の往復(self):
        grouped = {"/a": (IN, "api: x", ["a.vue"]), "/b": (OUT, "rule: y", ["b.vue"]),
                   "/c": (UNDECIDED, "rule: z", ["c.vue"])}
        tin, tout = pi.render(grouped)
        self.assertEqual(pi.parse_routes(tin), (["/a"], []))
        pats, und = pi.parse_routes(tout)
        self.assertEqual(pats, ["/b"] + [c for c, _, _ in CONCRETE_OUT])
        self.assertEqual(und, ["/c"])


    def test_正本の理由は無関係な変更で揺れない_パッケージ名を含めない(self):
        def rows(detail):
            return [("a.vue", "/a", IN, "api: " + detail, "api", set()), ("b.vue", "/b", UNDECIDED, "api: 範囲内（x）と範囲外（%s）の API が混在" % detail, "api", set())]
        r1 = pi.render(pi.group_by_route(rows("auth, role")))
        r2 = pi.render(pi.group_by_route(rows("auth, role, team")))
        self.assertEqual(r1, r2)
        self.assertNotIn("auth", r1[0])
        self.assertIn("# api: 機械判定", r1[0])


class ClosedRoutesTsTest(unittest.TestCase):
    """範囲外ルートの FE 定数（生成 TS）の書式と失敗条件（AC-5）。"""

    def test_生成TSはリテラル配列で手書き禁止の見出しと再生成コマンドを持つ(self):
        ts = pi.render_closed_routes_ts(["/pricing", "/teams/*/shifts"])
        self.assertIn("自動生成", ts)
        self.assertIn("手書き禁止", ts)
        self.assertIn("page_inventory.py --write", ts)
        self.assertIn("export const EXTENDED_SCOPE_CLOSED_ROUTES = [", ts)
        self.assertIn("] as const", ts)
        self.assertEqual(pi.parse_closed_routes_ts(ts), ["/pricing", "/teams/*/shifts"])

    def test_二重星が混ざったら生成失敗(self):
        with self.assertRaises(ValueError):
            pi.render_closed_routes_ts(["/pricing", "/villages/**"])

    def test_空の閉鎖表は生成失敗(self):
        with self.assertRaises(ValueError):
            pi.render_closed_routes_ts([])


class CommittedRoutesConsistencyTest(unittest.TestCase):
    """実リポジトリの全ページと正本 2 ファイルの整合（番人）。"""

    @classmethod
    def setUpClass(cls):
        cls.rows = pi.classify()
        cls.grouped = pi.group_by_route(cls.rows)
        with open(pi.SCOPE_IN_ROUTES, encoding="utf-8") as f:
            cls.in_text = f.read()
        with open(pi.SCOPE_OUT_ROUTES, encoding="utf-8") as f:
            cls.out_text = f.read()
        cls.in_pats, in_und = pi.parse_routes(cls.in_text)
        cls.out_pats, cls.undecided = pi.parse_routes(cls.out_text)
        assert not in_und, "scope-in-routes.txt に要判断行があってはならない"

    def test_正本が生成結果と一致する_ページの追加削除や判定変更の再生成漏れ(self):
        tin, tout = pi.render(self.grouped)
        self.assertEqual(self.in_text, tin, "scope-in-routes.txt を page_inventory.py --write で再生成すること")
        self.assertEqual(self.out_text, tout, "scope-out-routes.txt を page_inventory.py --write で再生成すること")

    def test_生成TSが範囲外正本と完全一致する_再生成漏れと二重星の混入(self):
        self.assertTrue(os.path.exists(pi.CLOSED_ROUTES_TS), "frontend/app/constants/extendedScopeRoutes.generated.ts が無い（page_inventory.py --write）")
        with open(pi.CLOSED_ROUTES_TS, encoding="utf-8") as f:
            ts_text = f.read()
        self.assertEqual(pi.parse_closed_routes_ts(ts_text), self.out_pats, "生成 TS の配列が scope-out-routes.txt と一致しない")
        self.assertEqual(ts_text, pi.render_closed_routes_ts(self.out_pats), "生成 TS を page_inventory.py --write で再生成すること")
        self.assertFalse([p for p in self.out_pats if "**" in p], "範囲外パターンに ** が混入している")

    def test_全ページがちょうど一方に属する(self):
        concrete = {c for c, _, _ in CONCRETE_OUT}
        page_routes = {route for _, route, _, _, _, _ in self.rows}
        self.assertEqual(len(self.in_pats), len(set(self.in_pats)), "scope-in-routes.txt に重複がある")
        out_page_pats = [p for p in self.out_pats if p not in concrete]
        self.assertEqual(len(self.out_pats), len(set(self.out_pats)), "scope-out-routes.txt に重複がある")
        buckets = [set(self.in_pats), set(out_page_pats), set(self.undecided)]
        for route in sorted(page_routes):
            hits = sum(route in b for b in buckets)
            self.assertEqual(hits, 1, f"{route} は範囲内・範囲外・要判断のちょうど 1 つに属すること（{hits} 件）")
        self.assertEqual(set().union(*buckets), page_routes, "ページの無いパターンが正本にある")

    def test_範囲外パターンは範囲内パターンの前置きにならない_閉鎖プレフィクスとして安全(self):
        for o in self.out_pats:
            for i in self.in_pats:
                self.assertFalse(pi.is_segment_prefix(o, i), f"範囲外 {o} が範囲内 {i} を前置きで閉じてしまう")

    def test_具体値の閉鎖は範囲内の動的パターンの一例(self):
        for c, parent, _ in CONCRETE_OUT:
            self.assertIn(parent, self.in_pats)
            self.assertTrue(pi.is_instance_of(c, parent), c)
            self.assertIn(c, self.out_pats)

    def test_人手判定はどれも1ページ以上に効いている_死んだ規則を残さない(self):
        routes = {route for _, route, _, _, _, _ in self.rows}
        for pat, _, reason in ROUTE_RULES:
            self.assertTrue(any(pi.pattern_matches(pat, r) for r in routes), f"どのページにも当たらない規則: {pat}（{reason}）")

    def test_具体値パターンが範囲内の星パターンの一例になる組合せは具体値の閉鎖だけ(self):
        concrete = {c for c, _, _ in CONCRETE_OUT}
        for o in self.out_pats:
            if o in concrete:
                continue
            for i in self.in_pats:
                if pi.is_instance_of(o, i):
                    self.fail(f"範囲外 {o} が範囲内 {i} の一例になっている（CONCRETE_OUT に載せるか判定を見直す）")
        for c, parent, _ in CONCRETE_OUT:
            for i in self.in_pats:
                if i != parent and len(pi.pattern_segs(i)) == len(pi.pattern_segs(c)) and pi.is_instance_of(c, i):
                    self.assertTrue(pi.is_instance_of(parent, i) or pi.is_instance_of(i, parent) or i == parent,
                                    f"{c} の親が曖昧（{parent} と {i}）")

    def test_全規則が最初に一致した規則として1回以上使われる_先行規則に隠れた死に規則を残さない(self):
        used = set()
        for _, route, _, _, _, _ in self.rows:
            for idx, (pat, _, _) in enumerate(ROUTE_RULES):
                if pi.pattern_matches(pat, route):
                    used.add(idx)
                    break
        for idx, (pat, _, reason) in enumerate(ROUTE_RULES):
            self.assertIn(idx, used, f"先行規則に隠れて最初の一致にならない規則: {pat}（{reason}）")

    def test_要判断は理由つきで最小限(self):
        und = [r for r, v in self.grouped.items() if v[0] == UNDECIDED]
        self.assertEqual(sorted(und), sorted(self.undecided))
        for r in und:
            self.assertTrue(self.grouped[r][1].strip(), r)
        # マスター裁可 2026-12-06 で要判断は 0 件。増やすときは理由を添えてこの上限を見直す
        self.assertLessEqual(len(und), 0)

    def test_人への通報の閉鎖で公開プロフィールまで閉じない(self):
        self.assertIn("/public/users/*", self.in_pats)
        self.assertIn("/teams/*/admin/person-reports", self.out_pats)
        self.assertIn("/organizations/*/admin/person-reports", self.out_pats)

    def test_翻訳管理は範囲外_画面もAPI一覧も残さない(self):
        # マスター裁可 2026-12-18: 翻訳管理の機能は不要（CMP-261217-2355 S12）
        page = "/organizations/*/translations"
        self.assertIn(page, self.out_pats)
        self.assertNotIn(page, self.in_pats)
        tsv = os.path.join(pi.OUT_DIR, "scope-in-screen-apis.tsv")
        with open(tsv, encoding="utf-8") as f:
            rows = [line for line in f if "/api/v1/organizations/{orgId}/translations" in line]
        self.assertEqual(rows, [], "scope-in-screen-apis.tsv を extract_screen_api_deps.py で再生成すること")

    def test_ストレージ設定は範囲外_個人設定の残りは範囲内(self):
        # マスター裁可 2026-12-30「どちらも閉鎖中は隠す」（CMP-261217-2355 T15）
        page = "/settings/storage"
        self.assertIn(page, self.out_pats)
        self.assertNotIn(page, self.in_pats)
        # 個人設定の残り（一覧・アカウント）は範囲内のまま
        for r in ("/settings", "/settings/account"):
            self.assertIn(r, self.in_pats)

    def test_裁可の反映(self):
        v = {r: g[0] for r, g in self.grouped.items()}
        self.assertEqual(v["/pricing"], OUT)
        self.assertEqual(v["/teams/*/supporters"], OUT)
        for r in ("/teams/*/nav", "/teams/*/friends", "/teams/*/friend-feed", "/teams/*/friend-folders", "/teams/*/friend-forward-exports"):
            self.assertEqual(v[r], IN, r)
        for r in ("/admin/module-pricing", "/admin/storage-plans", "/admin/campaigns", "/admin/packages"):
            self.assertEqual(v[r], OUT, r)
        self.assertEqual(v["/profile/followers"], OUT)
        self.assertEqual(v["/teams/*/settings/faq-settings"], OUT)
        self.assertEqual(v["/me/guardianship/switch"], IN)
        self.assertEqual(v["/me/care-links"], IN)
        self.assertEqual(v["/admin/proxy-desk"], IN)
        self.assertEqual(v["/teams"], IN)
        for slug in ("shift", "billing", "matching", "forms"):
            self.assertIn(f"/features/{slug}", self.out_pats)


if __name__ == "__main__":
    unittest.main()
