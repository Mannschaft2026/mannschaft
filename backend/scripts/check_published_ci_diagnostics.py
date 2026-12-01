"""信頼済み Backend CI ゲートから、対象 run の公開診断を検証する。"""

import json
import os
from pathlib import Path
import re
import sys
from typing import NamedTuple

from collect_published_ci_diagnostics import (
    MAX_JOBS_PER_ATTEMPT,
    RunIdentity,
    build_binding,
    index_jobs,
    inspect_job,
    inspect_job_steps,
)
from published_ci_diagnostics_transport import GitHubReadTransport, parse_upload_step_log
from verify_published_ci_diagnostics import (
    MAX_ARTIFACT_RECORDS,
    MAX_INPUT_BYTES,
    REPO_PATTERN,
    SHA_PATTERN,
    SHARD_COUNT,
    VerificationError,
    exact_int,
    is_positive_int,
    read_bounded,
    require,
    strict_json,
    verify,
)


WORKFLOW = ".github/workflows/backend-ci.yml"
PAGE_SIZE = 100


class EventContext(NamedTuple):
    run: RunIdentity
    trigger: str
    head_repository_id: int


def environment_id(environment, key):
    value = environment.get(key)
    require(isinstance(value, str) and re.fullmatch(r"[1-9][0-9]{0,18}", value), f"{key} が不正")
    value = int(value)
    require(is_positive_int(value), f"{key} が不正")
    return value


def object_field(obj, key):
    value = obj.get(key) if isinstance(obj, dict) else None
    require(isinstance(value, dict), f"GitHub の {key} が欠落または不正")
    return value


def verify_repository(obj, repository, repository_id):
    require(obj.get("full_name") == repository and exact_int(obj.get("id"), repository_id),
            "GitHub の repository が信頼済み識別子と不一致")


def event_context(environment, event):
    repository = environment.get("GITHUB_REPOSITORY")
    require(isinstance(repository, str) and REPO_PATTERN.fullmatch(repository), "GITHUB_REPOSITORY が不正")
    repository_id = environment_id(environment, "GITHUB_REPOSITORY_ID")
    run_id = environment_id(environment, "GITHUB_RUN_ID")
    attempt = environment_id(environment, "GITHUB_RUN_ATTEMPT")
    verify_repository(object_field(event, "repository"), repository, repository_id)

    workflow_ref = environment.get("GITHUB_WORKFLOW_REF")
    require(isinstance(workflow_ref, str) and workflow_ref.startswith(f"{repository}/{WORKFLOW}@refs/"),
            "GITHUB_WORKFLOW_REF が Backend CI と不一致")
    event_name = environment.get("GITHUB_EVENT_NAME")
    require(event_name in ("pull_request", "merge_group", "workflow_dispatch"), "Backend CI の起動イベントが不正")
    head_sha = environment.get("GITHUB_SHA")
    require(isinstance(head_sha, str) and SHA_PATTERN.fullmatch(head_sha), "GITHUB_SHA が不正")
    head_repo_id = repository_id
    pr_number = None
    if event_name == "pull_request":
        pr = object_field(event, "pull_request")
        pr_number = event.get("number")
        require(is_positive_int(pr_number) and exact_int(pr.get("number"), pr_number), "pull request 番号が不正")
        base = object_field(pr, "base")
        require(base.get("ref") == "main", "pull request の対象が main と不一致")
        verify_repository(object_field(base, "repo"), repository, repository_id)
        head = object_field(pr, "head")
        # GitHub REST の PR head SHA は runner の合成 merge SHA と異なる。
        head_sha = head.get("sha")
        head_repo_id = object_field(head, "repo").get("id")
        require(isinstance(head_sha, str) and SHA_PATTERN.fullmatch(head_sha) and is_positive_int(head_repo_id),
                "pull request の head が不正")
    if event_name == "merge_group":
        group = object_field(event, "merge_group")
        require(event.get("action") == "checks_requested" and group.get("head_sha") == head_sha
                and group.get("base_ref") == "refs/heads/main", "merge group の head または対象が不一致")
    return EventContext(RunIdentity(repository, repository_id, run_id, head_sha, attempt, pr_number, True),
                        event_name, head_repo_id)


def verify_run_summary(context, summary):
    run = context.run
    require(isinstance(summary, dict) and exact_int(summary.get("id"), run.run_id)
            and exact_int(summary.get("run_attempt"), run.run_attempt) and summary.get("head_sha") == run.head_sha
            and summary.get("event") == context.trigger and summary.get("path") == WORKFLOW,
            "Workflow Runs API の run/head/attempt/event/workflow が不一致")
    verify_repository(object_field(summary, "repository"), run.repository, run.repository_id)
    head_repo = object_field(summary, "head_repository")
    require(exact_int(head_repo.get("id"), context.head_repository_id), "Workflow Runs API の head repository が不一致")


def attempt_jobs(api, run, attempt):
    page = api.attempt_jobs(run.repository, run.run_id, attempt)
    jobs = page.get("jobs") if isinstance(page, dict) else None
    require(isinstance(jobs, list) and len(jobs) <= MAX_JOBS_PER_ATTEMPT
            and exact_int(page.get("total_count"), len(jobs)), "Jobs API の一覧が不完全")
    return jobs, index_jobs(jobs)


def read_job_receipt(api, run, shard, job, attempt, receipts):
    job_id = job["id"]
    try:
        ordinal = inspect_job_steps(run, shard, job, attempt)
        if job_id not in receipts:
            data = api.step_log(run.repository, job_id, ordinal)
            receipts[job_id] = parse_upload_step_log(job_id, ordinal, data)
        _, _, producer_attempt = inspect_job(run, shard, job, attempt, receipts)
    except VerificationError as error:
        raise VerificationError(f"shard {shard}, job {job_id}, queried attempt {attempt}: {error}") from None
    return producer_attempt


def read_metadata(api, run):
    artifacts = []
    total = None
    maximum_pages = (MAX_ARTIFACT_RECORDS + PAGE_SIZE - 1) // PAGE_SIZE
    for number in range(1, maximum_pages + 1):
        page = api.artifact_page(run.repository, run.run_id, number)
        count = page.get("total_count") if isinstance(page, dict) else None
        require(is_positive_int(count) and SHARD_COUNT <= count <= MAX_ARTIFACT_RECORDS,
                "Artifact API の total_count が不正")
        if total is None:
            total = count
        records = page.get("artifacts")
        require(count == total and isinstance(records, list) and len(records) == min(PAGE_SIZE, total - len(artifacts)),
                "Artifact API のページが欠落または変化")
        artifacts.extend(records)
        if len(artifacts) == total:
            return {"repository": run.repository, "artifacts": artifacts}
    raise VerificationError("Artifact API のページ数が検証上限を超過")


def check_run(context, api):
    run = context.run
    verify_run_summary(context, api.run(run.repository, run.run_id))
    rows, current = attempt_jobs(api, run, run.run_attempt)
    require(len(current) == SHARD_COUNT, "最新 Jobs API の shard が欠落")
    jobs_by_attempt = {run.run_attempt: rows}
    old_indexes, receipts = {}, {}
    for shard, job in sorted(current.items()):
        original_attempt = read_job_receipt(api, run, shard, job, run.run_attempt, receipts)
        if original_attempt == run.run_attempt:
            continue
        if original_attempt not in jobs_by_attempt:
            jobs_by_attempt[original_attempt], old_indexes[original_attempt] = attempt_jobs(api, run, original_attempt)
        original = old_indexes[original_attempt].get(shard)
        require(original is not None, f"shard {shard} の producer job が欠落")
        read_job_receipt(api, run, shard, original, original_attempt, receipts)
    metadata = read_metadata(api, run)
    binding = build_binding(run, jobs_by_attempt, receipts, metadata)
    shards = verify(binding, metadata, lambda artifact_id: api.artifact_zip(run.repository, artifact_id))
    return {"repository": run.repository, "run_id": run.run_id, "head_sha": run.head_sha,
            "run_attempt": run.run_attempt, "shards": shards}


def main():
    context = None
    try:
        path = os.environ.get("GITHUB_EVENT_PATH")
        require(path, "GITHUB_EVENT_PATH が欠落")
        context = event_context(os.environ, strict_json(read_bounded(Path(path), MAX_INPUT_BYTES), "GitHub event"))
        receipt = check_run(context, GitHubReadTransport(os.environ.get("GITHUB_TOKEN")))
    except VerificationError as error:
        prefix = "公開診断の検証失敗"
        if context is not None:
            run = context.run
            prefix += f" ({run.repository}, run {run.run_id}, head {run.head_sha}, attempt {run.run_attempt})"
        print(f"{prefix}: {error}", file=sys.stderr)
        return 1
    except OSError:
        print("公開診断の検証失敗: GitHub event を読み込めない", file=sys.stderr)
        return 1
    print(json.dumps(receipt, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
