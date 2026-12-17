"""regen-shard-context-groups.py の集計の回帰検証（CMP-261108-1103）。

実行: cd backend && python3 -m unittest scripts/test_regen_shard_context_groups.py
"""
import importlib.util
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / 'regen-shard-context-groups.py'
spec = importlib.util.spec_from_file_location('regen_ctx', SCRIPT)
regen = importlib.util.module_from_spec(spec)
spec.loader.exec_module(regen)

A = 'aaaaaaaaaaaa'
B = 'bbbbbbbbbbbb'


def ctx(cls, key, event, ms, jvm=1):
    return f'2026-12-08T06:11:48.1Z 2026-12-08T06:11:48.0Z [ci-ctx] jvm={jvm} seq=1 class={cls} key={key} event={event} loadMs={ms} cacheSize=1'


class ParseAndBuildTest(unittest.TestCase):
    def test_load_reload_hit_error_and_nested(self):
        shard0 = '\n'.join([
            ctx('x.A1', A, 'load', 60000),
            ctx('x.A2', A, 'hit', 0),
            ctx('x.A1$Inner', A, 'reload', 30000, jvm=2),  # ネストはトップレベルへ寄せる
            ctx('x.Err', A, 'error', 0),                     # error は数えない
            'unrelated line',
        ])
        shard1 = '\n'.join([ctx('x.B1', B, 'load', 40000), ctx('x.Multi', A, 'hit', 0), ctx('x.Multi', B, 'hit', 0)])
        class_key, load, cost = regen.build([regen.parse_run([shard0, shard1])])

        self.assertEqual(class_key, {'x.A1': A, 'x.A2': A, 'x.B1': B})  # 複数キーの x.Multi は載せない
        self.assertEqual(load, {'x.A1': 90.0, 'x.B1': 40.0})
        self.assertEqual(cost, {A: 45.0, B: 40.0})  # 中央値（60 と 30）

    def test_multi_run_averages_load_over_observed_runs(self):
        run1 = regen.parse_run([ctx('x.A1', A, 'load', 60000), ctx('x.A2', A, 'hit', 0)])
        run2 = regen.parse_run([ctx('x.A1', A, 'hit', 0), ctx('x.A2', A, 'load', 20000)])
        run3 = regen.parse_run([ctx('x.A2', A, 'load', 40000)])  # x.A1 は観測されない
        _, load, cost = regen.build([run1, run2, run3])
        self.assertEqual(load['x.A1'], 30.0)   # (60 + 0) / 2（観測された 2 run だけで平均）
        self.assertEqual(load['x.A2'], 20.0)   # (0 + 20 + 40) / 3
        self.assertEqual(cost[A], 40.0)

    def test_multi_key_class_load_is_not_listed(self):
        # 複数キーのクラスは cost が足し戻されないので、load を載せると予測が過小になる（Codex 検分の指摘②）
        run = regen.parse_run([ctx('x.Multi', A, 'load', 50000), ctx('x.Multi$Inner', B, 'load', 20000),
                               ctx('x.A1', A, 'hit', 0)])
        class_key, load, _ = regen.build([run])
        self.assertNotIn('x.Multi', class_key)
        self.assertNotIn('x.Multi', load)
        self.assertEqual(class_key, {'x.A1': A})

    def test_no_ctx_lines_is_rejected(self):
        with self.assertRaises(SystemExit):
            regen.parse_run(['nothing here'])

    def test_render_is_sorted_and_parsable(self):
        text = regen.render({'x.B': B, 'x.A': A}, {'x.A': 1.5}, {B: 2.0, A: 3.0}, 'runs=1', 0)
        body = [l for l in text.splitlines() if not l.startswith('#')]
        self.assertEqual(body, ['class.x.A=' + A, 'class.x.B=' + B, 'load.x.A=1.500', 'cost.' + A + '=3.000', 'cost.' + B + '=2.000'])
        self.assertIn('# runs=1', text)

    def test_cli_rejects_duplicate_runs(self):
        result = subprocess.run([sys.executable, '-I', str(SCRIPT), '--runs', '99,99'], capture_output=True,
                                env={**os.environ, 'GITHUB_REPOSITORY': 'o/r', 'PATH': '/nonexistent'})
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('重複', result.stderr.decode())

    def test_cli_logs_dir_writes_atomically(self):
        with tempfile.TemporaryDirectory() as tmp:
            logs = Path(tmp, 'logs')
            logs.mkdir()
            (logs / 's0.log').write_text(ctx('x.A1', A, 'load', 1000) + '\n', encoding='utf-8')
            out = Path(tmp, 'out.properties')
            subprocess.run([sys.executable, '-I', str(SCRIPT), '--logs-dir', str(logs), '--out', str(out)],
                           check=True, capture_output=True)
            self.assertIn('class.x.A1=' + A, out.read_text(encoding='utf-8'))
            # 失敗時（ログに [ci-ctx] が無い）は既存の出力を変えない
            (logs / 's0.log').write_text('no ctx\n', encoding='utf-8')
            before = out.read_text(encoding='utf-8')
            result = subprocess.run([sys.executable, '-I', str(SCRIPT), '--logs-dir', str(logs), '--out', str(out)],
                                    capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(before, out.read_text(encoding='utf-8'))


HEAD = '4140efe06961e95feefb8747bc8b1e5d4672e5a3'


class FetchAttemptTest(unittest.TestCase):
    """対応表のログは重み表と同じ attempt のジョブから取る（Codex 検分の指摘③）。"""

    def setUp(self):
        self.calls = []
        self._gh_json, self._run = regen.gh_json, regen.subprocess.run

    def tearDown(self):
        regen.gh_json, regen.subprocess.run = self._gh_json, self._run

    def stub(self, jobs):
        def gh_json(path):
            self.calls.append(path)
            return jobs
        regen.gh_json = gh_json
        regen.subprocess.run = lambda *a, **k: type('R', (), {'stdout': ctx('x.A1', A, 'load', 1000)})()

    def test_reads_jobs_of_the_given_attempt(self):
        self.stub([self.job(0, total=1)])
        logs = regen.fetch_run_logs('o/r', '99', HEAD, 2)
        self.assertEqual(self.calls, ['repos/o/r/actions/runs/99/attempts/2/jobs?per_page=100'])
        self.assertEqual(len(logs), 1)

    def test_rejects_job_of_another_attempt_or_head(self):
        for job in ({'run_attempt': 1, 'head_sha': HEAD}, {'run_attempt': 2, 'head_sha': '0' * 40}):
            self.stub([{**self.job(0, total=1), **job}])
            with self.assertRaises(SystemExit):
                regen.fetch_run_logs('o/r', '99', HEAD, 2)

    @staticmethod
    def job(index, total=8, attempt=2, head=HEAD):
        return {'name': f'Full test (shard {index})', 'conclusion': 'success', 'id': index, 'run_attempt': attempt,
                'head_sha': head, 'steps': [{'name': f'Run tests (shard {index} / {total})'}]}

    def test_rejects_partial_rerun_attempt(self):
        # 部分再実行の attempt は再実行したジョブだけを返す。step の「/ 8」と数が合わなければ拒否（Codex 再検分）
        self.stub([self.job(0)])
        with self.assertRaises(SystemExit):
            regen.fetch_run_logs('o/r', '99', HEAD, 2)

    def test_accepts_complete_attempt(self):
        self.stub([self.job(i, total=2) for i in range(2)])
        self.assertEqual(len(regen.fetch_run_logs('o/r', '99', HEAD, 2)), 2)

    def test_rejects_malformed_provenance_line(self):
        good = f'# run=1 head={HEAD} attempt=1 conclusion=success'
        for bad in (f'# run=2 head={HEAD}', f'# run=2 head={HEAD} attempt=1.5', f'# run=2 head={HEAD} attempt=1-2',
                    f'# run=2 head={HEAD} attempt=0', f'# run=2 head={HEAD[:39]} attempt=1'):
            with self.subTest(bad=bad), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp, 'w.properties')
                path.write_text(f'{good}\n{bad}\nx=1\n', encoding='utf-8')
                with self.assertRaises(SystemExit):
                    regen.provenance_from_header(path)

    def test_header_provenance_round_trip(self):
        text = regen.render({'x.A': A}, {}, {A: 1.0}, 'runs=99', 0, [('99', HEAD, 2)])
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp, 'g.properties')
            path.write_text(text, encoding='utf-8')
            self.assertEqual(regen.provenance_from_header(path), [('99', HEAD, 2)])


WEIGHTS_SH = SCRIPT.parent / 'regen-shard-weights.sh'
# regen-shard-weights.sh の python3 を差し替える。重み表の段（stdin の here-doc）は第 5 引数の一時ファイルへ NEWW を書き、
# 対応表の段（--weights W --out O）は W が新しい重み表であることを確かめて O へ NEWG を書く。
STUB_PYTHON = """#!/bin/bash
if [ "$1" = "-" ]; then cat >/dev/null; echo NEWW > "$5"; exit 0; fi
[ "$GROUPS_FAIL" = 1 ] && exit 1
grep -q NEWW "$3" || exit 2
echo NEWG > "$5"
"""
# 重み表への mv だけを失敗させる mv
STUB_MV = """#!/bin/bash
for last; do :; done
case "$last" in *shard-weights.properties)
  [ "$WEIGHTS_MV_FAIL" = 1 ] && exit 1
  # 置換の途中（対応表は置いた・重み表はまだ）で親シェルを SIGTERM で止める
  [ "$WEIGHTS_MV_SIGTERM" = 1 ] && { kill -TERM "$PPID"; sleep 1; exit 1; }
  # 重み表の置換が済んだ直後（SWAP_STATE=done の前）に親シェルを SIGTERM で止める
  [ "$AFTER_WEIGHTS_MV_SIGTERM" = 1 ] && { /bin/mv "$@"; kill -TERM "$PPID"; sleep 1; exit 0; };;
esac
exec /bin/mv "$@"
"""


class RegenWeightsShellTest(unittest.TestCase):
    """両表は両方の生成が成功してから置換し、途中で失敗したら既存の両表を保つ（Codex 検分の指摘①と再検分）。"""

    def run_script(self, **env):
        tmp = Path(self.enterContext(tempfile.TemporaryDirectory()))
        scripts = tmp / 'backend/scripts'
        res = tmp / 'backend/src/test/resources'
        scripts.mkdir(parents=True)
        res.mkdir(parents=True)
        shutil.copy(WEIGHTS_SH, scripts)
        (scripts / 'regen-shard-context-groups.py').touch()
        (res / 'shard-weights.properties').write_text('OLDW\n')
        (res / 'shard-context-groups.properties').write_text('OLDG\n')
        stub = tmp / 'bin'
        stub.mkdir()
        for name, body in (('python3', STUB_PYTHON), ('mv', STUB_MV)):
            (stub / name).write_text(body)
            (stub / name).chmod(0o755)
        result = subprocess.run(['bash', str(scripts / 'regen-shard-weights.sh'), '1'], capture_output=True,
                                env={**os.environ, 'PATH': f'{stub}:{os.environ["PATH"]}', 'GITHUB_REPOSITORY': 'o/r', **env})
        tables = ((res / 'shard-weights.properties').read_text().strip(),
                  (res / 'shard-context-groups.properties').read_text().strip())
        leftovers = sorted(p.name for p in res.iterdir() if p.name.endswith(('.tmp', '.bak')))
        return result.returncode, tables, leftovers

    def test_success_replaces_both(self):
        self.assertEqual(self.run_script(), (0, ('NEWW', 'NEWG'), []))

    def test_groups_failure_keeps_both(self):
        code, tables, leftovers = self.run_script(GROUPS_FAIL='1')
        self.assertNotEqual(code, 0)
        self.assertEqual((tables, leftovers), (('OLDW', 'OLDG'), []))

    def test_weights_replace_failure_restores_groups(self):
        code, tables, leftovers = self.run_script(WEIGHTS_MV_FAIL='1')
        self.assertNotEqual(code, 0)
        self.assertEqual((tables, leftovers), (('OLDW', 'OLDG'), []))


    def test_sigterm_during_swap_restores_groups(self):
        code, tables, leftovers = self.run_script(WEIGHTS_MV_SIGTERM='1')
        self.assertNotEqual(code, 0)
        self.assertEqual((tables, leftovers), (('OLDW', 'OLDG'), []))

    def test_sigterm_right_after_weights_swap_keeps_new_pair(self):
        code, tables, leftovers = self.run_script(AFTER_WEIGHTS_MV_SIGTERM='1')
        self.assertNotEqual(code, 0)
        self.assertEqual((tables, leftovers), (('NEWW', 'NEWG'), []))

class WeightsAndGroupsSameRunTest(unittest.TestCase):
    """重み表と対応表は同じ run から作られていること（重み − 読み込み秒 の正味が別 run 同士で狂わないため）。"""

    def test_runs_match(self):
        resources = SCRIPT.parent.parent / 'src/test/resources'
        groups = resources / 'shard-context-groups.properties'
        if not groups.exists():
            self.skipTest('対応表なし（従来のクラス単位の割り当て）')
        weight_runs = regen.provenance_from_header(resources / 'shard-weights.properties')
        group_runs = regen.provenance_from_header(groups)
        self.assertTrue(weight_runs, '重み表のヘッダーに run=/head=/attempt= の行が無い')
        # run だけでなく head・attempt まで一致させる（同じ run の再実行で別 attempt の値が混ざるのを防ぐ）
        self.assertEqual(sorted(weight_runs), sorted(group_runs),
                         '重み表と対応表は同じ run・head・attempt から作ること（backend/scripts/regen-shard-weights.sh で両方を作り直す）: '
                         'cd backend && python3 scripts/regen-shard-context-groups.py')

if __name__ == '__main__':
    unittest.main()
