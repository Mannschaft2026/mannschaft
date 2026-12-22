import hashlib
import io
import json
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import unittest
import warnings
import zipfile

from verify_published_ci_diagnostics import (
    MAX_ARTIFACT_RECORDS,
    MAX_INPUT_BYTES,
    MAX_MEMBER_BYTES,
    MAX_TOTAL_BYTES,
    MAX_ZIP_BYTES,
    VerificationError,
    verify,
)

REPO = "Mannschaft2026/mannschaft"
REPO_ID = 1201857623
RUN = 46432090777
HEAD = "abc123" * 6 + "abcd"
STAMP = "2026-11-30T14:44:18.156306780Z"
ARCH = "com.mannschaft.app.common.architecture.ExampleArchTest"
TEST = "com.mannschaft.app.common.ExampleTest"
ARCH_REPORT = json.dumps({
    "status": "success", "classes": 1, "tests": 2, "inventory": {ARCH: 2},
}).encode() + b"\n"


def members(shard=0, *, cache=None):
    result = {
        "testStepExitCode": None if cache else 0,
        "commandExitCode": 0,
        "shellExitCode": 0,
        "completed": not cache,
        "cacheHit": bool(cache),
        "testStepOutcome": "success",
        "startedAtEpoch": 1796049000,
        "finishedAtEpoch": 1796049858,
        "finalizedAtEpoch": 1796049859,
        "jobLimitMinutes": None,
        "testStepLimitMinutes": None,
        "artifactRecoveryGuaranteed": False,
    }
    terminal = (
        f"{STAMP} [ci-test-task-state] task=:archUnitTest skipped=false "
        "skipMessage=null upToDate=false noSource=false failed=false\n"
        f"{STAMP} [ci-test-task-state] task=:test skipped={'true' if cache else 'false'} "
        f"skipMessage={cache or 'null'} upToDate={'true' if cache else 'false'} noSource=false failed=false\n"
    )
    events = (
        f"{STAMP} [ci-class-start] task=:archUnitTest class={ARCH}\n"
        f"{STAMP} [ci-class-end] task=:archUnitTest class={ARCH} elapsedMs=4 result=SUCCESS\n"
    )
    if not cache:
        events += (
            f"{STAMP} [ci-class-start] task=:test class={TEST}\n"
            f"{STAMP} [ci-class-end] task=:test class={TEST} elapsedMs=4 result=SUCCESS\n"
        )
    data = {
        "result.json": json.dumps(result).encode() + b"\n",
        "command-exit-code": b"0\n",
        "started-at-epoch": b"1796049000\n",
        "task-state.log": terminal.encode(),
        "class-progress.log": events.encode(),
        "case-intervals.log": b"",
        "context-progress.log": b"",
        "mfa-intervals.log": b"",
        "mfa-resources.log": b"",
    }
    if shard in (0, 3, 5):
        data["worker-resources.log"] = b"2026-11-30T14:40:00+00:00\n"
    return data


def make_zip(entries, compression=zipfile.ZIP_DEFLATED):
    archive = io.BytesIO()
    with warnings.catch_warnings():
        warnings.filterwarnings("ignore", message="Duplicate name:")
        with zipfile.ZipFile(archive, "w", compression=compression) as output:
            for name, value in entries:
                output.writestr(name, value)
    return archive.getvalue()


def job(shard, attempt, job_id):
    return {
        "id": job_id,
        "name": f"Test (shard {shard})",
        "repository_id": REPO_ID,
        "run_id": RUN,
        "head_sha": HEAD,
        "run_attempt": attempt,
        "status": "completed",
        "conclusion": "success",
    }


class PublishedDiagnosticsTest(unittest.TestCase):
    def setUp(self):
        self.binding = {
            "schema_version": 1,
            "repository": REPO,
            "repository_id": REPO_ID,
            "run_id": RUN,
            "head_sha": HEAD,
            "run_attempt": 2,
            "pull_request_number": None,
            "shards": [],
        }
        self.inventory = {"repository": REPO, "artifacts": []}
        self.archives = {}
        for shard in range(8):
            current = job(shard, 2, 10000 + shard)
            origin = job(shard, 1 if shard < 4 else 2, 9000 + shard if shard < 4 else 10000 + shard)
            origin.update(test_conclusion="success", upload_conclusion="success", requires_archunit_report=False)
            self.binding["shards"].append({
                "shard": shard,
                "current_job": current,
                "producer_job": origin,
                "artifact_id": 8000 + shard,
            })
            self.inventory["artifacts"].append({
                "id": 8000 + shard,
                "name": f"backend-runtime-diag-pr-manual-shard-{shard}-attempt-{origin['run_attempt']}",
                "expired": False,
                "workflow_run": {"id": RUN, "repository_id": REPO_ID, "head_sha": HEAD},
            })
            self.replace_archive(shard, make_zip(members(shard).items()))

    def replace_archive(self, shard, data):
        artifact = self.inventory["artifacts"][shard]
        artifact["size_in_bytes"] = len(data)
        artifact["digest"] = "sha256:" + hashlib.sha256(data).hexdigest()
        self.archives[artifact["id"]] = data

    def verify(self):
        return verify(self.binding, self.inventory, self.archives.__getitem__)

    def reject(self):
        with self.assertRaises(VerificationError):
            self.verify()

    def test_accepts_all_eight_fresh_and_explicit_inherited_artifacts(self):
        verified = self.verify()
        self.assertEqual([entry["shard"] for entry in verified], list(range(8)))
        self.assertEqual(verified[0]["producer_attempt"], 1)
        self.assertEqual(verified[7]["producer_attempt"], 2)
        self.assertTrue(all(entry["mode"] == "fresh" for entry in verified))

    def test_accepts_pr_specific_artifact_names(self):
        self.binding["pull_request_number"] = 4200
        for artifact in self.inventory["artifacts"]:
            artifact["name"] = artifact["name"].replace("pr-manual", "pr-4200")
        self.assertEqual(len(self.verify()), 8)

    def test_accepts_cache_modes_and_optional_archunit_inventory(self):
        cached = members(7, cache="FROM-CACHE")
        cached["archunit-execution.json"] = ARCH_REPORT
        self.replace_archive(7, make_zip(cached.items()))
        self.replace_archive(6, make_zip(members(6, cache="UP-TO-DATE").items()))
        self.assertEqual([m["mode"] for m in self.verify()[6:]], ["cache", "cache"])

    def test_accepts_independent_cache_markers_with_empty_class_progress(self):
        on_skip = members(6, cache="FROM-CACHE")
        on_skip["task-state.log"] = on_skip["task-state.log"].replace(b"upToDate=true", b"upToDate=false")
        on_state = members(7, cache="UP-TO-DATE")
        on_state["task-state.log"] = on_state["task-state.log"].replace(b"skipMessage=UP-TO-DATE", b"skipMessage=null")
        for shard, data in ((6, on_skip), (7, on_state)):
            data["class-progress.log"] = b""
            self.replace_archive(shard, make_zip(data.items()))
        self.assertEqual([m["mode"] for m in self.verify()[6:]], ["cache", "cache"])

    def test_accepts_explicitly_retained_job_with_unchanged_id(self):
        entry = self.binding["shards"][0]
        entry["current_job"]["id"] = entry["producer_job"]["id"]
        self.assertEqual(self.verify()[0]["producer_attempt"], 1)
        entry["current_job"]["run_attempt"] = entry["producer_job"]["run_attempt"]
        self.assertEqual(self.verify()[0]["current_job_attempt"], 1)

    def test_requires_archunit_report_only_when_explicit_producer_contract_requires_it(self):
        self.assertEqual(len(self.verify()), 8)
        job = self.binding["shards"][0]["producer_job"]
        job["requires_archunit_report"] = True
        self.reject()
        self.replace_archive(0, make_zip({**members(0), "archunit-execution.json": ARCH_REPORT}.items()))
        self.assertEqual(len(self.verify()), 8)
        job["requires_archunit_report"] = 1
        self.reject()
        del job["requires_archunit_report"]
        self.reject()

    def test_accepts_older_unselected_inventory_record(self):
        selected = self.inventory["artifacts"][7]
        self.inventory["artifacts"].append({
            **selected, "id": 999, "name": selected["name"].replace("attempt-2", "attempt-1"),
        })
        self.assertEqual(len(self.verify()), 8)

    def test_rejects_distinct_artifact_ids_for_same_selected_run_shard_producer(self):
        selected = self.inventory["artifacts"][7]
        self.inventory["artifacts"].append({**selected, "id": 999})
        self.reject()

    def test_rejects_no_inventory_or_one_selected_artifact_missing(self):
        full = self.inventory["artifacts"]
        for changed in ([], full[:-1]):
            with self.subTest(available=len(changed)):
                self.inventory["artifacts"] = changed
                self.reject()

    def test_rejects_oversized_inventory_or_duplicate_metadata_id(self):
        full = self.inventory["artifacts"]
        for extra in ([dict(full[0])], [{"id": 21000 + i} for i in range(MAX_ARTIFACT_RECORDS)]):
            with self.subTest(extra=len(extra)):
                self.inventory["artifacts"] = full + extra
                self.reject()

    def test_rejects_missing_duplicate_or_out_of_range_shard(self):
        full = self.binding["shards"]
        for changed in (full[:-1], full[:-1] + [full[0]], full[:-1] + [{**full[-1], "shard": 8}]):
            with self.subTest(changed=len(changed)):
                self.binding["shards"] = changed
                self.reject()

    def test_rejects_job_identity_outcome_and_upload_mismatch(self):
        entry = self.binding["shards"][0]
        for field, key, bad in (
            ("current_job", "id", self.binding["shards"][1]["current_job"]["id"]),
            ("current_job", "name", "Test (shard 1)"),
            ("current_job", "run_attempt", 1),
            ("current_job", "conclusion", "cancelled"),
            ("producer_job", "run_attempt", 3),
            ("producer_job", "id", self.binding["shards"][1]["producer_job"]["id"]),
            ("producer_job", "repository_id", REPO_ID + 1),
            ("producer_job", "run_id", RUN + 1),
            ("producer_job", "head_sha", "b" * 40),
            ("producer_job", "conclusion", "timed_out"),
            ("producer_job", "status", "in_progress"),
            ("producer_job", "test_conclusion", "failure"),
            ("producer_job", "upload_conclusion", "failure"),
        ):
            with self.subTest(field=field, key=key):
                original = entry[field][key]
                entry[field][key] = bad
                try:
                    self.reject()
                finally:
                    entry[field][key] = original
        self.binding["shards"][4]["producer_job"]["id"] += 1_000
        self.reject()

    def test_rejects_cross_repo_run_head_expiry_size_digest_and_attempt_name(self):
        metadata = self.inventory["artifacts"][0]
        for field, bad in (
            ("name", metadata["name"].replace("attempt-1", "attempt-2")),
            ("expired", True),
            ("expired", 0),
            ("size_in_bytes", MAX_ZIP_BYTES + 1),
            ("digest", "sha256:" + "b" * 64),
        ):
            with self.subTest(field=field):
                original = metadata[field]
                metadata[field] = bad
                try:
                    self.reject()
                finally:
                    metadata[field] = original
        for key, bad in (("id", RUN + 1), ("repository_id", REPO_ID + 1), ("head_sha", "b" * 40)):
            with self.subTest(field=key):
                original = metadata["workflow_run"][key]
                metadata["workflow_run"][key] = bad
                try:
                    self.reject()
                finally:
                    metadata["workflow_run"][key] = original
        self.inventory["repository"] = "other/repo"
        self.reject()

    def test_rejects_no_zip_empty_zip_truncated_zip_and_wrong_zip(self):
        for data in (b"", make_zip([]), self.archives[8000][:-12]):
            with self.subTest(length=len(data)):
                self.replace_archive(0, data)
                self.reject()
        self.replace_archive(0, make_zip(members(0).items()))
        self.archives[8000] = self.archives[8007]
        self.reject()
        del self.archives[8000]
        self.reject()

    def test_rejects_inner_crc_different_even_when_outer_digest_matches(self):
        raw = make_zip(members(0).items(), compression=zipfile.ZIP_STORED)
        marker = b"1796049000\n"
        self.assertEqual(raw.count(marker), 1)
        self.replace_archive(0, raw.replace(marker, b"1796049001\n"))
        with self.assertRaisesRegex(VerificationError, "ZIP の構造または内容が不正"):
            self.verify()

    def test_rejects_missing_or_empty_required_files(self):
        for name in members(0):
            with self.subTest(name=name):
                data = members(0)
                del data[name]
                self.replace_archive(0, make_zip(data.items()))
                self.reject()
        for name in ("class-progress.log", "task-state.log", "command-exit-code", "started-at-epoch", "result.json"):
            with self.subTest(name=name):
                data = members(0)
                data[name] = b""
                self.replace_archive(0, make_zip(data.items()))
                self.reject()

    def test_rejects_unexpected_duplicate_nested_traversal_and_special_members(self):
        symlink = zipfile.ZipInfo("archunit-execution.json")
        symlink.create_system = 3
        symlink.external_attr = (stat.S_IFLNK | 0o600) << 16
        unknown = ("unexpected.log", b"value")
        for extra in (
            unknown, ("result.json", b"{}"), ("../result.json", b"{}"),
            ("/result.json", b"{}"), ("dir/result.json", b"{}"), ("dir\\result.json", b"{}"),
            ("dir/", b""), (symlink, b"result.json"),
        ):
            with self.subTest(extra=str(extra[0])):
                self.replace_archive(0, make_zip([*members(0).items(), extra]))
                self.reject()

    def test_rejects_excessive_zip_member_and_total_sizes(self):
        for data in (
            b"z" * (MAX_ZIP_BYTES + 1),
            make_zip([*members(0).items(), ("archunit-execution.json", b"z" * (MAX_MEMBER_BYTES + 1))]),
        ):
            with self.subTest(size=len(data)):
                self.replace_archive(0, data)
                self.reject()
        data = members(0)
        count = MAX_TOTAL_BYTES // MAX_MEMBER_BYTES + 1
        for name in list(data)[:count]:
            data[name] = b"a" * MAX_MEMBER_BYTES
        self.replace_archive(0, make_zip(data.items()))
        self.reject()

    def test_rejects_invalid_result_shape_duplicate_key_and_exit_fields(self):
        good = members(0)
        result = json.loads(good["result.json"])
        bad_json = (b"{\n", b'{"a":NaN}', b'{"completed":true,"completed":false}', b"[]", b"\xff")
        variants = bad_json + tuple(json.dumps({**result, key: value}).encode() for key, value in (
            ("testStepExitCode", False), ("cacheHit", 0), ("completed", False), ("shellExitCode", 125),
            ("commandExitCode", 1), ("testStepOutcome", "cancelled"), ("artifactRecoveryGuaranteed", True),
            ("startedAtEpoch", -1), ("finishedAtEpoch", result["startedAtEpoch"] - 1), ("extra", None),
        ))
        for bad in variants:
            with self.subTest(result=bad[:20]):
                self.replace_archive(0, make_zip({**good, "result.json": bad}.items()))
                self.reject()

    def test_rejects_absent_duplicated_unsuccessful_or_truncated_test_terminal(self):
        good = members(0)
        state = good["task-state.log"]
        for bad in (
            b"",
            state + state,
            state.replace(b"noSource=false", b"noSource=true"),
            state.replace(b"failed=false", b"failed=true"),
            state.replace(b"skipMessage=null", b"skipMessage=FROM-CACHE"),
            state[:-3],
        ):
            with self.subTest(state=bad[-25:]):
                self.replace_archive(0, make_zip({**good, "task-state.log": bad}.items()))
                self.reject()

    def test_rejects_failed_auxiliary_terminal(self):
        good = members(0)
        changed = {**good, "task-state.log": good["task-state.log"].replace(b"failed=false", b"failed=true", 1)}
        self.replace_archive(0, make_zip(changed.items()))
        with self.assertRaisesRegex(VerificationError, "失敗"):
            self.verify()

    def test_rejects_class_observations_without_matching_task_terminal(self):
        good = members(0)
        changed = {**good, "task-state.log": good["task-state.log"].split(b"\n", 1)[1]}
        self.replace_archive(0, make_zip(changed.items()))
        with self.assertRaisesRegex(VerificationError, "task 終端が欠落"):
            self.verify()

    def test_rejects_calendar_invalid_ancillary_log(self):
        good = members(0)
        invalid_day = STAMP.replace("11-30", "11-31")
        invalid = f"{invalid_day} [ci-ctx-orderer] classes=1 fallback=0 ms=1\n".encode()
        self.replace_archive(0, make_zip({**good, "context-progress.log": invalid}.items()))
        with self.assertRaisesRegex(VerificationError, "UTC 時刻が不正"):
            self.verify()

    def test_rejects_false_fresh_or_cache_claim_and_incomplete_class_log(self):
        good = members(0)
        log = good["class-progress.log"]
        for bad in (
            b"",
            log.rsplit(b"\n", 2)[0] + b"\n",
            log + log,
            log.replace(b"elapsedMs=4 result=SUCCESS", b"elapsedMs=4 result=FAILURE"),
        ):
            with self.subTest(size=len(bad)):
                self.replace_archive(0, make_zip({**good, "class-progress.log": bad}.items()))
                self.reject()
        cached = members(0, cache="FROM-CACHE")
        self.replace_archive(0, make_zip({**cached, "class-progress.log": log}.items()))
        self.reject()

    def test_accepts_standard_java_instant_precisions(self):
        for fractional in (b"", b".156", b".156306", b".156306780"):
            with self.subTest(precision=fractional):
                data = members(0)
                instant = b"2026-11-30T14:44:18" + fractional + b"Z"
                for name in ("task-state.log", "class-progress.log"):
                    data[name] = data[name].replace(STAMP.encode(), instant)
                self.replace_archive(0, make_zip(data.items()))
                self.assertEqual(self.verify()[0]["mode"], "fresh")

    def test_rejects_invalid_utc_and_out_of_order_class_event_at_nanosecond_precision(self):
        good = members(0)
        invalid = good["task-state.log"].replace(b"14:44:18", b"14:44:99")
        self.replace_archive(0, make_zip({**good, "task-state.log": invalid}.items()))
        self.reject()
        for invalid in (
            good["class-progress.log"].replace(b"11-30", b"11-31"),
            good["class-progress.log"].replace(
                f"{STAMP} [ci-class-end]".encode(),
                f"{STAMP.replace('780Z', '779Z')} [ci-class-end]".encode(),
            ),
            good["class-progress.log"].replace(
                f"{STAMP} [ci-class-end] task=:test".encode(),
                f"{STAMP.replace('780Z', '781Z')} [ci-class-end] task=:test".encode(),
            ),
        ):
            with self.subTest(size=len(invalid)):
                self.replace_archive(0, make_zip({**good, "class-progress.log": invalid}.items()))
                self.reject()

    def test_rejects_malformed_optional_archunit_report(self):
        for report in (
            b"",
            b'{"status":"failure","error":"raw log must not reach stderr"}',
            b'{"status":"success","classes":2,"tests":1,"inventory":{"example.Test":1}}',
            b'{"status":"success","classes":1,"tests":0,"inventory":{"example.Test":0}}',
        ):
            with self.subTest(report=report[:20]):
                self.replace_archive(0, make_zip({**members(0), "archunit-execution.json": report}.items()))
                self.reject()

    def test_cli_is_offline_and_reports_without_raw_member_content(self):
        cli = Path(__file__).with_name("verify_published_ci_diagnostics.py")
        with tempfile.TemporaryDirectory() as workdir:
            work = Path(workdir)
            (work / "binding.json").write_text(json.dumps(self.binding))
            (work / "metadata.json").write_text(json.dumps(self.inventory))
            for artifact_id, payload in self.archives.items():
                (work / f"{artifact_id}.zip").write_bytes(payload)
            command = [
                sys.executable, str(cli), "--binding", str(work / "binding.json"),
                "--metadata", str(work / "metadata.json"), "--archives", str(work),
            ]
            success = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(success.returncode, 0, success.stderr)
            self.assertEqual(len(json.loads(success.stdout)["shards"]), 8)
            (work / "metadata.json").write_text('{"secret":"example-private-string","secret":null}')
            failure = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertNotEqual(failure.returncode, 0)
            self.assertNotIn("example-private-string", failure.stderr)
            (work / "metadata.json").write_bytes(b" " * (MAX_INPUT_BYTES + 1))
            oversized = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertNotEqual(oversized.returncode, 0)


if __name__ == "__main__":
    unittest.main()
