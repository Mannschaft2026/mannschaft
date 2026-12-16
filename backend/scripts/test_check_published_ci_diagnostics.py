from contextlib import redirect_stderr, redirect_stdout
import hashlib
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from check_published_ci_diagnostics import check_run, event_context, main
from test_collect_published_ci_diagnostics import HEAD, REPOSITORY, REPOSITORY_ID, RUN_ID, fixture
from test_verify_published_ci_diagnostics import ARCH_REPORT, make_zip, members
from verify_published_ci_diagnostics import VerificationError


WORKFLOW = ".github/workflows/backend-ci.yml"
SYNTHETIC_HEAD = "c" * 40


def github_context(attempt=1, trigger="merge_group"):
    repository = {"id": REPOSITORY_ID, "full_name": REPOSITORY}
    environment = {
        "GITHUB_REPOSITORY": REPOSITORY,
        "GITHUB_REPOSITORY_ID": str(REPOSITORY_ID),
        "GITHUB_RUN_ID": str(RUN_ID),
        "GITHUB_RUN_ATTEMPT": str(attempt),
        "GITHUB_EVENT_NAME": trigger,
        "GITHUB_WORKFLOW_REF": f"{REPOSITORY}/{WORKFLOW}@refs/heads/main",
        "GITHUB_SHA": HEAD,
    }
    event = {"repository": repository}
    if trigger == "merge_group":
        event.update(action="checks_requested", merge_group={"head_sha": HEAD, "base_ref": "refs/heads/main"})
    if trigger == "pull_request":
        environment["GITHUB_SHA"] = SYNTHETIC_HEAD
        event.update(action="synchronize", number=4200, pull_request={
            "number": 4200,
            "base": {"ref": "main", "repo": repository},
            "head": {"sha": HEAD, "repo": {"id": 999}},
        })
    return environment, event


class FakeGitHub:
    def __init__(self, current_attempt=1, retained=None, trigger="merge_group"):
        run, self.jobs, receipts, metadata = fixture(current_attempt, retained)
        self.summary = {
            "id": run.run_id,
            "run_attempt": run.run_attempt,
            "head_sha": run.head_sha,
            "event": trigger,
            "path": WORKFLOW,
            "repository": {"id": run.repository_id, "full_name": run.repository},
            "head_repository": {"id": 999 if trigger == "pull_request" else run.repository_id},
        }
        self.calls, self.logs, self.archives, self.pages = [], {}, {}, {}
        self.artifacts = metadata["artifacts"]
        artifacts = {}
        for shard, artifact in enumerate(self.artifacts):
            data = {**members(shard), "archunit-execution.json": ARCH_REPORT}
            archive = make_zip(data.items())
            self.archives[artifact["id"]] = archive
            artifact.update(size_in_bytes=len(archive), digest="sha256:" + hashlib.sha256(archive).hexdigest())
            if trigger == "pull_request":
                artifact["name"] = artifact["name"].replace("pr-manual", "pr-4200")
            artifacts[artifact["id"]] = artifact
        for job_id, receipt in receipts.items():
            result = artifacts[receipt.artifact_id]
            name, size = result["name"], result["size_in_bytes"]
            self.logs[job_id] = (
                f"SHA256 digest of uploaded artifact is {result['digest'][7:]}\n"
                f"Artifact {name} successfully finalized. Artifact ID {receipt.artifact_id}\n"
                f"Artifact {name} has been successfully uploaded! Final size is {size} bytes. Artifact ID is {receipt.artifact_id}\n"
            ).encode()

    def run(self, repo, run_id):
        self.calls.append(("run", repo, run_id))
        return self.summary

    def attempt_jobs(self, repo, run_id, attempt):
        self.calls.append(("jobs", repo, run_id, attempt))
        return {"total_count": len(self.jobs[attempt]), "jobs": self.jobs[attempt]}

    def step_log(self, repo, job_id, step):
        self.calls.append(("step", repo, job_id, step))
        return self.logs[job_id]

    def artifact_page(self, repo, run_id, page):
        self.calls.append(("inventory", repo, run_id, page))
        return self.pages.get(page, {"total_count": len(self.artifacts), "artifacts": self.artifacts[(page - 1) * 100:page * 100]})

    def artifact_zip(self, repo, artifact_id):
        self.calls.append(("zip", repo, artifact_id))
        return self.archives[artifact_id]


class CheckTests(unittest.TestCase):
    def check(self, api, **event_args):
        return check_run(event_context(*github_context(**event_args)), api)

    def test_fresh_fetches_exactly_eight_step_logs_and_selected_archives(self):
        api = FakeGitHub()
        receipt = self.check(api)
        self.assertEqual(receipt["head_sha"], HEAD)
        self.assertEqual(receipt["run_attempt"], 1)
        self.assertEqual([row["mode"] for row in receipt["shards"]], ["fresh"] * 8)
        self.assertEqual([call[-1] for call in api.calls if call[0] == "step"], [11] * 8)
        self.assertEqual([call[-1] for call in api.calls if call[0] == "zip"], list(api.archives))

    def test_retry_fetches_only_the_original_attempt_and_upload_step_needed(self):
        api = FakeGitHub(3, {0: 1, 7: 1})
        receipt = self.check(api, attempt=3)
        self.assertEqual([call[-1] for call in api.calls if call[0] == "jobs"], [3, 1])
        self.assertEqual(len([call for call in api.calls if call[0] == "step"]), 10)
        self.assertEqual(receipt["shards"][0]["producer_attempt"], 1)
        self.assertEqual(receipt["shards"][6]["producer_attempt"], 3)

    def test_attempt_nine_fetches_only_the_retained_producer_attempts(self):
        api = FakeGitHub(9, {0: 1, 7: 8})
        receipt = self.check(api, attempt=9)
        self.assertEqual(receipt["run_attempt"], 9)
        self.assertEqual([call[-1] for call in api.calls if call[0] == "jobs"], [9, 1, 8])
        self.assertEqual(len([call for call in api.calls if call[0] == "step"]), 10)
        self.assertEqual(len([call for call in api.calls if call[0] == "zip"]), 8)

    def test_pr_uses_head_and_fork_repository_from_event(self):
        api = FakeGitHub(trigger="pull_request")
        self.assertEqual(self.check(api, trigger="pull_request")["head_sha"], HEAD)
        api.summary["head_sha"] = SYNTHETIC_HEAD
        with self.assertRaises(VerificationError):
            self.check(api, trigger="pull_request")

    def test_dispatch_uses_runner_sha(self):
        self.assertEqual(self.check(FakeGitHub(trigger="workflow_dispatch"), trigger="workflow_dispatch")["head_sha"], HEAD)

    def test_foreign_run_identity_fails_before_any_job_or_storage_request(self):
        for key, value in (
            ("path", ".github/workflows/wrong.yml"), ("id", 99), ("head_sha", SYNTHETIC_HEAD),
            ("event", "workflow_dispatch"), ("run_attempt", 2), ("head_repository", {"id": 17}),
            ("repository", {"id": 99, "full_name": REPOSITORY}),
        ):
            with self.subTest(key=key):
                api = FakeGitHub()
                api.summary[key] = value
                with self.assertRaises(VerificationError):
                    self.check(api)
                self.assertEqual(len(api.calls), 1)

    def test_rejects_untrusted_workflow_event_ref_and_attempt_context(self):
        mutations = (
            lambda env, event: env.update(GITHUB_WORKFLOW_REF=f"{REPOSITORY}/other.yml@refs/heads/main"),
            lambda env, event: env.update(GITHUB_RUN_ATTEMPT=str(2**63)),
            lambda env, event: env.update(GITHUB_EVENT_NAME="pull_request_target"),
            lambda env, event: event["repository"].update(id=1),
            lambda env, event: event["merge_group"].update(head_sha=SYNTHETIC_HEAD),
            lambda env, event: event["merge_group"].update(base_ref="refs/heads/unprotected"),
        )
        for mutate in mutations:
            with self.subTest(mutate=mutate):
                data = github_context()
                mutate(*data)
                with self.assertRaises(VerificationError):
                    event_context(*data)

    def test_metadata_pages_are_complete_but_only_selected_archives_are_downloaded(self):
        api = FakeGitHub()
        api.artifacts.extend({"id": 20000 + index} for index in range(101))
        self.check(api)
        self.assertEqual([call[-1] for call in api.calls if call[0] == "inventory"], [1, 2])
        self.assertEqual([call[-1] for call in api.calls if call[0] == "zip"], list(api.archives))

    def test_metadata_missing_duplicate_or_changed_pagination_prevents_archive_fetch(self):
        mutations = (
            lambda api: api.artifacts.clear(),
            lambda api: api.artifacts.append(api.artifacts[0]),
            lambda api: api.pages.update({1: {"total_count": 9, "artifacts": api.artifacts}}),
            lambda api: api.pages.update({1: {"total_count": 257, "artifacts": api.artifacts}}),
        )
        for mutate in mutations:
            with self.subTest(mutate=mutate):
                api = FakeGitHub()
                mutate(api)
                with self.assertRaises(VerificationError):
                    self.check(api)
                self.assertFalse(any(call[0] == "zip" for call in api.calls))

    def test_missing_step_receipt_and_invalid_download_fail_closed(self):
        api = FakeGitHub()
        api.logs[110] = b"warning from upload"
        with self.assertRaises(VerificationError):
            self.check(api)
        self.assertFalse(any(call[0] == "zip" for call in api.calls))
        api = FakeGitHub()
        api.archives[1010] = b"not the selected zip"
        with self.assertRaises(VerificationError):
            self.check(api)
        self.assertEqual(len([call for call in api.calls if call[0] == "zip"]), 1)

    def test_cli_logs_safe_identity_only_for_scoped_step_failure(self):
        api = FakeGitHub()
        api.logs[110] = b"test-only raw log content"
        stdout, stderr = StringIO(), StringIO()
        environment, event = github_context()
        with TemporaryDirectory() as directory:
            event_path = Path(directory) / "event.json"
            event_path.write_text(json.dumps(event), encoding="utf-8")
            environment.update(GITHUB_EVENT_PATH=str(event_path), GITHUB_TOKEN="test-secret-token")
            with patch.dict("os.environ", environment, clear=True), patch(
                "check_published_ci_diagnostics.GitHubReadTransport", return_value=api,
            ), redirect_stdout(stdout), redirect_stderr(stderr):
                self.assertEqual(main(), 1)
        self.assertIn(f"run {RUN_ID}, head {HEAD}, attempt 1", stderr.getvalue())
        self.assertIn("shard 0, job 110", stderr.getvalue())
        self.assertNotIn("test-secret-token", stderr.getvalue())
        self.assertNotIn("test-only raw log content", stderr.getvalue())
        self.assertEqual(stdout.getvalue(), "")


if __name__ == "__main__":
    unittest.main()
