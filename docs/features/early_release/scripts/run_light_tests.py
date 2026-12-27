#!/usr/bin/env python3
"""軽量検査では必須チェック側で実行する画面 API 試験だけを除いて自動発見する。"""
import os
import sys
import unittest


EXCLUDED_MODULE = "test_screen_api_deps"


def exclude_screen_api(suite):
    """発見済みの試験から対象モジュールだけ除く。読み込み失敗は残して赤にする。"""
    selected = unittest.TestSuite()
    for test in suite:
        if isinstance(test, unittest.TestSuite):
            selected.addTest(exclude_screen_api(test))
        elif test.__class__.__module__ != EXCLUDED_MODULE:
            selected.addTest(test)
    return selected


def main():
    directory = os.path.dirname(os.path.abspath(__file__))
    suite = unittest.defaultTestLoader.discover(directory, pattern="test_*.py")
    result = unittest.TextTestRunner(verbosity=2).run(exclude_screen_api(suite))
    return 0 if result.wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main())
