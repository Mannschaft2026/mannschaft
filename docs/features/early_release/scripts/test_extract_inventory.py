#!/usr/bin/env python3
"""範囲外機能の棚卸し（extract_inventory.py）の permitAll 判定と範囲の正本の番人（戦役 CMP-261201-2347、陣 A3-6）。

SecurityConfig の permitAll パスは、範囲内／範囲外の Controller に照合するか、Controller を持たない入口として
手動判定表（PERMIT_NON_CONTROLLER）に理由つきで載るかのどちらかでなければならない。照合不能のまま新しい
permitAll パスが増えると、範囲の内外が誰にも決められないまま公開される。

    python3 -m unittest discover -s docs/features/early_release/scripts -p 'test_extract_inventory.py' -v
"""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import extract_inventory as ei  # noqa: E402


class PermitAllClassificationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.result = ei.classify_permit_all(ei.rest_endpoints())

    def test_照合不能のpermitAllパスが残らない(self):
        self.assertEqual(self.result["unmatched"], [],
                         "Controller に照合せず、手動判定表 PERMIT_NON_CONTROLLER にも無い permitAll パス。"
                         "範囲内／範囲外／基盤を理由つきで決めて PERMIT_NON_CONTROLLER に足す")

    def test_手動判定表の行はSecurityConfigに実在しControllerに照合しない(self):
        permit = set(ei.permit_all_paths())
        manual = {p for p, _, _ in self.result["manual"]}
        for p in ei.PERMIT_NON_CONTROLLER:
            with self.subTest(path=p):
                self.assertIn(p, permit, "SecurityConfig の permitAll に無い死んだ行")
                self.assertIn(p, manual, "Controller に照合する（機械判定できる）のに手動判定表に載っている")

    def test_手動判定は範囲内_範囲外_基盤のいずれかで理由がある(self):
        allowed = {"範囲内", "範囲外", "基盤（範囲判定の対象外）"}
        for p, (verdict, reason) in ei.PERMIT_NON_CONTROLLER.items():
            with self.subTest(path=p):
                self.assertIn(verdict, allowed)
                self.assertTrue(reason.strip())

    def test_A3_6で確定した6件の判定(self):
        out = {p: pkgs for p, pkgs in self.result["out"]}
        manual = {p: verdict for p, verdict, _ in self.result["manual"]}
        # Stripe の受信口（Connect・広告請求）は範囲外のまま閉じる（README 決定 7・11-8。決済無効＝無料扱いは陣 A3-2）
        self.assertIn("/api/v1/webhooks/stripe/*", out)
        self.assertEqual(set(out["/api/v1/webhooks/stripe/*"]), {"payment", "advertising"})
        # 分割サイトマップは publicview（補正 1 で範囲内）
        self.assertIn("/sitemap-*.xml", self.result["in"])
        # Controller を持たない入口
        self.assertEqual(manual.get("/ws/**"), "範囲内")
        for p in ("/swagger-ui/**", "/swagger-ui.html", "/v3/api-docs/**"):
            self.assertEqual(manual.get(p), "基盤（範囲判定の対象外）", p)

    def test_セグメント照合_単一セグメントのワイルドカードと部分一致(self):
        self.assertTrue(ei.seg_match("/api/v1/webhooks/stripe/connect", "/api/v1/webhooks/stripe/*"))
        self.assertFalse(ei.seg_match("/api/v1/webhooks/stripe", "/api/v1/webhooks/stripe/*"))
        self.assertFalse(ei.seg_match("/api/v1/webhooks/stripe/a/b", "/api/v1/webhooks/stripe/*"))
        self.assertTrue(ei.seg_match("/sitemap-{page}.xml", "/sitemap-*.xml"))
        self.assertFalse(ei.seg_match("/sitemap.xml", "/sitemap-*.xml"))
        self.assertTrue(ei.seg_match("/api/v1/public/teams/{id}", "/api/v1/public/teams/*"))
        self.assertTrue(ei.seg_match("/api/v1/public/teams/{id}/x", "/api/v1/public/teams/**"))


class ScopeInTest(unittest.TestCase):
    def test_範囲内パッケージ行はすべて実在する(self):
        existing = {d for d in os.listdir(ei.APP) if os.path.isdir(os.path.join(ei.APP, d))}
        self.assertEqual(sorted(ei.SCOPE_IN - existing), [],
                         "scope-in.txt に載るが実在しないパッケージ（i18n は common/i18n が実体で common に含まれる）")


if __name__ == "__main__":
    unittest.main()
