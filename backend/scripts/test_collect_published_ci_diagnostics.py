import unittest

from collect_published_ci_diagnostics import RunIdentity, UploadReceipt, build_binding
from verify_published_ci_diagnostics import VerificationError, expected_jobs


REPOSITORY = "Mannschaft2026/mannschaft"
REPOSITORY_ID = 123
RUN_ID = 456
HEAD = "a" * 40
DIGEST = "sha256:" + "b" * 64


def identity(attempt=1, requires_archunit_report=True):
    return RunIdentity(REPOSITORY, REPOSITORY_ID, RUN_ID, HEAD, attempt, None, requires_archunit_report)


def step(number, name):
    return {"number": number, "name": name, "status": "completed", "conclusion": "success"}


def fixture(current_attempt=1, original_attempts=None, *, direct_retention=False):
    run = identity(current_attempt)
    current_rows = []
    jobs = {current_attempt: current_rows}
    receipts = {}
    metadata = {"repository": REPOSITORY, "artifacts": []}
    for shard in range(8):
        producer_attempt = original_attempts.get(shard, current_attempt) if original_attempts else current_attempt
        original_id = 100 + 10 * producer_attempt + shard
        current_id = original_id if direct_retention else 100 + 10 * current_attempt + shard
        job = {
            "id": current_id,
            "name": f"Test (shard {shard})",
            "run_id": RUN_ID,
            "head_sha": HEAD,
            "run_attempt": producer_attempt if direct_retention else current_attempt,
            "status": "completed",
            "conclusion": "success",
            "steps": [
                step(8, f"Run tests (shard {shard} / 8)"),
                step(9, "各runnerの全ArchUnit実行inventoryを検証"),
                step(11, "全shardのクラス進捗とJVM診断をアップロード"),
                step(13, "テスト結果XML（JUnit）をアップロード"),
            ],
        }
        current_rows.append(job)
        if producer_attempt != current_attempt:
            jobs.setdefault(producer_attempt, []).append({
                **job, "id": original_id, "run_attempt": producer_attempt,
                "steps": [item.copy() for item in job["steps"]],
            })
        name = f"backend-runtime-diag-pr-manual-shard-{shard}-attempt-{producer_attempt}"
        artifact_id = 1000 + 10 * producer_attempt + shard
        for job_id in {current_id, original_id}:
            receipts[job_id] = UploadReceipt(job_id, 11, name, artifact_id, 123, DIGEST)
        metadata["artifacts"].append({
            "id": artifact_id,
            "name": name,
            "size_in_bytes": 123,
            "digest": DIGEST,
            "expired": False,
            "workflow_run": {"id": RUN_ID, "repository_id": REPOSITORY_ID, "head_sha": HEAD},
        })
    return run, jobs, receipts, metadata


class CollectorTests(unittest.TestCase):
    def test_fresh_uses_current_job_receipts(self):
        binding = build_binding(*fixture())
        jobs = expected_jobs(binding)
        self.assertEqual(set(jobs), set(range(8)))
        self.assertEqual(jobs[7]["producer_job"]["id"], 117)
        self.assertEqual(jobs[7]["artifact_id"], 1017)

    def test_retry_binds_projected_job_to_the_original_publisher(self):
        jobs = expected_jobs(build_binding(*fixture(3, {0: 1, 7: 2})))
        self.assertEqual(jobs[0]["current_job"]["id"], 130)
        self.assertEqual(jobs[0]["producer_job"]["id"], 110)
        self.assertEqual(jobs[7]["artifact_id"], 1027)
        self.assertEqual(jobs[6]["artifact_id"], 1036)

    def test_retry_may_return_the_original_job_id(self):
        jobs = expected_jobs(build_binding(*fixture(2, {5: 1}, direct_retention=True)))
        self.assertEqual(jobs[5]["current_job"], {
            key: jobs[5]["producer_job"][key] for key in jobs[5]["current_job"]
        })

    def test_inventory_cannot_fill_a_missing_upload_receipt(self):
        data = fixture()
        del data[2][111]
        with self.assertRaisesRegex(VerificationError, "upload.*証拠"):
            build_binding(*data)

    def test_sibling_upload_step_cannot_supply_binding(self):
        data = fixture()
        receipt = data[2][111]
        data[2][111] = receipt._replace(step_number=13)
        with self.assertRaisesRegex(VerificationError, "upload.*証拠"):
            build_binding(*data)

    def test_receipt_for_another_job_cannot_supply_binding(self):
        data = fixture()
        data[2][111] = data[2][111]._replace(job_id=112)
        with self.assertRaisesRegex(VerificationError, "upload.*証拠"):
            build_binding(*data)

    def test_retry_fails_if_the_original_attempt_record_is_missing(self):
        data = fixture(2, {5: 1})
        del data[1][1]
        with self.assertRaisesRegex(VerificationError, "producer.*欠落"):
            build_binding(*data)

    def test_retry_fails_if_the_receipts_do_not_agree(self):
        data = fixture(2, {5: 1})
        data[2][115] = data[2][115]._replace(artifact_id=999)
        with self.assertRaisesRegex(VerificationError, "producer.*一致"):
            build_binding(*data)

    def test_retry_fails_if_the_original_test_failed(self):
        data = fixture(2, {5: 1})
        data[1][1][0]["steps"][0]["conclusion"] = "failure"
        with self.assertRaisesRegex(VerificationError, "step.*成功"):
            build_binding(*data)

    def test_never_falls_back_when_current_upload_failed(self):
        data = fixture(2, {5: 1})
        data[1][2][5]["steps"][2]["conclusion"] = "failure"
        with self.assertRaisesRegex(VerificationError, "step.*成功"):
            build_binding(*data)

    def test_rejects_missing_duplicate_and_out_of_range_current_jobs(self):
        for mutate in (
            lambda jobs: jobs.pop(),
            lambda jobs: jobs.append({**jobs[0], "id": 900}),
            lambda jobs: jobs[0].update(name="Test (shard 8)"),
        ):
            with self.subTest(mutate=mutate):
                data = fixture()
                mutate(data[1][1])
                with self.assertRaises(VerificationError):
                    build_binding(*data)

    def test_mismatched_metadata_fails_even_with_a_matched_upload_receipt(self):
        for field, value in (("digest", "sha256:" + "c" * 64), ("size_in_bytes", 124), ("expired", True)):
            with self.subTest(field=field):
                data = fixture()
                data[3]["artifacts"][1][field] = value
                with self.assertRaises(VerificationError):
                    build_binding(*data)

    def test_metadata_from_the_same_name_in_another_run_head_or_repo_is_rejected(self):
        for field, value in (("id", 99), ("repository_id", 88), ("head_sha", "f" * 40)):
            with self.subTest(field=field):
                data = fixture()
                data[3]["artifacts"][1]["workflow_run"][field] = value
                with self.assertRaises(VerificationError):
                    build_binding(*data)

    def test_current_contract_requires_the_archunit_step(self):
        data = fixture()
        del data[1][1][3]["steps"][1]
        with self.assertRaises(VerificationError):
            build_binding(*data)
        binding = build_binding(identity(requires_archunit_report=False), *data[1:])
        self.assertFalse(binding["shards"][3]["producer_job"]["requires_archunit_report"])


if __name__ == "__main__":
    unittest.main()
