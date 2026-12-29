import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location('sample', SCRIPTS / 'container_memory_sample.py')


class ContainerMemoryTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.docker = Path(self.tmp.name) / 'docker'
        self.module = importlib.util.module_from_spec(SPEC)
        SPEC.loader.exec_module(self.module)

    def fake(self, body):
        self.docker.write_text('#!/bin/sh\n' + body + '\n')
        self.docker.chmod(0o755)

    def test_sum_zero_empty_and_failure(self):
        self.fake("printf '1MiB / 2GiB\\n512KiB / 1GiB\\n'")
        self.assertEqual(self.module.sample(str(self.docker)), ('success', 2, 1572864))
        self.fake("printf '0B / 1GiB\\n'")
        self.assertEqual(self.module.sample(str(self.docker)), ('success', 1, 0))
        self.fake('exit 0')
        self.assertEqual(self.module.sample(str(self.docker)), ('empty', 0, 0))
        self.fake('exit 2')
        self.assertEqual(self.module.sample(str(self.docker))[0], 'failed')
        self.fake("printf 'private secret\\n'")
        self.assertEqual(self.module.sample(str(self.docker))[0], 'invalid')

    def test_timeout_is_reaped(self):
        self.fake('exec sleep 30')
        self.assertEqual(self.module.sample(str(self.docker), timeout=0.1)[0], 'timeout')
        self.assertEqual(self.module.sample(str(self.docker) + '-missing')[0], 'missing')

    def test_runner_preserves_failure(self):
        self.fake("echo 'private secret' >&2; exit 2")
        env = dict(os.environ, PATH=self.tmp.name + os.pathsep + os.environ['PATH'], CI_SHARD_INDEX='5',
                   RUNNER_TEMP=self.tmp.name, CI_DIAGNOSTIC_DIR=self.tmp.name + '/diag')
        result = subprocess.run(['bash', str(SCRIPTS / 'run-ci-tests-with-observability.sh'), 'sh', '-c', 'sleep 1; exit 17'], env=env, timeout=10, capture_output=True, text=True)
        self.assertEqual(result.returncode, 17)
        output = (Path(self.tmp.name) / 'diag/worker-resources.log').read_text()
        self.assertIn('[ci-container-memory]', output)
        self.assertNotIn(str(self.docker), output)
        self.assertRegex(result.stdout, r'\[ci-container-memory\] timestamp=\S+ outcome=failed count=-1 bytes=-1')
        self.assertNotIn('private secret', result.stdout + result.stderr + output)
        self.assertNotIn('PID', result.stdout)

    def test_runner_reaps_monitor_child_on_exit(self):
        pidfile = Path(self.tmp.name) / 'pid'
        self.fake('echo $$ > "' + str(pidfile) + '"\nexec sleep 30')
        for shard in ('3', '5'):
            pidfile.unlink(missing_ok=True)
            env = dict(os.environ, PATH=self.tmp.name + os.pathsep + os.environ['PATH'], CI_SHARD_INDEX=shard,
                       RUNNER_TEMP=self.tmp.name, CI_DIAGNOSTIC_DIR=self.tmp.name + '/diag' + shard)
            result = subprocess.run(['bash', str(SCRIPTS / 'run-ci-tests-with-observability.sh'), 'sh', '-c', 'sleep 1; exit 19'], env=env, timeout=10)
            self.assertEqual(result.returncode, 19)
            pid = int(pidfile.read_text())
            with self.assertRaises(ProcessLookupError):
                os.kill(pid, 0)

    def test_output_limit(self):
        self.fake("head -c 70000 /dev/zero")
        self.assertEqual(self.module.sample(str(self.docker))[0], 'limit')

    def test_success_is_preserved_and_other_shards_do_not_sample(self):
        self.fake("printf '1MiB / 1GiB\\n'")
        for shard in ('3', '5', '2'):
            folder = Path(self.tmp.name) / ('success' + shard)
            env = dict(os.environ, PATH=self.tmp.name + os.pathsep + os.environ['PATH'], CI_SHARD_INDEX=shard,
                       RUNNER_TEMP=self.tmp.name, CI_DIAGNOSTIC_DIR=str(folder))
            command = "echo ' task=:test skipped=false skipMessage=null upToDate=false noSource=false failed=false' >> \"$CI_DIAGNOSTIC_DIR/task-state.log\"; sleep 1"
            result = subprocess.run(['bash', str(SCRIPTS / 'run-ci-tests-with-observability.sh'), 'sh', '-c', command], env=env, timeout=10, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0)
            if shard == '2':
                self.assertNotIn('[ci-container-memory]', result.stdout)
            else:
                self.assertRegex(result.stdout, r'outcome=success count=1 bytes=1048576')


if __name__ == '__main__':
    unittest.main()
