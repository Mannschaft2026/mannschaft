#!/usr/bin/env python3
"""軽量検査の自動発見と必須チェックとの分担の回帰試験。"""
import os
import shutil
import subprocess
import sys
import tempfile
import unittest


class LightDiscoveryTest(unittest.TestCase):
    def run_fixture(self, files):
        with tempfile.TemporaryDirectory() as directory:
            shutil.copy(os.path.join(os.path.dirname(__file__), "run_light_tests.py"), directory)
            for name, contents in files.items():
                with open(os.path.join(directory, name), "w", encoding="utf-8") as stream:
                    stream.write(contents)
            return subprocess.run([sys.executable, os.path.join(directory, "run_light_tests.py")],
                                  capture_output=True, text=True)

    def test_新規試験は自動発見し画面API試験と範囲外の言及の試験だけ除く(self):
        case = "import unittest\nclass T(unittest.TestCase):\n def test_sample(self): %s\n"
        result = self.run_fixture({"test_screen_api_deps.py": case % "self.fail('excluded')",
                                   "test_scope_out_mentions.py": case % "self.fail('excluded')",
                                   "test_new_feature.py": case % "pass"})
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("test_sample (test_new_feature.T.test_sample)", result.stderr)
        self.assertNotIn("excluded", result.stderr)
        self.assertIn("Ran 1 test", result.stderr)

    def test_新規試験の失敗と読み込み失敗は赤(self):
        for name, contents in [("test_new_feature.py", "import unittest\nclass T(unittest.TestCase):\n def test_fail(self): self.fail()\n"),
                               ("test_screen_api_deps.py", "raise RuntimeError('import failure')\n")]:
            with self.subTest(name=name):
                result = self.run_fixture({name: contents})
                self.assertNotEqual(result.returncode, 0, result.stderr)
                self.assertIn("FAILED", result.stderr)


if __name__ == "__main__":
    unittest.main()
