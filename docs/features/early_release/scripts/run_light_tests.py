#!/usr/bin/env python3
"""軽量検査で、別の手順が流す試験を除いて自動発見する。

除く試験（同じ試験を二度流さない）:
- test_screen_api_deps: 必須チェック「Compile & Test」で流す。
- test_scope_out_mentions: PR 軽量検査の手順「先行リリースの範囲外の言及の凍結台帳」で流す（構文解析の依存が要り、
  実リポジトリを走査する。失敗をその手順の名前で示すため、ここでは流さない）。
"""
import os
import sys
import unittest


EXCLUDED_MODULES = {"test_screen_api_deps", "test_scope_out_mentions"}


def exclude_modules(suite):
    """発見済みの試験から対象モジュールだけ除く。読み込み失敗は残して赤にする。"""
    selected = unittest.TestSuite()
    for test in suite:
        if isinstance(test, unittest.TestSuite):
            selected.addTest(exclude_modules(test))
        elif test.__class__.__module__ not in EXCLUDED_MODULES:
            selected.addTest(test)
    return selected


def main():
    directory = os.path.dirname(os.path.abspath(__file__))
    suite = unittest.defaultTestLoader.discover(directory, pattern="test_*.py")
    result = unittest.TextTestRunner(verbosity=2).run(exclude_modules(suite))
    return 0 if result.wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main())
