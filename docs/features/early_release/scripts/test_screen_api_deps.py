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

    def test_範囲外ウィジェットの部品表は範囲内画面から静的に到達しない(self):
        """陣 A3-3: 部品表の部品は BE のウィジェット一覧に載ったときだけ遅延読み込みで描画する。範囲内画面から
        タグ・静的 import で届くと、閉鎖中も読み込まれて範囲外 API を叩き得る（上の表から黙って消えるだけになる）。"""
        gated = deps.analyze()["gated"]
        self.assertGreater(len(gated), 0, "部品表が読めない: " + deps.GATED_WIDGET_REGISTRY)
        reached = [g["comp"] for g in gated if g["static"]]
        self.assertEqual(reached, [], "範囲内画面から静的に到達する部品表の部品")
        # 部品表の部品は実際に範囲外 API を叩く（部品表が飾りでないこと）
        self.assertTrue(any(g["out"] for g in gated))

    def test_部品表の書式を読める(self):
        sample = ("  'recruitment-feed': defineAsyncComponent(() => import('~/components/widgets/WidgetRecruitmentFeed.vue')),\n"
                  "  favorites: defineAsyncComponent(() => import('~/components/widgets/WidgetFavorites.vue')),\n")
        self.assertEqual([(m.group(1), m.group(2)) for m in deps.GATED_WIDGET_RE.finditer(sample)],
                         [("recruitment-feed", "components/widgets/WidgetRecruitmentFeed.vue"),
                          ("favorites", "components/widgets/WidgetFavorites.vue")])


if __name__ == "__main__":
    unittest.main()
