"""CI 収集側（run-ci-tests-with-observability.sh）の MFA 行抽出正規表現と、出力側 IT の形式の整合を検証する（CMP-261123-1434）。

収集側は Groovy の完全一致（==~）で行を拾うため、出力側の形式が 1 項目でもずれると
mfa-intervals.log / mfa-resources.log へ黙って何も収集されなくなる。両者を実ファイルから読み、
新形式の行が一致し、旧形式（limitMillis 付き）の行が一致しないことを確かめる。

あわせて、--finalize が出す未終了クラスの要約（CMP-261014-1428）を、実際にスクリプトを起動して確かめる。
"""
import builtins
import importlib.util
import io
import json
import os
import re
import shutil
import subprocess
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

SCRIPTS = Path(__file__).resolve().parent
COLLECTOR = SCRIPTS / "run-ci-tests-with-observability.sh"
EMITTER = SCRIPTS.parent / "src/test/java/com/mannschaft/app/auth/mfa/MfaBackupCodeLatencyIT.java"


def collector_pattern(tag):
    """収集側の Groovy スラッシュ正規表現 /\[tag\] .../ を 1 つだけ取り出す。"""
    script = COLLECTOR.read_text(encoding="utf-8")
    found = re.findall(r"it ==~ /(\\\[" + re.escape(tag) + r"\\\][^/]*)/", script)
    if len(found) != 1:
        raise AssertionError(f"{tag} の収集正規表現が 1 つではない: {found}")
    return re.compile(found[0])


def emitted_lines(tag):
    """出力側の "[tag] ...".formatted 書式を実値で埋めた行を返す。"""
    source = EMITTER.read_text(encoding="utf-8")
    formats = re.findall(r'"(\[' + re.escape(tag) + r'\] [^"]*)"\.formatted', source)
    if not formats:
        raise AssertionError(f"{tag} の出力書式が見つからない")
    lines = []
    for fmt in formats:
        for path_kind in ("all-mismatch", "last-match"):
            line = fmt.replace("pathKind=%s", "pathKind=" + path_kind, 1)
            line = line.replace("%s", path_kind).replace("%d", "1234")
            lines.append(line)
    return lines


class MfaObservabilityPatternTest(unittest.TestCase):
    def test_latency_new_format_is_collected(self):
        pattern = collector_pattern("mfa-latency")
        sample = "[mfa-latency] pathKind=all-mismatch startEpochMillis=1790000000000 endEpochMillis=1790000003021 elapsedMillis=3021 pid=4242"
        self.assertIsNotNone(pattern.fullmatch(sample))
        self.assertIsNotNone(pattern.fullmatch(sample.replace("all-mismatch", "last-match")))

    def test_latency_old_format_with_limit_is_not_collected(self):
        # 判定は照合回数へ移り、壁時計の上限値は出力しない。旧形式が混ざれば出力側の退行として気付けるよう拒否する。
        pattern = collector_pattern("mfa-latency")
        old = "[mfa-latency] pathKind=last-match startEpochMillis=1790000000000 endEpochMillis=1790000003491 elapsedMillis=3491 limitMillis=3000 pid=4242"
        self.assertIsNone(pattern.fullmatch(old))

    def test_latency_rejects_unknown_path_kind_and_trailing_text(self):
        pattern = collector_pattern("mfa-latency")
        base = "[mfa-latency] pathKind=all-mismatch startEpochMillis=1 endEpochMillis=2 elapsedMillis=1 pid=3"
        self.assertIsNone(pattern.fullmatch(base.replace("all-mismatch", "other")))
        self.assertIsNone(pattern.fullmatch(base + " extra=1"))

    def test_emitter_latency_lines_match_collector(self):
        pattern = collector_pattern("mfa-latency")
        lines = emitted_lines("mfa-latency")
        self.assertEqual(len(lines), 4, "全不一致・最後一致の 2 書式 × pathKind 2 種")
        for line in lines:
            self.assertIsNotNone(pattern.fullmatch(line), line)

    def test_emitter_resources_lines_match_collector(self):
        pattern = collector_pattern("mfa-resources")
        for line in emitted_lines("mfa-resources"):
            self.assertIsNotNone(pattern.fullmatch(line), line)
        self.assertIsNotNone(pattern.fullmatch(
            "[mfa-resources] pathKind=last-match startEpochMillis=1 endEpochMillis=2 pid=3 threadCpuNanos=-1 gcCount=-1 gcTimeMillis=-1"))


# ---------------------------------------------------------------------------
# CMP-261014-1428: --finalize の未終了クラス要約
# ---------------------------------------------------------------------------

WARNING_PREFIX = "::warning title=ci-open-classes::"
SUMMARY_PREFIX = "[ci-open-classes] "
ERROR_LINE = "[ci-open-classes] error=1"
RESULT_KEYS = {
    "testStepExitCode", "commandExitCode", "shellExitCode", "completed", "cacheHit",
    "testStepOutcome", "startedAtEpoch", "finishedAtEpoch", "finalizedAtEpoch",
    "jobLimitMinutes", "testStepLimitMinutes", "artifactRecoveryGuaranteed",
}


def load_script_module(name, filename):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / filename)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


# 入力は init script の emit の書式（Instant の時刻 + 空白 + 本文。run-ci-tests-with-observability.sh の Groovy 部）。
def stamp(second):
    return f"2026-12-30T01:{second // 60:02d}:{second % 60:02d}.123456Z"


def start(second, name, task=":test"):
    return f"{stamp(second)} [ci-class-start] task={task} class={name}"


def end(second, name, task=":test", result="SUCCESS"):
    return f"{stamp(second)} [ci-class-end] task={task} class={name} elapsedMs=12 result={result}"


def log_text(*lines):
    return "".join(line + "\n" for line in lines)


class FinalizeHarness(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.folder = self.root / "ci-diagnostics"
        self.folder.mkdir()

    def finalize(self, log=None, outcome="failure", collector=COLLECTOR):
        if log is not None:
            data = log if isinstance(log, bytes) else log.encode("utf-8")
            (self.folder / "class-progress.log").write_bytes(data)
        env = {**os.environ, "CI_DIAGNOSTIC_DIR": str(self.folder)}
        env.pop("CI_SHARD_INDEX", None)
        process = subprocess.run(["bash", str(collector), "--finalize", outcome], cwd=self.root,
                                 env=env, capture_output=True, timeout=60)
        self.stderr = process.stderr.decode("utf-8", "replace")
        self.returncode = process.returncode
        return process.stdout.decode("utf-8")

    def warning_body(self, output):
        bodies = [line[len(WARNING_PREFIX):] for line in output.split("\n") if line.startswith(WARNING_PREFIX)]
        self.assertEqual(len(bodies), 1, output)
        return bodies[0]

    def assert_no_warning(self, output):
        self.assertNotIn("::warning", output)

    def counts(self, output):
        lines = [line for line in output.split("\n") if line.startswith(SUMMARY_PREFIX)]
        self.assertEqual(len(lines), 1, output)
        found = re.fullmatch(
            r"\[ci-open-classes\] observed=(\d+) open=(\d+) hidden=(\d+) inconsistent=(\d+)", lines[0])
        self.assertIsNotNone(found, lines[0])
        return dict(zip(("observed", "open", "hidden", "inconsistent"), map(int, found.groups())))

    def assert_counts(self, output, **expected):
        actual = self.counts(output)
        self.assertEqual({key: actual[key] for key in expected}, expected, output)

    def listed(self, output):
        """warning の本文に出た (task, class) を出現順に返す。"""
        return re.findall(r"(:[A-Za-z]+) ([A-Za-z0-9_.$:-]+)", self.warning_body(output))


class OpenClassSummaryTest(FinalizeHarness):
    """軍議案の表 3-A。1 行 = 1 試験。"""

    def test_missing_log(self):
        output = self.finalize()
        self.assert_no_warning(output)
        self.assert_counts(output, observed=0, open=0, hidden=0, inconsistent=0)
        self.assertEqual(self.returncode, 0)

    def test_empty_log(self):
        output = self.finalize("")
        self.assert_no_warning(output)
        self.assert_counts(output, observed=0, open=0, hidden=0, inconsistent=0)
        self.assertEqual(self.returncode, 0)

    def test_only_unfinished_class_is_listed(self):
        output = self.finalize(log_text(start(1, "x.A"), start(2, "x.B"), end(3, "x.A")))
        self.assertEqual(self.listed(output), [(":test", "x.B")])
        self.assertTrue(self.warning_body(output).startswith("open=1"))
        self.assert_counts(output, observed=2, open=1, hidden=0, inconsistent=0)

    def test_same_class_name_in_different_tasks(self):
        output = self.finalize(log_text(
            start(1, "x.A", ":test"), start(2, "x.A", ":archTest"), end(3, "x.A", ":test")))
        self.assertEqual(self.listed(output), [(":archTest", "x.A")])

    def test_nested_end_does_not_close_outer(self):
        output = self.finalize(log_text(start(1, "x.Foo"), start(2, "x.Foo$Bar"), end(3, "x.Foo$Bar")))
        self.assertEqual(self.listed(output), [(":test", "x.Foo")])

    def test_duplicate_start_keeps_first_and_one_end_closes(self):
        output = self.finalize(log_text(start(1, "x.A"), start(2, "x.A"), end(3, "x.A")))
        self.assert_no_warning(output)
        self.assert_counts(output, observed=2, open=0, inconsistent=1)

    def test_duplicate_start_keeps_first_start_time_for_order(self):
        output = self.finalize(log_text(start(1, "x.A"), start(2, "x.B"), start(3, "x.A")))
        self.assertEqual(self.listed(output), [(":test", "x.A"), (":test", "x.B")])
        self.assert_counts(output, open=2, inconsistent=1)

    def test_restart_after_end_is_open(self):
        output = self.finalize(log_text(start(1, "x.A"), end(2, "x.A"), start(3, "x.A")))
        self.assertEqual(self.listed(output), [(":test", "x.A")])
        self.assert_counts(output, observed=2, open=1, inconsistent=0)

    def test_broken_end_line_does_not_close(self):
        for broken in (
            f"{stamp(2)} [ci-class-end] task=:test class=x.A",
            f"{stamp(2)} [ci-class-end] task=:test class=x.A elapsedMs=12 result=SUCC",
            "[ci-class-end] task=:test class=x.A elapsedMs=12 result=SUCCESS",
        ):
            with self.subTest(broken=broken):
                output = self.finalize(log_text(start(1, "x.A"), broken))
                self.assertEqual(self.listed(output), [(":test", "x.A")])
                self.assert_counts(output, open=1, inconsistent=1)

    def test_end_line_cut_before_newline_does_not_close(self):
        output = self.finalize(log_text(start(1, "x.A")) + f"{stamp(2)} [ci-class-end] task=:test cla")
        self.assertEqual(self.listed(output), [(":test", "x.A")])
        self.assert_counts(output, open=1, inconsistent=1)

    def test_complete_end_line_without_newline_does_not_close(self):
        # 行の形は完全で、足りないのは改行だけ。
        output = self.finalize(log_text(start(1, "x.A")) + end(2, "x.A"))
        self.assertEqual(self.listed(output), [(":test", "x.A")])
        self.assert_counts(output, open=1, inconsistent=1)

    INVALID_STAMPS = (
        "2026-12-30T01:99:99.123456Z",
        "2026-12-30T24:00:00Z",
        "2026-12-30T01:00:60Z",
        "2026-13-01T01:00:00Z",
        "2026-02-30T01:00:00Z",
    )

    def test_end_line_with_invalid_datetime_does_not_close(self):
        for invalid in self.INVALID_STAMPS:
            with self.subTest(stamp=invalid):
                broken = f"{invalid} [ci-class-end] task=:test class=x.A elapsedMs=12 result=SUCCESS"
                output = self.finalize(log_text(start(1, "x.A"), broken))
                self.assertEqual(self.listed(output), [(":test", "x.A")])
                self.assert_counts(output, observed=1, open=1, inconsistent=1)

    def test_end_line_with_fullwidth_digits_in_datetime_does_not_close(self):
        broken = "2026-12-30T01:00:02.１２３Z [ci-class-end] task=:test class=x.A elapsedMs=12 result=SUCCESS"
        output = self.finalize(log_text(start(1, "x.A"), broken))
        self.assertEqual(self.listed(output), [(":test", "x.A")])
        self.assert_counts(output, open=1, inconsistent=1)

    def test_start_line_with_invalid_datetime_is_not_counted(self):
        output = self.finalize(log_text(f"{self.INVALID_STAMPS[0]} [ci-class-start] task=:test class=x.A"))
        self.assert_no_warning(output)
        self.assert_counts(output, observed=0, open=0, inconsistent=1)

    def test_orphan_end_is_ignored(self):
        output = self.finalize(log_text(end(1, "x.A")))
        self.assert_no_warning(output)
        self.assert_counts(output, observed=0, open=0, inconsistent=1)

    def test_disallowed_name_closed_normally(self):
        output = self.finalize(log_text(start(1, "x.A%0Ab"), end(2, "x.A%0Ab")))
        self.assert_no_warning(output)
        self.assert_counts(output, observed=1, open=0, hidden=0, inconsistent=0)

    def test_disallowed_name_still_open_is_counted_but_not_shown(self):
        output = self.finalize(log_text(start(1, "x.A%0A::error::b")))
        self.assertIn("open=1", self.warning_body(output))
        self.assertIn("他 1 件", self.warning_body(output))
        self.assert_counts(output, open=1, hidden=1)
        for forbidden in ("x.A", "%", "::error"):
            self.assertNotIn(forbidden, output)

    def test_disallowed_task_closed_normally(self):
        output = self.finalize(log_text(start(1, "x.A", ":te%0Ast"), end(2, "x.A", ":te%0Ast")))
        self.assert_no_warning(output)
        self.assert_counts(output, observed=1, open=0, hidden=0, inconsistent=0)

    def test_disallowed_task_still_open_is_counted_but_not_shown(self):
        output = self.finalize(log_text(start(1, "x.A", ":te%0A::error::st"), start(2, "x.B")))
        self.assertEqual(self.listed(output), [(":test", "x.B")])
        self.assertIn("他 1 件", self.warning_body(output))
        self.assert_counts(output, open=2, hidden=1)
        for forbidden in ("x.A", "%", "::error"):
            self.assertNotIn(forbidden, output)

    def test_raw_input_and_exception_text_are_never_printed(self):
        raw = (log_text(start(1, "x.Ok"), "::error::injected %25 secret-token", start(2, "x.非ASCII")).encode()
               + f"{stamp(3)} [ci-class-start] task=:test class=x.".encode() + b"\xff\xfe\n"
               + log_text(start(4, "x.Cr") + "\r").encode())
        output = self.finalize(raw)
        self.assertEqual(self.listed(output), [(":test", "x.Ok")])
        self.assert_counts(output, open=3, hidden=2, inconsistent=2)
        for forbidden in ("injected", "secret-token", "%", "\r", "非ASCII", "\ufffd", "x.Cr"):
            self.assertNotIn(forbidden, output)

    def test_mixed_broken_line_and_open_class(self):
        output = self.finalize(log_text("garbage", start(1, "x.A")))
        self.assertEqual(self.listed(output), [(":test", "x.A")])
        self.assert_counts(output, open=1, inconsistent=1)

    def test_oldest_start_first(self):
        output = self.finalize(log_text(start(5, "x.A"), start(1, "x.C"), start(3, "x.B")))
        self.assertEqual([name for _, name in self.listed(output)], ["x.C", "x.B", "x.A"])

    def check_count_limit(self, total, shown):
        output = self.finalize(log_text(*[start(i, f"x.C{i:02d}") for i in range(total)]))
        self.assertEqual([name for _, name in self.listed(output)], [f"x.C{i:02d}" for i in range(shown)])
        body = self.warning_body(output)
        self.assertIn(f"open={total}", body)
        if total == shown:
            self.assertNotIn("他", body)
        else:
            self.assertIn(f"他 {total - shown} 件", body)

    def test_nineteen_open_classes(self):
        self.check_count_limit(19, 19)

    def test_twenty_open_classes(self):
        self.check_count_limit(20, 20)

    def test_twenty_one_open_classes(self):
        self.check_count_limit(21, 20)

    def body_of_length(self, target):
        """本文が、全件を出すと target 文字になる 20 件を作る（区切りの書式は実出力から測る）。"""
        names = [f"x.C{i:02d}" + "a" * 150 for i in range(20)]
        base = self.warning_body(self.finalize(log_text(*[start(i, n) for i, n in enumerate(names)])))
        padding = target - len(base)
        for i in range(20):
            names[i] += "b" * (padding // 20 + (1 if i < padding % 20 else 0))
        output = self.finalize(log_text(*[start(i, n) for i, n in enumerate(names)]))
        return names, output

    def test_body_4095_characters(self):
        names, output = self.body_of_length(4095)
        self.assertEqual(len(self.warning_body(output)), 4095)
        self.assertEqual([n for _, n in self.listed(output)], names)

    def test_body_4096_characters(self):
        names, output = self.body_of_length(4096)
        self.assertEqual(len(self.warning_body(output)), 4096)
        self.assertEqual([n for _, n in self.listed(output)], names)

    def test_body_4097_characters(self):
        names, output = self.body_of_length(4097)
        body = self.warning_body(output)
        self.assertLessEqual(len(body), 4096)
        self.assertEqual([n for _, n in self.listed(output)], names[:19])
        self.assertIn("他 1 件", body)

    def test_body_limit_counts_characters_not_bytes(self):
        # 「他 1 件」を含めて 4,096 文字・4,100 バイト。バイト数で数える実装は 20 件目を落とす。
        def output_for(names):
            return self.finalize(log_text(*[start(i, n) for i, n in enumerate([*names, "x.Last"])]))

        names = [f"x.C{i:02d}" + "a" * 150 for i in range(20)]
        padding = 4096 - len(self.warning_body(output_for(names)))
        for i in range(20):
            names[i] += "b" * (padding // 20 + (1 if i < padding % 20 else 0))
        output = output_for(names)
        body = self.warning_body(output)
        self.assertEqual((len(body), len(body.encode("utf-8"))), (4096, 4100))
        self.assertEqual([n for _, n in self.listed(output)], names)
        self.assertIn("他 1 件", body)

    def test_single_name_longer_than_limit(self):
        output = self.finalize(log_text(start(1, "x." + "a" * 5000)))
        body = self.warning_body(output)
        self.assertLessEqual(len(body), 4096)
        self.assertIn("open=1", body)
        self.assertIn("他 1 件", body)

    def test_all_classes_finished(self):
        output = self.finalize(log_text(start(1, "x.A"), end(2, "x.A", result="FAILURE")))
        self.assert_no_warning(output)
        self.assert_counts(output, observed=1, open=0)

    def test_success_outcome_also_summarizes(self):
        output = self.finalize(log_text(start(1, "x.A"), end(2, "x.A", result="SKIPPED")), outcome="success")
        self.assert_no_warning(output)
        self.assert_counts(output, open=0)
        self.assertEqual(self.returncode, 0)

    def test_two_mebibyte_log_is_processed_quickly(self):
        lines = []
        size = 0
        index = 0
        while size < 2 * 1024 * 1024:
            name = f"com.mannschaft.app.example.VeryLongExampleIntegrationTest{index}"
            pair = (start(index % 3600, name), end(index % 3600, name))
            lines.extend(pair)
            size += sum(len(line) + 1 for line in pair)
            index += 1
        lines.append(start(3599, "x.Stuck"))
        began = time.monotonic()
        output = self.finalize(log_text(*lines))
        self.assertLess(time.monotonic() - began, 10)
        self.assertEqual(self.listed(output), [(":test", "x.Stuck")])
        self.assert_counts(output, observed=index + 1, open=1)

    def test_log_is_read_once(self):
        module = load_script_module("ci_open_classes_read_count", "ci_open_classes.py")
        path = self.folder / "class-progress.log"
        path.write_text(log_text(start(1, "x.A"), end(2, "x.A"), start(3, "x.B")), encoding="utf-8")
        opened = []
        real_open = io.open

        def counting_open(file, *args, **kwargs):
            if isinstance(file, (str, os.PathLike)) and Path(file) == path:
                opened.append(file)
            return real_open(file, *args, **kwargs)

        # Path の読み取りは io.open、組み込みの open は builtins.open を通る。
        with mock.patch.object(io, "open", counting_open), mock.patch.object(builtins, "open", counting_open):
            text = module.summarize(path)
        self.assertIn("open=1", text)
        self.assertEqual(len(opened), 1)


class OpenClassSummaryNonInterferenceTest(FinalizeHarness):
    """AC-4: 要約が既存の診断ファイル・終了コード・後段の読み手へ影響しない。"""

    LOG = log_text(start(1, "x.Done"), end(2, "x.Done"), start(3, "x.Stuck"))

    def prepare(self):
        result = dict.fromkeys(RESULT_KEYS)
        result.update(shellExitCode=143, completed=False, cacheHit=False, artifactRecoveryGuaranteed=False,
                      startedAtEpoch=1796049000, finishedAtEpoch=1796049858)
        files = {
            "result.json": json.dumps(result) + "\n",
            "command-exit-code": "143\n",
            "started-at-epoch": "1796049000\n",
            "class-progress.log": self.LOG,
            "task-state.log": "",
            "case-intervals.log": "",
            "context-progress.log": "",
            "mfa-intervals.log": "",
            "mfa-resources.log": "",
            "worker-resources.log": "resources\n",
            "archunit-execution.json": '{"status": "success", "classes": 1, "tests": 1, "inventory": {"x.A": 1}}\n',
        }
        for name, content in files.items():
            (self.folder / name).write_text(content, encoding="utf-8")

    def snapshot(self):
        return {path.name: path.read_bytes() for path in self.folder.iterdir() if path.name != "result.json"}

    def normalized_result(self):
        result = json.loads((self.folder / "result.json").read_text(encoding="utf-8"))
        self.assertEqual(set(result), RESULT_KEYS)
        self.assertIsInstance(result["finalizedAtEpoch"], int)
        result["finalizedAtEpoch"] = 0
        return result

    def collector_with_summary(self, source):
        """要約のスクリプトだけを差し替えた収集スクリプトの写しを作る。"""
        directory = self.root / "scripts-copy"
        directory.mkdir(exist_ok=True)
        shutil.copy(COLLECTOR, directory / COLLECTOR.name)
        (directory / "ci_open_classes.py").write_text(source, encoding="utf-8")
        return directory / COLLECTOR.name

    def test_diagnostic_files_are_unchanged_and_none_added(self):
        self.prepare()
        before = self.snapshot()
        output = self.finalize(outcome="cancelled")
        self.assertEqual(self.listed(output), [(":test", "x.Stuck")])
        self.assertEqual(self.snapshot(), before)
        self.assertIn("result.json", {path.name for path in self.folder.iterdir()})

    def test_result_json_is_the_same_with_and_without_summary(self):
        self.prepare()
        self.finalize(collector=self.collector_with_summary(""))
        without = self.normalized_result()
        self.prepare()
        output = self.finalize()
        self.assertEqual(self.listed(output), [(":test", "x.Stuck")])
        self.assertEqual(self.normalized_result(), without)

    def test_read_failure_prints_only_fixed_error_line(self):
        self.prepare()
        (self.folder / "class-progress.log").unlink()
        (self.folder / "class-progress.log").mkdir()
        output = self.finalize()
        self.assertEqual(output, ERROR_LINE + "\n")
        self.assertEqual(self.stderr, "")
        self.assertEqual(self.returncode, 0)
        self.assertEqual(self.normalized_result()["testStepOutcome"], "failure")

    def test_crashing_summary_script_is_contained(self):
        for source in ("raise RuntimeError('secret-message')\n", "def broken(:\n", "raise SystemExit(3)\n"):
            with self.subTest(source=source):
                self.prepare()
                output = self.finalize(collector=self.collector_with_summary(source))
                self.assertEqual(output, ERROR_LINE + "\n")
                self.assertEqual(self.stderr, "")
                self.assertEqual(self.returncode, 0)
                self.assertEqual(self.normalized_result()["testStepOutcome"], "failure")

    def test_published_diagnostics_verdict_is_unchanged(self):
        verifier = load_script_module("verify_diag", "verify_published_ci_diagnostics.py")
        task = verifier.TaskState((2_000_000_000, 0), False, "null", False, False, False)
        for log, accepted in ((log_text(start(1, "x.A"), end(2, "x.A")), True), (self.LOG, False)):
            with self.subTest(accepted=accepted):
                output = self.finalize(log)
                self.assertIn(SUMMARY_PREFIX, output)
                files = {"class-progress.log": (self.folder / "class-progress.log").read_bytes()}
                check = lambda: verifier.class_events(files, False, {":test": task}, 0, 2_000_000_000)
                if accepted:
                    check()
                else:
                    with self.assertRaises(verifier.VerificationError):
                        check()

    def test_context_group_parse_is_unchanged(self):
        regen = load_script_module("regen_ctx_for_summary", "regen-shard-context-groups.py")
        context = [
            f"2026-12-30T01:00:0{i}.0Z {stamp(i)} [ci-ctx] jvm=7 seq={i} class=x.C{i} key=0123456789ab "
            f"event=load loadMs=1000 cacheSize=1" for i in range(3)
        ]
        output = self.finalize(log_text(start(1, "x.Stuck"), "broken"))
        self.assertIn(WARNING_PREFIX, output)
        self.assertIn(SUMMARY_PREFIX, output)
        added = [f"2026-12-30T02:00:00.0Z {line}" for line in output.split("\n") if line]
        mixed = [context[0], added[0], context[1], *added[1:], context[2]]
        self.assertEqual(regen.parse_run(["\n".join(mixed)]), regen.parse_run(["\n".join(context)]))


if __name__ == "__main__":
    unittest.main()
