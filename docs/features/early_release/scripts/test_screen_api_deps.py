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


class PathNormalizationTest(unittest.TestCase):
    """Windows で範囲外 API の行が丸ごと消えた事故（パスの区切りの混在）の再発防止。"""

    def test_基準パスは正規化済み(self):
        self.assertEqual(deps.FE, os.path.normpath(deps.FE))
        self.assertEqual(deps.FE_PAGES, os.path.normpath(deps.FE_PAGES))
        self.assertTrue(deps.FE_PAGES.startswith(deps.FE + os.sep))

    def test_import解決の結果は画面ファイル辞書のキーと同じ表記(self):
        src = os.path.join(deps.FE_PAGES, "index.vue")
        r = deps._resolve_import("~/composables/useApi", src)
        if r is None:
            self.skipTest("composables/useApi が無い")
        self.assertEqual(r, os.path.normpath(r))
        self.assertTrue(r.startswith(deps.FE + os.sep))
        self.assertIn(r, {os.path.join(dp, f) for dp, _, fs in os.walk(os.path.dirname(r)) for f in fs})


if __name__ == "__main__":
    unittest.main()
