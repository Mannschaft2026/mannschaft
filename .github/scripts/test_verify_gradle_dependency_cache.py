"""CMP-261223-1751: verify-gradle-dependency-cache.sh の振る舞いを、Gradle を偽装して検証する。

偽の gradlew は、呼ばれるたびにシナリオの次の結果（ok / missing / corrupt / 429 / 503 / 404）を返し、
呼ばれたときのモード（offline か否か）と modules-2 の有無を記録する。

実行: python3 -m unittest .github/scripts/test_verify_gradle_dependency_cache.py
"""

import os
import stat
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "verify-gradle-dependency-cache.sh"

# 実際の失敗ログ（run 51257955820 / job 158337431626）を縮めたもの。
OUTPUTS = {
    "missing": "> No cached version of org.jetbrains.kotlin:kotlin-stdlib:2.4.21 available for offline mode.",
    "corrupt": "> Could not find kotlin-stdlib-2.4.21.jar (org.jetbrains.kotlin:kotlin-stdlib:2.4.21).",
    "429": textwrap.dedent(
        """\
        > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-gradle-plugin-api/2.4.21/kotlin-gradle-plugin-api-2.4.21.pom'.
           > Received status code 429 from server: Too Many Requests"""
    ),
    "503": "   > Received status code 503 from server: Service Unavailable",
    "404": "   > Received status code 404 from server: Not Found",
    # PR 側の依存宣言の誤り（座標ごと見つからない）。壊れたキャッシュではない。
    "notfound": "   > Could not find com.example:no-such-lib:9.9.9.\n     Searched in the following locations:",
    # 状態コードを出さないネットワーク失敗。
    "timeout": "   > Could not GET 'https://repo.maven.apache.org/maven2/x.pom'.\n      > Read timed out",
    "reset": "   > Could not GET 'https://plugins.gradle.org/m2/x.pom'.\n      > Connection reset",
    # jar 欠落の印と 429 が同じログに混ざる。
    "corrupt429": "> Could not find kotlin-stdlib-2.4.21.jar (org.jetbrains.kotlin:kotlin-stdlib:2.4.21).\n   > Received status code 429 from server: Too Many Requests",
    # init script が見つけた jar の欠落。
    "missingfile": "依存ファイルが実在しません: /home/runner/.gradle/caches/modules-2/files-2.1/x/x.jar (configuration :compileClasspath)",
}

FAKE_GRADLEW = r"""#!/usr/bin/env bash
# 呼び出しを記録し、シナリオの次の結果を返す偽 gradlew。
n=$(( $(cat "$FAKE_DIR/count") + 1 ))
echo "$n" > "$FAKE_DIR/count"
result=$(sed -n "${n}p" "$FAKE_DIR/scenario")
mode=online
for a in "$@"; do [ "$a" = "--offline" ] && mode=offline; done
modules=absent
[ -d "$GRADLE_USER_HOME/caches/modules-2" ] && modules=present
target=root
for a in "$@"; do [ "$a" = "build-logic" ] && target=build-logic; done
echo "$mode $target $modules" >> "$FAKE_DIR/calls"
case "$result" in
  ok|"") exit 0 ;;
  *) cat "$FAKE_DIR/out-$result"; exit 1 ;;
esac
"""


class VerifyGradleDependencyCacheTest(unittest.TestCase):
    def run_script(self, scenario, extra_env=None):
        """scenario: gradlew 呼び出しごとの結果の列。戻り値: (終了コード, 呼び出し記録, 待機秒の列, 出力)。"""
        tmp = Path(tempfile.mkdtemp())
        fake_dir = tmp / "fake"
        fake_dir.mkdir()
        (fake_dir / "scenario").write_text("\n".join(scenario) + "\n")
        (fake_dir / "count").write_text("0")
        (fake_dir / "calls").write_text("")
        for name, text in OUTPUTS.items():
            (fake_dir / f"out-{name}").write_text(text + "\n")
        gradlew = fake_dir / "gradlew"
        gradlew.write_text(FAKE_GRADLEW)
        gradlew.chmod(gradlew.stat().st_mode | stat.S_IEXEC)
        sleep = fake_dir / "sleep"
        sleep.write_text(f'#!/usr/bin/env bash\necho "$1" >> "{fake_dir}/sleeps"\n')
        sleep.chmod(sleep.stat().st_mode | stat.S_IEXEC)
        gradle_home = tmp / "gradle-home"
        (gradle_home / "caches" / "modules-2" / "files-2.1").mkdir(parents=True)

        env = dict(
            os.environ,
            FAKE_DIR=str(fake_dir),
            GRADLE_USER_HOME=str(gradle_home),
            GRADLEW=str(gradlew),
            SLEEP_CMD=str(sleep),
            GRADLE_RESOLVE_MAX_ATTEMPTS="3",
            GRADLE_RESOLVE_BACKOFF_BASE_SECONDS="10",
        )
        env.update(extra_env or {})
        env.pop("GITHUB_WORKSPACE", None)
        proc = subprocess.run(
            ["bash", str(SCRIPT)], cwd=tmp, env=env, capture_output=True, text=True, timeout=60
        )
        calls = (fake_dir / "calls").read_text().split("\n")[:-1]
        sleeps_file = fake_dir / "sleeps"
        sleeps = [int(s) for s in sleeps_file.read_text().split()] if sleeps_file.exists() else []
        return proc.returncode, calls, sleeps, proc.stdout + proc.stderr

    def test_完全なキャッシュは_offline_だけで通る(self):
        rc, calls, sleeps, _ = self.run_script(["ok", "ok"])
        self.assertEqual(rc, 0)
        self.assertEqual(calls, ["offline root present", "offline build-logic present"])
        self.assertEqual(sleeps, [])

    def test_版の差分が無いだけならキャッシュを残して不足分だけ取得する(self):
        # Gradle 9.9.4 移行直後: kotlin 2.4.21 が無いだけ。modules-2 を捨てずに online で解決する。
        rc, calls, sleeps, _ = self.run_script(["missing", "ok", "ok"])
        self.assertEqual(rc, 0)
        self.assertEqual(
            calls, ["offline root present", "online root present", "online build-logic present"]
        )
        self.assertEqual(sleeps, [])

    def test_429_だけで落ちず_間隔を空けてやり直す(self):
        # 2026-12-23 の再現: offline で不足 → online で 429 → 2 回目のやり直しで成功。
        rc, calls, sleeps, out = self.run_script(["missing", "429", "429", "ok", "ok"])
        self.assertEqual(rc, 0, out)
        self.assertTrue(all(c.endswith("present") for c in calls), calls)  # modules-2 は捨てない
        self.assertEqual(len(sleeps), 2)
        # 指数の待ち（10・20 秒）に 0〜10 秒のゆらぎを足す。
        self.assertTrue(10 <= sleeps[0] <= 20, sleeps)
        self.assertTrue(20 <= sleeps[1] <= 30, sleeps)

    def test_build_logic_側の_5xx_もやり直す(self):
        rc, calls, sleeps, _ = self.run_script(["missing", "ok", "503", "ok", "ok"])
        self.assertEqual(rc, 0)
        self.assertEqual(len(sleeps), 1)
        self.assertEqual(calls[-2:], ["online root present", "online build-logic present"])

    def test_429_がやり直しても続けば失敗させ_キャッシュは捨てない(self):
        rc, calls, sleeps, out = self.run_script(["missing", "429", "429", "429"])
        self.assertEqual(rc, 1)
        self.assertEqual(len(sleeps), 2)  # 最大 3 回試行 → 待ちは 2 回
        self.assertEqual(len(calls), 4)
        self.assertTrue(all(c.endswith("present") for c in calls), calls)
        self.assertIn("429/5xx", out)

    def test_壊れたキャッシュは_modules_2_を捨てて取り直す(self):
        rc, calls, sleeps, _ = self.run_script(["corrupt", "corrupt", "ok", "ok"])
        self.assertEqual(rc, 0)
        self.assertEqual(
            calls,
            [
                "offline root present",
                "online root present",
                "online root absent",
                "online build-logic absent",
            ],
        )
        self.assertEqual(sleeps, [])

    def test_捨てた後の取り直しの_429_もやり直す(self):
        rc, calls, sleeps, _ = self.run_script(["corrupt", "corrupt", "429", "ok", "ok"])
        self.assertEqual(rc, 0)
        self.assertEqual(len(sleeps), 1)
        self.assertEqual(calls[-1], "online build-logic absent")

    def test_429_5xx_以外の_HTTP_失敗はやり直さず_キャッシュも捨てずに失敗させる(self):
        # CMP-261224-0936: 404 は依存宣言の誤りなど本物の障害。jar 欠落の印が無いので modules-2 を捨てない
        # （全 shard が約 1.2GB を取り直す形を作らない）。
        rc, calls, sleeps, out = self.run_script(["missing", "404"])
        self.assertEqual(rc, 1)
        self.assertEqual(sleeps, [])
        self.assertEqual(calls, ["offline root present", "online root present"])
        self.assertIn("Gradle 依存の解決に失敗", out)

    def test_依存宣言の誤りはキャッシュを捨てずに失敗させる(self):
        rc, calls, sleeps, out = self.run_script(["notfound", "notfound"])
        self.assertEqual(rc, 1)
        self.assertEqual(sleeps, [])
        self.assertTrue(all(c.endswith("present") for c in calls), calls)
        self.assertIn("Gradle 依存の解決に失敗", out)

    def test_状態コードの無いネットワーク失敗もやり直す(self):
        for kind in ("timeout", "reset"):
            with self.subTest(kind=kind):
                rc, calls, sleeps, _ = self.run_script(["missing", kind, "ok", "ok"])
                self.assertEqual(rc, 0)
                self.assertEqual(len(sleeps), 1)
                self.assertTrue(all(c.endswith("present") for c in calls), calls)

    def test_jar_欠落と_429_が混ざれば修復を優先する(self):
        # 429 の行が 1 行混ざっても、jar 欠落の印があれば modules-2 を捨てて取り直す（やり直しで時間を使わない）。
        rc, calls, sleeps, _ = self.run_script(["corrupt", "corrupt429", "ok", "ok"])
        self.assertEqual(rc, 0)
        self.assertEqual(sleeps, [])
        self.assertEqual(calls[-2:], ["online root absent", "online build-logic absent"])

    def test_init_script_の実在検査で見つけた欠落も修復する(self):
        rc, calls, _, _ = self.run_script(["missingfile", "missingfile", "ok", "ok"])
        self.assertEqual(rc, 0)
        self.assertEqual(calls[-1], "online build-logic absent")

    def test_捨てて取り直しても壊れていれば失敗させる(self):
        rc, calls, _, out = self.run_script(["corrupt", "corrupt", "corrupt"])
        self.assertEqual(rc, 1)
        self.assertEqual(calls[-1], "online root absent")
        self.assertIn("Gradle 依存の解決に失敗", out)

    def test_試行回数と待ち時間の設定が不正なら_Gradle_を呼ばずに失敗させる(self):
        for name, value in (
            ("GRADLE_RESOLVE_MAX_ATTEMPTS", "abc"),
            ("GRADLE_RESOLVE_MAX_ATTEMPTS", "0"),
            ("GRADLE_RESOLVE_BACKOFF_BASE_SECONDS", "-1"),
        ):
            with self.subTest(name=name, value=value):
                rc, calls, _, out = self.run_script(["missing", "429"], {name: value})
                self.assertEqual(rc, 1)
                self.assertEqual(calls, [])
                self.assertIn(name, out)


class BackendCacheWriterTest(unittest.TestCase):
    """detect の終了時保存を後続ジョブが利用でき、手動実行は書かない。"""

    WORKFLOW = Path(__file__).resolve().parent.parent / "workflows" / "backend-ci.yml"

    def test_detect_だけが_PR_と_merge_group_で書き込む(self):
        text = self.WORKFLOW.read_text()
        detect = text.split("\n  detect:\n", 1)[1].split("\n  arch-test:\n", 1)[0]
        setup = detect.split("uses: gradle/actions/setup-gradle@v4", 1)[1].split("\n      - name:", 1)[0]
        self.assertIn("cache-read-only: ${{ github.event_name != 'pull_request' && github.event_name != 'merge_group' }}", setup)
        self.assertIn("cache-cleanup: never", setup)
        self.assertLess(detect.index("uses: gradle/actions/setup-gradle@v4"), detect.index("verify-gradle-dependency-cache.sh\n"))
        self.assertLess(detect.index("verify-gradle-dependency-cache.sh\n"), detect.index("./gradlew -p build-logic test"))
        self.assertLess(detect.index("./gradlew -p build-logic test"), detect.index("./gradlew verifyShardCoverage --no-daemon --build-cache"))
        for job in ("arch-test", "non-jst-timezone", "shard", "sidebar-reachability"):
            with self.subTest(job=job):
                block = text.split(f"\n  {job}:\n", 1)[1].split("\n  # ---", 1)[0]
                self.assertIn("needs: detect", block)
                self.assertIn("cache-read-only: true", block)
                self.assertIn("cache-cleanup: never", block)

        shard = text.split("\n  shard:\n", 1)[1].split("\n  # ---", 1)[0]
        self.assertIn("run: bash ../.github/scripts/verify-gradle-dependency-cache.sh", shard)
        self.assertIn("run: ./gradlew compileJava compileTestJava --no-daemon --build-cache", shard)


class MainCacheWriterConcurrencyTest(unittest.TestCase):
    """CMP-261224-0936: main の Gradle キャッシュの唯一の書き手（ER drift-check の push）を取り消さない。"""

    WORKFLOW = Path(__file__).resolve().parent.parent / "workflows" / "er-diagram-drift-check.yml"

    def test_push_の実行は取り消さない(self):
        # main での workflow_dispatch も push と同じ group に入るので、取り消し側から除く。
        text = self.WORKFLOW.read_text()
        block = text.split("\nconcurrency:\n", 1)[1].split("\n\n", 1)[0]
        self.assertIn(
            "cancel-in-progress: ${{ github.event_name != 'push' && github.event_name != 'workflow_dispatch' }}",
            block,
        )

    def test_キャッシュを書くのは_push_のときだけ(self):
        text = self.WORKFLOW.read_text()
        self.assertIn("cache-read-only: ${{ github.event_name != 'push' }}", text)


if __name__ == "__main__":
    unittest.main()
