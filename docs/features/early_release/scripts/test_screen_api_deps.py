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


if __name__ == "__main__":
    unittest.main()
