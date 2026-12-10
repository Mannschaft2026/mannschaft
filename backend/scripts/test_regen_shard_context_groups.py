"""regen-shard-context-groups.py の集計の回帰検証（CMP-261108-1103）。

実行: cd backend && python3 -m unittest scripts/test_regen_shard_context_groups.py
"""
import importlib.util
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

    def test_no_ctx_lines_is_rejected(self):
        with self.assertRaises(SystemExit):
            regen.parse_run(['nothing here'])

    def test_render_is_sorted_and_parsable(self):
        text = regen.render({'x.B': B, 'x.A': A}, {'x.A': 1.5}, {B: 2.0, A: 3.0}, 'runs=1', 0)
        body = [l for l in text.splitlines() if not l.startswith('#')]
        self.assertEqual(body, ['class.x.A=' + A, 'class.x.B=' + B, 'load.x.A=1.500', 'cost.' + A + '=3.000', 'cost.' + B + '=2.000'])
        self.assertIn('# runs=1', text)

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


class WeightsAndGroupsSameRunTest(unittest.TestCase):
    """重み表と対応表は同じ run から作られていること（重み − 読み込み秒 の正味が別 run 同士で狂わないため）。"""

    def test_runs_match(self):
        resources = SCRIPT.parent.parent / 'src/test/resources'
        groups = resources / 'shard-context-groups.properties'
        if not groups.exists():
            self.skipTest('対応表なし（従来のクラス単位の割り当て）')
        weight_runs = []
        for line in (resources / 'shard-weights.properties').read_text(encoding='utf-8').splitlines():
            if not line.startswith('#'):
                break
            if ' run=' in line or line.startswith('# run='):
                weight_runs.append(line.split('run=')[1].split()[0])
        group_header = next(l for l in groups.read_text(encoding='utf-8').splitlines() if l.startswith('# runs='))
        group_runs = group_header.split('runs=')[1].split()[0].split(',')
        self.assertEqual(sorted(weight_runs), sorted(group_runs),
                         '重み表を再生成したら対応表も同じ run から再生成すること: '
                         'cd backend && python3 scripts/regen-shard-context-groups.py')


if __name__ == '__main__':
    unittest.main()
