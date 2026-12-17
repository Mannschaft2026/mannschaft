"""限定 IT が実際に成功した JUnit XML を確認する。"""
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


def verify(path):
    root = ET.parse(path).getroot()
    if root.tag != 'testsuite' or root.get('name') != 'com.mannschaft.app.template.SidebarModuleReachabilityIT':
        raise ValueError('対象クラスの testsuite がない')
    tests = int(root.attrib['tests'])
    if tests < 1 or int(root.attrib['skipped']) or int(root.attrib['failures']) or int(root.attrib['errors']):
        raise ValueError('テストが未実行、skip、または失敗')
    cases = root.findall('testcase')
    if len(cases) != tests:
        raise ValueError('テスト件数が一致しない')
    actual = [case for case in cases if case.get('name') == 'actualSidebars()']
    if (len(actual) != 1 or actual[0].get('classname') != root.get('name')
            or any(actual[0].find(tag) is not None for tag in ('skipped', 'failure', 'error'))):
        raise ValueError('実サイドバーの検証が一意に成功していない')


if __name__ == '__main__':
    try:
        verify(Path('build/test-results/test/TEST-com.mannschaft.app.template.SidebarModuleReachabilityIT.xml'))
    except (OSError, ET.ParseError, KeyError, ValueError) as exc:
        sys.exit(f'番人の実行結果を確認できません: {exc}')
