"""範囲外の権限の FE 定数が、BE の分類表（PermissionExtendedScope.java）と一致することの番人（陣 A4-7 T8a）。"""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import permission_scope as ps  # noqa: E402


class PermissionScopeGeneratedTest(unittest.TestCase):
    def test_正本が生成結果と一致する_BEの分類表を変えたら再生成する(self):
        with open(ps.GENERATED_TS, encoding="utf-8") as f:
            self.assertEqual(f.read(), ps.render(ps.read_java()),
                             "python3 docs/features/early_release/scripts/permission_scope.py --write で再生成すること")

    def test_BEの表を読み取れている(self):
        names = ps.out_of_scope_names(ps.read_java())
        for expected in ("MANAGE_FILES", "MANAGE_SHIFTS", "MANAGE_RESERVATIONS", "jobs.manage"):
            self.assertIn(expected, names)
        self.assertNotIn("MANAGE_SCHEDULES", names)

    def test_表が読めない形になったら失敗する(self):
        with self.assertRaises(ValueError):
            ps.out_of_scope_names("public final class X {}")


if __name__ == "__main__":
    unittest.main()
