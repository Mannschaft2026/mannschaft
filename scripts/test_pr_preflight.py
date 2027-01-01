"""実際の git push とローカルの受け取り先で、事前検査の対象と失敗時の動作を確かめる。"""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


class PrePushTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="pr preflight ")
        self.addCleanup(tmp.cleanup)
        self.repo = Path(tmp.name)
        self.log = self.repo / "checks.log"
        self.env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        self.env.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1", CHECK_LOG=str(self.log))
        self.git("init", "-b", "main")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        self.git("init", "--bare", "remote.git")
        self.git("remote", "add", "origin", str(self.repo / "remote.git"))
        self.git("commit", "--allow-empty", "-m", "導入前")
        self.git("push", "origin", "main")
        self.env["EXPECTED_BASE"] = self.git("rev-parse", "main").stdout.strip()
        self.git("branch", "legacy")
        self.git("switch", "-c", "feature/test")
        hook = self.repo / ".git/hooks/pre-push"
        shutil.copyfile(Path(__file__).resolve().parents[1] / ".githooks/pre-push", hook)
        hook.chmod(0o755)
        (self.repo / "scripts").mkdir()
        (self.repo / "scripts/pr-preflight.sh").write_text(
            '[ "$1" = "$EXPECTED_BASE" ] || exit 2\n'
            'cat input >> "$CHECK_LOG"\ngrep -qx good input\n', encoding="utf-8")
        self.data = self.repo / "input"
        self.data.write_text("good\n", encoding="utf-8")
        self.git("add", "scripts", "input")
        self.git("commit", "-m", "正しい入力")

    def git(self, *args, check=True):
        result = subprocess.run(["git", *args], cwd=self.repo, env=self.env, text=True,
                                capture_output=True, timeout=20)
        if check:
            self.assertEqual(result.returncode, 0, result.stderr)
        return result

    def test_同じコミットを別名で送っても検査は一度で未コミット変更を含めない(self):
        self.data.write_text("bad\n", encoding="utf-8")
        self.git("add", "input")
        self.git("push", "origin", "feature/test", "HEAD:refs/heads/alias")
        self.assertEqual(self.log.read_text(), "good\n")
        self.assertEqual(self.data.read_text(), "bad\n")

    def test_別ブランチの失敗を見逃さず全体の送信を止める(self):
        self.git("switch", "-c", "feature/bad")
        self.data.write_text("bad\n", encoding="utf-8")
        self.git("commit", "-am", "不正な入力")
        self.git("switch", "feature/test")
        result = self.git("push", "origin", "feature/test", "feature/bad", check=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("bad", self.log.read_text().splitlines())
        self.assertEqual(self.git("ls-remote", "origin", "refs/heads/feature/*").stdout, "")

    def test_導入前の枝は警告し削除とタグは検査しない(self):
        self.git("tag", "v1")
        result = self.git("push", "origin", "legacy")
        self.assertIn("旧ブランチ", result.stderr)
        self.git("push", "origin", ":refs/heads/legacy", "refs/tags/v1")
        self.assertFalse(self.log.exists())


if __name__ == "__main__":
    unittest.main()
