#!/usr/bin/env python3
"""範囲内画面が叩く API の正本（scope-in-screen-apis.tsv）の陳腐化検出（戦役 CMP-261201-2347、陣 A3-0）。

閉鎖中の範囲内 API 巡回 IT（ExtendedScopeInScopePatrolIT）は、コミット済みの TSV を入力に読む。FE の画面や
composable、BE の Controller を変えたのに TSV を再生成し忘れると、巡回は古い入力で緑のまま新しい依存を見逃す。
ここで「抽出スクリプトの出力 == コミット済み TSV」を比べ、再生成漏れを赤にする（必須チェック Compile & Test の同居 step `screen_api_list`（.github/workflows/backend-ci.yml の detect ジョブ）で実行）。

    python3 -m unittest discover -s docs/features/early_release/scripts -p 'test_screen_api_deps.py' -v
"""
import ntpath
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import extract_screen_api_deps as deps  # noqa: E402

TSV = os.path.join(deps.ROOT, "docs/features/early_release/scope-in-screen-apis.tsv")
REGEN = "python3 docs/features/early_release/scripts/extract_screen_api_deps.py --tsv --out docs/features/early_release/scope-in-screen-apis.tsv"


class ScreenApiDepsTsvTest(unittest.TestCase):
    def test_正本が抽出結果と一致する_画面やControllerの変更での再生成漏れ(self):
        generated = deps.emit_tsv(deps.analyze())
        with open(TSV, encoding="utf-8") as f:
            committed = f.read()
        if generated != committed:
            gen_lines, com_lines = set(generated.splitlines()), set(committed.splitlines())
            added = sorted(gen_lines - com_lines)[:20]
            removed = sorted(com_lines - gen_lines)[:20]
            self.fail("scope-in-screen-apis.tsv が抽出結果と一致しない。再生成すること: " + REGEN
                      + "\n抽出にだけある行（先頭20）:\n" + "\n".join(added)
                      + "\nTSV にだけある行（先頭20）:\n" + "\n".join(removed))

    def test_先頭の変数は同じファイルの三項束縛で展開し_別パッケージの同形パスを拾わない(self):
        class _Src:  # narrow_first_var が使うのは text だけ
            text = ("const base = props.scopeType === 'team' ? 'teams' : 'organizations'\n"
                    "async function a() { const base = props.scopeType === 'team' ? 'teams' : 'organizations' }\n")

        v = "/api/v1/\x00base\x01/\x00id\x01/members"
        self.assertEqual(deps.narrow_first_var(v, _Src),
                         ["/api/v1/teams/\x00id\x01/members", "/api/v1/organizations/\x00id\x01/members"])
        # 束縛が見つからない・食い違う場合は展開しない（取りこぼしより過大検出の側に倒す）
        _Src.text = "const base = x ? 'a' : 'b'\nconst base = y ? 'c' : 'd'\n"
        self.assertEqual(deps.narrow_first_var(v, _Src), [v])
        _Src.text = ""
        self.assertEqual(deps.narrow_first_var(v, _Src), [v])
        # 三項式でない同名の束縛が混ざるときは展開しない（過大検出の側に倒す）
        _Src.text = ("const base = props.scopeType === 'team' ? 'teams' : 'organizations'\n"
                     "function f() { const base = props.base }\n")
        self.assertEqual(deps.narrow_first_var(v, _Src), [v])

    def test_範囲外ウィジェットの部品表は範囲内画面から静的に到達しない(self):
        """陣 A3-3: 部品表の部品は BE のウィジェット一覧に載ったときだけ遅延読み込みで描画する。範囲内画面から
        タグ・静的 import で届くと、閉鎖中も読み込まれて範囲外 API を叩き得る（上の表から黙って消えるだけになる）。"""
        gated = deps.analyze()["gated"]
        self.assertGreater(len(gated), 0, "部品表が読めない: " + deps.GATED_WIDGET_REGISTRY)
        reached = [g["comp"] for g in gated if g["static"]]
        self.assertEqual(reached, [], "範囲内画面から静的に到達する部品表の部品")
        # 部品表の部品は実際に範囲外 API を叩く（部品表が飾りでないこと）
        self.assertTrue(any(g["out"] for g in gated))

    def test_管理者レンズの範囲外単品APIは範囲内画面から静的に到達せず部品からだけ届く(self):
        """陣 A3-3: 管理者レンズの支払・通報・予約サマリ・予算の単品 API は閉鎖中 403 FEATURE_GATE_001。範囲内画面から
        静的に届くと巡回 IT が範囲内の API の閉鎖 403 として観測する。部品表経由でだけ届くこと（抽出が辿れていること）を確かめる。"""
        d = deps.analyze()
        gated_only = {p for g in d["gated"] for (_, p) in g["only"]}
        for path in ("/api/v1/dashboard/organization/{orgSlug}/admin-payment-summary",
                     "/api/v1/dashboard/team/{teamSlug}/admin-report-stats",
                     "/api/v1/dashboard/organization/{orgSlug}/admin-report-stats",
                     "/api/v1/dashboard/team/{teamSlug}/admin-reservation-summary",
                     "/api/v1/dashboard/team/{teamSlug}/admin-budget-summary",
                     "/api/v1/dashboard/organization/{orgSlug}/admin-budget-summary"):
            self.assertNotIn(("GET", path), d["api"], "範囲内画面から静的に届く: " + path)
            self.assertIn(path, gated_only, "部品表の部品から辿れない（抽出の盲点）: " + path)
        # 範囲内のレンズ API（メンバー統計・業務アラート）は範囲内画面から辿れる
        for path in ("/api/v1/dashboard/team/{teamSlug}/admin-member-stats",
                     "/api/v1/dashboard/organization/{orgSlug}/admin-business-alert"):
            self.assertIn(("GET", path), d["api"], "範囲内画面から辿れない（抽出の盲点）: " + path)

    def test_プロフィールは範囲内だが通報APIは閉鎖中に読み込まない部品に限る(self):
        d = deps.analyze()
        self.assertIn(("GET", "/api/v1/public/users/{userId}"), d["api"])
        operations = {
            ("GET", "/api/v1/person-reports/eligible-scopes"),
            ("POST", "/api/v1/person-reports"),
        }
        self.assertTrue(operations.isdisjoint(d["api"]), "閉鎖中の巡回に人への通報APIが含まれる")
        dialog = next(g for g in d["gated"] if g["key"] == "person-report-dialog")
        self.assertFalse(dialog["static"])
        self.assertTrue(operations.issubset(dialog["out"]))

    def test_パス途中の三項束縛を候補ごとに展開できる(self):
        class Fake:
            pass
        src = Fake()
        text = ("async function f(scopeType, slug) {\n"
                "  const base = scopeType === 'TEAM' ? `team/${slug}` : `organization/${slug}`\n"
                "  return api(`/api/v1/dashboard/${base}/admin-x`)\n"
                "}\n")
        src.masked, src.lits = deps.lex(text)
        src.fns = deps.functions(src.masked)
        src.owner_of = lambda pos: deps.Src.owner_of(src, pos)
        alts = deps.alt_bindings(src)
        lit = next(v for (_, _, v) in src.lits if "/api/v1" in v)
        got = sorted(deps.normalize(c) for c in deps.expand_inner(lit, "f", alts))
        self.assertEqual(got, [("api", "v1", "dashboard", "organization", "\x00", "admin-x"),
                               ("api", "v1", "dashboard", "team", "\x00", "admin-x")])

    def test_引数の型にセミコロン区切りのオブジェクト型がある関数も関数として切り出す(self):
        # `params?: { page?: number; size?: number }` の `;` で関数の切り出しを打ち切ると、本体の API 呼び出しが
        # 外側の composable 関数に帰属し、その composable を使う全画面から届くと過大に数えていた（陣 A4-2 T5）。
        text = ("export function useX() {\n"
                "  async function getSupporters(slug: string, params?: { page?: number; size?: number }) {\n"
                "    return api(`/api/v1/teams/${slug}/supporters`)\n"
                "  }\n"
                "  return { getSupporters }\n"
                "}\n")
        masked, lits = deps.lex(text)
        fns = deps.functions(masked)
        self.assertIn("getSupporters", [n for n, _, _ in fns])

        class Fake:
            pass
        src = Fake()
        src.fns = fns
        pos = next(st for (st, _, v) in lits if "/api/v1" in v)
        self.assertEqual(deps.Src.owner_of(src, pos), "getSupporters")

    def test_式本体の矢印関数は式の終わりで切り出し_後ろの関数を巻き込まない(self):
        # `const f = (e) => expr` の本体は depth 0 の改行で終わる。後ろの `{` まで走査すると、無関係な範囲
        # （下の関数の API 呼び出し）まで f の本体に含めてしまう（陣 A4-2 T5 検分）。
        text = ("const dateOf = (dt: string) => dt.split('T')[0] ?? ''\n"
                "const isMultiDay = (e: Item) => dateOf(e.startAt) !== dateOf(e.endAt)\n"
                "const load = (id: string) => api(\n"
                "  `/api/v1/x/${id}`,\n"
                ")\n"
                "const o = {\n"
                "  mine: (c?: string) =>\n"
                "    api(`/api/v1/z/me${c}`),\n"
                "}\n"
                "if (ready) {\n"
                "  api(`/api/v1/y`)\n"
                "}\n")
        masked, lits = deps.lex(text)
        fns = {n: (s, e) for n, s, e in deps.functions(masked)}
        self.assertEqual(text[fns["isMultiDay"][0]:fns["isMultiDay"][1]].count("\n"), 0)
        self.assertNotIn("api(", text[fns["isMultiDay"][0]:fns["isMultiDay"][1]])

        class Fake:
            pass
        src = Fake()
        src.fns = list(deps.functions(masked))
        owners = {v.split("/")[3]: deps.Src.owner_of(src, st) for (st, _, v) in lits if "/api/v1" in v}
        # 複数行にわたる式本体（括弧の中の改行）・次の行から始まる式本体は最後まで含める。式の外の呼び出しはどの関数にも属さない。
        self.assertEqual(owners, {"x": "load", "z": "mine", "y": None})

    def test_部品表の書式を読める(self):
        sample = ("  'recruitment-feed': defineAsyncComponent(() => import('~/components/widgets/WidgetRecruitmentFeed.vue')),\n"
                  "  favorites: defineAsyncComponent(() => import('~/components/widgets/WidgetFavorites.vue')),\n")
        self.assertEqual([(m.group(1), m.group(2)) for m in deps.GATED_WIDGET_RE.finditer(sample)],
                         [("recruitment-feed", "components/widgets/WidgetRecruitmentFeed.vue"),
                          ("favorites", "components/widgets/WidgetFavorites.vue")])


class PathNormalizationTest(unittest.TestCase):
    """Windows で範囲外 API の行が丸ごと消えた事故（パス区切りの混在）の再発防止。
    ntpath（Windows のパス規則）を注入するので、ubuntu の CI でも修正を外せば赤になる。"""

    ROOT_WIN = "C:\\repo\\mannschaft"

    def test_基準パスは区切り混在にならない(self):
        fe, pages = deps.base_paths(self.ROOT_WIN, ntpath)
        self.assertEqual(fe, "C:\\repo\\mannschaft\\frontend\\app")
        self.assertEqual(pages, "C:\\repo\\mannschaft\\frontend\\app\\pages")

    def test_import解決の結果は辞書キー_walk由来_と同じ表記(self):
        fe, _ = deps.base_paths(self.ROOT_WIN, ntpath)
        walked = ntpath.join(fe, "composables", "useApi.ts")  # os.walk(FE) が作るキー
        src = ntpath.join(fe, "pages", "index.vue")
        for spec in ("~/composables/useApi", "../composables/useApi"):
            r = deps._resolve_import(spec, src, pm=ntpath, fe=fe, isfile=lambda p: p == walked)
            self.assertEqual(r, walked, spec)

    def test_実環境の基準パスは正規化済み(self):
        self.assertEqual(deps.FE, os.path.normpath(deps.FE))
        self.assertEqual(deps.FE_PAGES, os.path.normpath(deps.FE_PAGES))


if __name__ == "__main__":
    unittest.main()
