"""GitHub の公開診断の対応表を生成する純粋処理。

呼び出し元は、信頼済みのイベントと Workflow Runs API を照合した RunIdentity、
同じ repository/run の attempt 別 Jobs API ジョブ一覧、独立取得した artifact metadata、
該当ジョブの診断 upload step から出たと確認できる UploadReceipt を渡す。
名前・時刻・連結ジョブログの任意の行から upload の由来を認定する機能は持たない。
ZIP 取得と内容検査は、得られた対応表を使って別途行う。
"""

import re
from typing import NamedTuple

from verify_published_ci_diagnostics import (
    REPO_PATTERN,
    SHA_PATTERN,
    SHARD_COUNT,
    artifact_inventory,
    expected_jobs,
    is_positive_int,
    require,
    selected_metadata,
)


MAX_JOBS_PER_ATTEMPT = 100
MAX_STEPS_PER_JOB = 64
SHARD_PREFIX = "Test (shard "
ARCHUNIT_STEP = "各runnerの全ArchUnit実行inventoryを検証"
UPLOAD_STEP = "全shardのクラス進捗とJVM診断をアップロード"


class RunIdentity(NamedTuple):
    repository: str
    repository_id: int
    run_id: int
    head_sha: str
    run_attempt: int
    pull_request_number: int | None
    requires_archunit_report: bool


class UploadReceipt(NamedTuple):
    job_id: int
    step_number: int
    name: str
    artifact_id: int
    size: int
    digest: str


def index_jobs(rows):
    require(isinstance(rows, list) and len(rows) <= MAX_JOBS_PER_ATTEMPT, "Jobs API の件数が不正")
    shard_names = {f"{SHARD_PREFIX}{shard})": shard for shard in range(SHARD_COUNT)}
    result, ids = {}, set()
    for job in rows:
        require(isinstance(job, dict) and is_positive_int(job.get("id")) and isinstance(job.get("name"), str),
                "Jobs API の job ID または名前が不正")
        require(job["id"] not in ids, "Jobs API の job ID が重複")
        ids.add(job["id"])
        if not job["name"].startswith(SHARD_PREFIX):
            continue
        shard = shard_names.get(job["name"])
        require(shard is not None and shard not in result, "Jobs API の shard が範囲外または重複")
        result[shard] = job
    return result


def inspect_job_steps(run, shard, job, queried_attempt):
    require(job.get("head_sha") == run.head_sha and type(job.get("run_id")) is int and job["run_id"] == run.run_id,
            "Jobs API の job と run/head が不一致")
    attempt = job.get("run_attempt")
    require(is_positive_int(attempt) and attempt <= queried_attempt, "Jobs API の job attempt が不正")
    require(job.get("status") == "completed" and job.get("conclusion") == "success", "job が成功していない")

    steps = job.get("steps")
    require(isinstance(steps, list) and len(steps) <= MAX_STEPS_PER_JOB, "Jobs API の step 件数が不正")
    numbers = set()
    relevant = {}
    test = f"Run tests (shard {shard} / {SHARD_COUNT})"
    expected = (test, ARCHUNIT_STEP, UPLOAD_STEP) if run.requires_archunit_report else (test, UPLOAD_STEP)
    for step in steps:
        require(isinstance(step, dict) and is_positive_int(step.get("number")) and isinstance(step.get("name"), str),
                "Jobs API の step が不正")
        number, name = step["number"], step["name"]
        require(number not in numbers, "Jobs API の step number が重複")
        numbers.add(number)
        if name in expected:
            require(name not in relevant, "診断 producer の step 名が重複")
            require(step.get("status") == "completed" and step.get("conclusion") == "success",
                    "診断 producer の step が成功していない")
            relevant[name] = number
    require(relevant.keys() == set(expected), "診断 producer の step が欠落")
    step_order = [relevant[name] for name in expected]
    require(step_order == sorted(step_order), "診断 producer の step 順序が不正")
    return relevant[UPLOAD_STEP]


def inspect_job(run, shard, job, queried_attempt, receipts):
    upload_step = inspect_job_steps(run, shard, job, queried_attempt)
    receipt = receipts.get(job["id"])
    require(isinstance(receipt, UploadReceipt) and is_positive_int(receipt.job_id) and receipt.job_id == job["id"]
            and is_positive_int(receipt.step_number) and receipt.step_number == upload_step
            and isinstance(receipt.name, str) and is_positive_int(receipt.artifact_id) and is_positive_int(receipt.size)
            and isinstance(receipt.digest, str), "診断 upload step の証拠が欠落または不正")
    pr = run.pull_request_number if run.pull_request_number is not None else "manual"
    prefix = f"backend-runtime-diag-pr-{pr}-shard-{shard}-attempt-"
    match = re.fullmatch(re.escape(prefix) + r"([1-9][0-9]{0,18})", receipt.name)
    require(match is not None, "診断 upload step の artifact 名が対象外")
    producer_attempt = int(match[1])
    require(producer_attempt <= job["run_attempt"], "診断 upload step の producer attempt が不正")

    normalized = {key: job[key] for key in ("id", "name", "run_id", "head_sha", "run_attempt", "status", "conclusion")}
    normalized["repository_id"] = run.repository_id
    return normalized, receipt, producer_attempt


def build_binding(run, jobs_by_attempt, step_receipts, metadata):
    require(isinstance(run, RunIdentity) and isinstance(run.repository, str) and REPO_PATTERN.fullmatch(run.repository)
            and isinstance(run.head_sha, str) and SHA_PATTERN.fullmatch(run.head_sha)
            and all(is_positive_int(value) for value in (run.repository_id, run.run_id, run.run_attempt))
            and (run.pull_request_number is None or is_positive_int(run.pull_request_number))
            and type(run.requires_archunit_report) is bool, "信頼済み run の識別子が不正")
    require(isinstance(jobs_by_attempt, dict) and len(jobs_by_attempt) <= SHARD_COUNT + 1
            and all(is_positive_int(key) and key <= run.run_attempt for key in jobs_by_attempt), "Jobs API の attempt 集合が不正")
    require(isinstance(step_receipts, dict) and len(step_receipts) <= SHARD_COUNT * 2, "upload step 証拠の件数が不正")
    job_indexes = {attempt: index_jobs(rows) for attempt, rows in jobs_by_attempt.items()}
    current_jobs = job_indexes.get(run.run_attempt, {})
    require(len(current_jobs) == SHARD_COUNT, "最新 Jobs API の shard が欠落")
    inventory = artifact_inventory(metadata, run.repository)
    binding = {"schema_version": 1, "shards": []}
    binding.update({key: value for key, value in run._asdict().items() if key != "requires_archunit_report"})
    for shard in range(SHARD_COUNT):
        current, receipt, attempt = inspect_job(run, shard, current_jobs[shard], run.run_attempt, step_receipts)
        producer = current.copy()
        if attempt != run.run_attempt:
            original = job_indexes.get(attempt, {}).get(shard)
            require(original is not None, f"shard {shard} の producer job が欠落")
            producer, original_receipt, original_attempt = inspect_job(run, shard, original, attempt, step_receipts)
            # REST が別 ID の latest projection を返す場合も元の成功 upload の値で照合する。
            require(original_attempt == producer["run_attempt"] == attempt and original_receipt[1:] == receipt[1:],
                    f"shard {shard} の producer と最新 upload 証拠が不一致")
        producer.update(test_conclusion="success", upload_conclusion="success",
                        requires_archunit_report=run.requires_archunit_report)
        entry = {"shard": shard, "current_job": current, "producer_job": producer, "artifact_id": receipt.artifact_id}
        size, digest = selected_metadata(binding, entry, inventory)
        require((size, digest) == (receipt.size, receipt.digest), f"shard {shard} の upload と artifact metadata が不一致")
        binding["shards"].append(entry)
    expected_jobs(binding)
    return binding
