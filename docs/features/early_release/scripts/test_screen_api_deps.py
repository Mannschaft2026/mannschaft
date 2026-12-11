#!/usr/bin/env python3
"""範囲内画面が叩く API の正本（scope-in-screen-apis.tsv）の陳腐化検出（戦役 CMP-261201-2347、陣 A3-0）。

閉鎖中の範囲内 API 巡回 IT（ExtendedScopeInScopePatrolIT）は、コミット済みの TSV を入力に読む。FE の画面や
composable、BE の Controller を変えたのに TSV を再生成し忘れると、巡回は古い入力で緑のまま新しい依存を見逃す。
ここで「抽出スクリプトの出力 == コミット済み TSV」を比べ、再生成漏れを赤にする（PR 軽量検査で実行）。

    python3 -m unittest discover -s docs/features/early_release/scripts -p 'test_screen_api_deps.py' -v
"""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import extract_screen_api_deps as deps  # noqa: E402

TSV = os.path.join(deps.ROOT, "docs/features/early_release/scope-in-screen-apis.tsv")
REGEN = ("python3 docs/features/early_release/scripts/extract_screen_api_deps.py --tsv "
         "> docs/features/early_release/scope-in-screen-apis.tsv")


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

    def test_部品表の書式を読める(self):
        sample = ("  'recruitment-feed': defineAsyncComponent(() => import('~/components/widgets/WidgetRecruitmentFeed.vue')),\n"
                  "  favorites: defineAsyncComponent(() => import('~/components/widgets/WidgetFavorites.vue')),\n")
        self.assertEqual([(m.group(1), m.group(2)) for m in deps.GATED_WIDGET_RE.finditer(sample)],
                         [("recruitment-feed", "components/widgets/WidgetRecruitmentFeed.vue"),
                          ("favorites", "components/widgets/WidgetFavorites.vue")])


if __name__ == "__main__":
    unittest.main()
