"""CI の変更判定ステップを実行し、限定番人の起動経路を検証する。"""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import importlib.util

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = ROOT / '.github/workflows/backend-ci.yml'


def change_script():
    text = WORKFLOW.read_text(encoding='utf-8')
    section = text.split('        id: changes\n', 1)[1].split('        run: |\n', 1)[1]
    lines = []
    for line in section.splitlines():
        if line.strip() and not line.startswith('          '):
            break
        lines.append(line[10:])
    return '\n'.join(lines)


class SidebarCiPathsTest(unittest.TestCase):
    def detect(self, changed, status=0):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            scripts = root / '.github/scripts'
            scripts.mkdir(parents=True)
            (scripts / 'detect-changed-files.sh').write_text(
                'printf "%s\\n" "$TEST_CHANGED"\nexit "$TEST_STATUS"\n')
            (scripts / 'migration-sensitive-paths.regex').write_text('^backend/\n')
            output = root / 'output'
            env = dict(os.environ, EVENT_NAME='pull_request', BASE_SHA='base', HEAD_SHA='head',
                       GITHUB_OUTPUT=str(output), TEST_CHANGED=changed, TEST_STATUS=str(status))
            subprocess.run(['bash', '-c', change_script()], cwd=root, env=env,
                           check=True, capture_output=True)
            return dict(line.split('=', 1) for line in output.read_text().splitlines())

    def test_relevant_frontend_paths_run_only_sidebar(self):
        for path in ('components/TeamSidebar.vue', 'components/OrganizationSidebar.vue',
                     'components/BaseSidebar.vue', 'constants/featureDisplay.ts', 'types/sidebar.ts',
                     'composables/useRoleAccess.ts', 'composables/useModuleApi.ts',
                     'composables/useOrganizationModuleApi.ts', 'composables/useScopeFeatureVisibility.ts',
                     'composables/useLoyaltyStaffAccess.ts', 'composables/useShiftPermission.ts',
                     'stores/featureFlags.ts'):
            with self.subTest(path=path):
                result = self.detect('frontend/app/' + path)
                self.assertEqual((result['backend_changed'], result['sidebar_changed']), ('false', 'true'))

    def test_unrelated_and_backend_changes(self):
        self.assertEqual(self.detect('docs/example.md')['sidebar_changed'], 'false')
        self.assertEqual(self.detect('frontend/app/composables/useUnrelated.ts')['sidebar_changed'], 'false')
        result = self.detect('backend/src/main/resources/db/migration/V1.sql')
        self.assertEqual((result['backend_changed'], result['sidebar_changed']), ('true', 'false'))

    def test_guard_and_workflow_changes_run_both(self):
        for path in ('backend/src/test/java/com/mannschaft/app/template/SidebarModuleReachabilityIT.java',
                     '.github/workflows/backend-ci.yml'):
            with self.subTest(path=path):
                result = self.detect(path)
                self.assertEqual((result['backend_changed'], result['sidebar_changed']), ('true', 'true'))

    def test_unknown_diff_runs_both(self):
        for status in (2, 3, 10):
            with self.subTest(status=status):
                result = self.detect('', status)
                self.assertEqual((result['backend_changed'], result['sidebar_changed']), ('true', 'true'))


class SidebarResultTest(unittest.TestCase):
    def test_xml_requires_executed_success(self):
        spec = importlib.util.spec_from_file_location('verify_sidebar', ROOT / 'backend/scripts/verify_sidebar_reachability.py')
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'result.xml'
            name = 'com.mannschaft.app.template.SidebarModuleReachabilityIT'
            def write(tests, skipped, failures, cases):
                path.write_text(f'<testsuite name="{name}" tests="{tests}" skipped="{skipped}" failures="{failures}" errors="0">{cases}</testsuite>')
            with self.assertRaises(OSError):
                module.verify(path)
            for tests, skipped, failures, cases in [(0, 0, 0, ''), (1, 1, 0, '<testcase/>'), (1, 0, 1, '<testcase/>'), (1, 0, 0, '')]:
                write(tests, skipped, failures, cases)
                with self.assertRaises(ValueError):
                    module.verify(path)
            actual = f'<testcase name="actualSidebars()" classname="{name}"/>'
            for cases in ('<testcase name="mutationsAndControls()"/>',
                          '<testcase name="actualSidebars()" classname="wrong"/>',
                          f'<testcase name="actualSidebars()" classname="{name}"><skipped/></testcase>'):
                write(1, 0, 0, cases)
                with self.assertRaises(ValueError):
                    module.verify(path)
            write(2, 0, 0, actual + actual)
            with self.assertRaises(ValueError):
                module.verify(path)
            write(1, 0, 0, actual)
            module.verify(path)


if __name__ == '__main__':
    unittest.main()
