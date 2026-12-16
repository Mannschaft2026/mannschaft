"""CI が公開した診断 ZIP を、信頼済みの対応表と別途取得した metadata で検証する。

--binding は schema_version=1、repository/repository_id/run_id/head_sha/run_attempt、
pull_request_number（PR が無ければ null）、shards の JSON オブジェクト。
各 shard は shard/current_job/producer_job/artifact_id を持つ。各 job は
id/name/repository_id/run_id/head_sha/run_attempt/status/conclusion を持ち、
producer_job は実際の Test・upload の test_conclusion/upload_conclusion と、
適用する producer 契約の requires_archunit_report (bool) も持つ。
現行 workflow での report は必須。生成前の過去 workflow に限り false とする。
継承 job は呼び出し元が確認し、現在の投影または同一 ID の旧 job とその producer を明示する。

--metadata は repository と、GitHub から取得した artifacts の配列を含む JSON。
--archives には選定された <artifact_id>.zip を置く。この検証器はメタデータから
公開元 job を推測せず、ネットワークへのアクセスや ZIP の展開先への書き込みを行わない。
"""

import argparse
from datetime import datetime, timezone
import hashlib
import io
import json
import os
from pathlib import Path
import re
import stat
import sys
from typing import NamedTuple
import zipfile
import zlib

SHARD_COUNT = 8
MAX_ARTIFACT_RECORDS = 256
MAX_INPUT_BYTES = 256 * 1024
MAX_ZIP_BYTES = 4 * 1024 * 1024
MAX_MEMBER_BYTES = 2 * 1024 * 1024
MAX_TOTAL_BYTES = 12 * 1024 * 1024

WORKER_MONITOR_SHARDS = frozenset({0, 3, 5})
AUXILIARY_LOGS = {
    "case-intervals.log",
    "context-progress.log",
    "mfa-intervals.log",
    "mfa-resources.log",
}
REQUIRED_MEMBERS = AUXILIARY_LOGS | {
    "class-progress.log", "task-state.log", "result.json",
    "command-exit-code", "started-at-epoch",
}
BINDING_KEYS = {
    "schema_version", "repository", "repository_id", "run_id", "head_sha",
    "run_attempt", "pull_request_number", "shards",
}
JOB_KEYS = {
    "id", "name", "repository_id", "run_id", "head_sha", "run_attempt", "status", "conclusion",
}
PRODUCER_KEYS = JOB_KEYS | {"test_conclusion", "upload_conclusion", "requires_archunit_report"}
RESULT_KEYS = {
    "testStepExitCode", "commandExitCode", "shellExitCode", "completed", "cacheHit",
    "testStepOutcome", "startedAtEpoch", "finishedAtEpoch", "finalizedAtEpoch",
    "jobLimitMinutes", "testStepLimitMinutes", "artifactRecoveryGuaranteed",
}
TEST_TASKS = {
    ":test", ":archTest", ":archUnitTest", ":archUnitFreezeStoreIntegrityTest", ":archSelfTest",
}
REPO_PATTERN = re.compile(r"[a-zA-Z0-9_.-]{1,100}/[a-zA-Z0-9_.-]{1,100}")
SHA_PATTERN = re.compile(r"[a-f0-9]{40}")
STAMP = r"(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z)"
TASK_STATE_PATTERN = re.compile(
    STAMP + r" \[ci-test-task-state\] task=(:\S+) skipped=(true|false) "
    r"skipMessage=(null|[A-Z-]+) upToDate=(true|false) noSource=(true|false) failed=(true|false)"
)
CLASS_EVENT_PATTERN = re.compile(
    STAMP + r" \[ci-class-(start|end)\] task=(:\S+) class=(\S+)"
    r"(?: elapsedMs=(\d+) result=(SUCCESS|FAILURE|SKIPPED))?"
)
AUXILIARY_LOG_PATTERNS = {
    "case-intervals.log": re.compile(
        STAMP + r" \[ci-case-(?:start|end)\] task=:\S+ class=\S+ startEpochMillis=\d+"
        r"(?: endEpochMillis=\d+ result=(?:SUCCESS|FAILURE|SKIPPED))?"
    ),
    "context-progress.log": re.compile(
        STAMP + r" (?:\[ci-ctx\] jvm=\S+ seq=\d+ class=\S+ key=[0-9a-f]{12}"
        r" event=(?:load|hit|reload|error) loadMs=\d+ cacheSize=-?\d+(?: error=\S+)?"
        r"|\[ci-ctx-orderer\] classes=\d+ fallback=\d+ ms=\d+)"
    ),
    "mfa-intervals.log": re.compile(
        STAMP + r" \[mfa-latency\] pathKind=(?:all-mismatch|last-match)"
        r" startEpochMillis=\d+ endEpochMillis=\d+ elapsedMillis=\d+ pid=\d+"
    ),
    "mfa-resources.log": re.compile(
        STAMP + r" \[mfa-resources\] pathKind=(?:all-mismatch|last-match)"
        r" startEpochMillis=\d+ endEpochMillis=\d+ pid=\d+"
        r" threadCpuNanos=(?:-1|\d+) gcCount=(?:-1|\d+) gcTimeMillis=(?:-1|\d+)"
    ),
}


class VerificationError(ValueError):
    """診断本文や入力由来文字列を含まない検証エラー。"""


class TaskState(NamedTuple):
    observed_at: tuple[int, int]
    skipped: bool
    skip_message: str
    up_to_date: bool
    no_source: bool
    failed: bool


def require(condition, reason):
    if not condition:
        raise VerificationError(reason)


def is_positive_int(value):
    # bool は int のサブクラスなので、識別子・件数としては受け付けない。
    return type(value) is int and 0 < value < 2**63


def has_keys(value, keys):
    return isinstance(value, dict) and value.keys() == keys


def exact_int(value, expected):
    return type(value) is int and value == expected


def strict_json(payload, label):
    def unique_object(pairs):
        result = dict(pairs)
        if len(result) != len(pairs):
            raise ValueError("duplicate")
        return result

    def reject_constant(_):
        raise ValueError("nonfinite")

    try:
        return json.loads(
            payload.decode("utf-8"),
            object_pairs_hook=unique_object,
            parse_constant=reject_constant,
        )
    except (ValueError, RecursionError):
        raise VerificationError(f"{label} の JSON が不正") from None


def expected_jobs(binding):
    require(has_keys(binding, BINDING_KEYS), "binding の形式が不正")
    require(exact_int(binding["schema_version"], 1), "binding の schema_version が不正")
    repo = binding["repository"]
    head = binding["head_sha"]
    require(isinstance(repo, str) and REPO_PATTERN.fullmatch(repo), "repository が不正")
    require(isinstance(head, str) and SHA_PATTERN.fullmatch(head), "head_sha が不正")
    require(all(is_positive_int(binding[key]) for key in ("repository_id", "run_id", "run_attempt")),
            "run の識別子が不正")
    pr = binding["pull_request_number"]
    require(pr is None or is_positive_int(pr), "pull_request_number が不正")
    shards = binding["shards"]
    require(isinstance(shards, list) and len(shards) == SHARD_COUNT, "shard 件数が不正")

    by_shard, artifact_ids, job_owners = {}, set(), {}
    for entry in shards:
        require(has_keys(entry, {"shard", "current_job", "producer_job", "artifact_id"}), "shard の形式が不正")
        shard = entry["shard"]
        require(type(shard) is int and 0 <= shard < SHARD_COUNT and shard not in by_shard,
                "shard の範囲外または重複")
        artifact_id = entry["artifact_id"]
        require(is_positive_int(artifact_id) and artifact_id not in artifact_ids, "artifact ID の不正または重複")
        artifact_ids.add(artifact_id)

        current, producer = entry["current_job"], entry["producer_job"]
        for job, keys in ((current, JOB_KEYS), (producer, PRODUCER_KEYS)):
            require(has_keys(job, keys), "job の形式が不正")
            require(is_positive_int(job["id"]) and is_positive_int(job["run_attempt"]), "job ID または attempt が不正")
            require(job["name"] == f"Test (shard {shard})", "job と shard が不一致")
            require(all(type(job[key]) is type(binding[key]) and job[key] == binding[key]
                        for key in ("repository_id", "run_id", "head_sha")), "job と run の識別子が不一致")
            require(job["status"] == "completed" and job["conclusion"] == "success", "job が成功していない")
            require(job_owners.setdefault(job["id"], shard) == shard, "job ID が別 shard で重複")
        current_attempt = current["run_attempt"]
        producer_attempt = producer["run_attempt"]
        require(producer_attempt <= current_attempt <= binding["run_attempt"], "job の attempt 順序が不正")
        same_origin_job = current_attempt == producer_attempt and current["id"] == producer["id"]
        if current_attempt < binding["run_attempt"] or current_attempt == producer_attempt:
            require(same_origin_job, "同一または旧 attempt の current job が producer と不一致")
        require(producer["test_conclusion"] == producer["upload_conclusion"] == "success",
                "producer の Test または upload が成功していない")
        require(type(producer["requires_archunit_report"]) is bool, "producer の ArchUnit 報告契約が不正")
        by_shard[shard] = entry
    return by_shard


def artifact_inventory(metadata, repository):
    require(has_keys(metadata, {"repository", "artifacts"}), "artifact metadata の形式が不正")
    require(metadata["repository"] == repository, "artifact metadata の repository が不一致")
    artifacts = metadata["artifacts"]
    require(isinstance(artifacts, list) and SHARD_COUNT <= len(artifacts) <= MAX_ARTIFACT_RECORDS,
            "artifact metadata の件数が不正")
    by_id = {}
    for artifact in artifacts:
        require(isinstance(artifact, dict) and is_positive_int(artifact.get("id")), "artifact metadata の ID が不正")
        artifact_id = artifact["id"]
        require(artifact_id not in by_id, "artifact metadata の ID が重複")
        by_id[artifact_id] = artifact
    return by_id


def same_artifact_run(binding, artifact):
    run = artifact.get("workflow_run")
    return (isinstance(run, dict)
            and exact_int(run.get("id"), binding["run_id"])
            and exact_int(run.get("repository_id"), binding["repository_id"])
            and run.get("head_sha") == binding["head_sha"])


def selected_metadata(binding, entry, inventory):
    artifact = inventory.get(entry["artifact_id"])
    require(isinstance(artifact, dict), "選定済み artifact metadata が欠落")
    require(same_artifact_run(binding, artifact), "artifact と repository/run/head が不一致")

    producer_attempt = entry["producer_job"]["run_attempt"]
    pr = binding["pull_request_number"] or "manual"
    expected = f"backend-runtime-diag-pr-{pr}-shard-{entry['shard']}-attempt-{producer_attempt}"
    require(artifact.get("name") == expected, "artifact 名と選定済み producer の shard/attempt が不一致")
    require(sum(record.get("name") == expected and same_artifact_run(binding, record)
                for record in inventory.values()) == 1, "同じ shard と producer 世代に artifact が重複")
    require(artifact.get("expired") is False, "artifact が期限切れまたは expiry が不明")
    size = artifact.get("size_in_bytes")
    require(is_positive_int(size) and size <= MAX_ZIP_BYTES, "artifact ZIP サイズが不正")
    digest = artifact.get("digest")
    require(isinstance(digest, str) and re.fullmatch(r"sha256:[a-f0-9]{64}", digest), "artifact digest が不正")
    return size, digest


def read_archive(payload, size, digest, shard, requires_archunit_report):
    require(isinstance(payload, bytes) and len(payload) == size, "artifact ZIP サイズが metadata と不一致")
    require("sha256:" + hashlib.sha256(payload).hexdigest() == digest, "artifact ZIP digest が不一致")
    required = REQUIRED_MEMBERS | ({"worker-resources.log"} if shard in WORKER_MONITOR_SHARDS else set())
    allowed = required | {"archunit-execution.json"}
    if requires_archunit_report:
        required.add("archunit-execution.json")
    files = {}
    try:
        with zipfile.ZipFile(io.BytesIO(payload)) as archive:
            entries = archive.infolist()
            require(len(required) <= len(entries) <= len(allowed), "診断 ZIP のファイル件数が不正")
            require(sum(entry.file_size for entry in entries) <= MAX_TOTAL_BYTES, "診断 ZIP の展開合計が上限超過")
            for entry in entries:
                name = entry.filename
                require(entry.orig_filename == name and name in allowed and name not in files,
                        "診断 ZIP に未知・不正パス・重複ファイル")
                mode = stat.S_IFMT(entry.external_attr >> 16)
                require(mode in (0, stat.S_IFREG) and not entry.external_attr & 0x10
                        and not entry.flag_bits & 1 and entry.compress_type in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED),
                        "診断 ZIP に未対応のファイル種別または圧縮")
                require(0 <= entry.file_size <= MAX_MEMBER_BYTES, "診断 ZIP のファイルサイズが上限超過")
                with archive.open(entry) as member:
                    data = member.read(MAX_MEMBER_BYTES + 1)
                require(len(data) == entry.file_size, "診断 ZIP に切断されたファイル")
                files[name] = data
    except (OSError, EOFError, zipfile.BadZipFile, RuntimeError, zlib.error, UnicodeError):
        raise VerificationError("診断 ZIP の構造または内容が不正") from None
    require(required <= files.keys(), "診断 ZIP に必須ファイルが欠落")
    return files


def log_lines(payload, label):
    try:
        content = payload.decode("utf-8")
    except UnicodeError:
        raise VerificationError(f"{label} の文字コードが不正") from None
    require(not content or content.endswith("\n"), f"{label} に行終端がない")
    require(all(character not in content for character in "\x00\r"), f"{label} に不正な文字")
    return content[:-1].split("\n") if content else []


def log_instant(raw_time):
    whole, _, fraction = raw_time[:-1].partition(".")
    try:
        seconds = int(datetime.fromisoformat(whole).replace(tzinfo=timezone.utc).timestamp())
    except (ValueError, OverflowError):
        raise VerificationError("診断ログの UTC 時刻が不正") from None
    # Java Instant の末尾桁を保持する。datetime のマイクロ秒丸めで逆順を見逃さない。
    return seconds, int(fraction.ljust(9, "0"))


def task_states(files):
    states = {}
    for line in log_lines(files["task-state.log"], "task-state.log"):
        match = TASK_STATE_PATTERN.fullmatch(line)
        require(match is not None, "task-state.log の行形式が不正")
        raw_time, task, skipped, message, up_to_date, no_source, failed = match.groups()
        require(task in TEST_TASKS and task not in states, "task-state.log に未知または重複の task")
        states[task] = TaskState(log_instant(raw_time), skipped == "true", message,
                                 up_to_date == "true", no_source == "true", failed == "true")
    require(":test" in states, "task-state.log に :test の終端が欠落")
    return states


def class_events(files, cache_hit, states, started, finished):
    seen = set()
    active = {}
    test_success = 0
    for line in log_lines(files["class-progress.log"], "class-progress.log"):
        match = CLASS_EVENT_PATTERN.fullmatch(line)
        require(match is not None, "class-progress.log の行形式が不正")
        raw_time, event, task, class_name, elapsed, result = match.groups()
        require(task in TEST_TASKS, "class-progress.log に未知の task")
        require(task in states, "class-progress.log に対応する task 終端が欠落")
        timestamp = log_instant(raw_time)
        require(started <= timestamp[0] <= finished and timestamp <= states[task].observed_at,
                "class-progress.log の時刻が実行窓または task 終端と不整合")
        key = (task, class_name)
        if event == "start":
            require(elapsed is None and key not in seen, "class-progress.log に不正または重複の開始")
            active[key] = timestamp
            seen.add(key)
        else:
            require(elapsed is not None and result != "FAILURE" and key in active
                    and timestamp >= active[key], "class-progress.log に失敗または不整合の終端")
            del active[key]
            test_success += task == ":test" and result == "SUCCESS"
    require(not active, "class-progress.log に未終了の class")
    if cache_hit:
        require(not any(task == ":test" for task, _ in seen), "cache hit に fresh な :test class 記録が混在")
    else:
        require(test_success > 0, "fresh :test の正常 class 記録が欠落")


def runtime_result(files, states):
    result = strict_json(files["result.json"], "result.json")
    require(has_keys(result, RESULT_KEYS), "result.json のフィールドが不正")
    require(result["testStepOutcome"] == "success"
            and exact_int(result["commandExitCode"], 0)
            and exact_int(result["shellExitCode"], 0)
            and result["artifactRecoveryGuaranteed"] is False
            and files["command-exit-code"] == b"0\n", "result.json またはコマンド終了記録が失敗")

    start, finished, finalized = (result[key] for key in ("startedAtEpoch", "finishedAtEpoch", "finalizedAtEpoch"))
    require(all(is_positive_int(value) for value in (start, finished, finalized))
            and start <= finished <= finalized and files["started-at-epoch"] == f"{start}\n".encode(),
            "診断時刻または開始マーカーが不整合")
    job_limit, test_limit = result["jobLimitMinutes"], result["testStepLimitMinutes"]
    require(all(value is None or is_positive_int(value) for value in (job_limit, test_limit))
            and (job_limit is None or test_limit is None or test_limit <= job_limit),
            "result.json の timeout 設定が不正")

    require(all(start <= state.observed_at[0] <= finished for state in states.values()),
            "task-state.log の時刻が実行窓と不整合")
    require(not any(state.failed for state in states.values()), "task-state.log に失敗の終端")
    terminal = states[":test"]
    require(not terminal.no_source, ":test が NO-SOURCE")
    is_cache = terminal.up_to_date or terminal.skip_message in ("FROM-CACHE", "UP-TO-DATE")
    require(result["cacheHit"] is is_cache and result["completed"] is (not is_cache),
            "result.json の fresh/cache と :test の終端が不一致")
    if is_cache:
        require(terminal.skip_message in ("null", "FROM-CACHE", "UP-TO-DATE") and result["testStepExitCode"] is None,
                "cache の :test 終端または exit 記録が不正")
    else:
        require(not terminal.skipped and terminal.skip_message == "null" and exact_int(result["testStepExitCode"], 0),
                "fresh の :test 終端または exit 記録が不正")
    return is_cache, start, finished


def check_archunit(payload):
    report = strict_json(payload, "archunit-execution.json")
    keys = {"status", "classes", "tests", "inventory"}
    require(has_keys(report, keys) and report["status"] == "success", "ArchUnit 実行報告が不正または非成功")
    inventory = report["inventory"]
    require(isinstance(inventory, dict) and bool(inventory)
            and all(re.fullmatch(r"[\w$.]+", name) and is_positive_int(count) for name, count in inventory.items())
            and exact_int(report["classes"], len(inventory))
            and exact_int(report["tests"], sum(inventory.values())), "ArchUnit 実行報告の inventory が不整合")


def verify(binding, metadata, archive_loader):
    """入力済みの各 artifact を検証し、shard 順の診断結果を返す。"""
    jobs = expected_jobs(binding)
    artifacts = artifact_inventory(metadata, binding["repository"])
    verified = []
    for shard in range(SHARD_COUNT):
        entry = jobs[shard]
        artifact_id = entry["artifact_id"]
        try:
            size, digest = selected_metadata(binding, entry, artifacts)
            try:
                payload = archive_loader(artifact_id)
            except (OSError, KeyError):
                raise VerificationError("選定済み artifact ZIP を取得できない") from None
            producer = entry["producer_job"]
            files = read_archive(payload, size, digest, shard, producer["requires_archunit_report"])
            states = task_states(files)
            cache_hit, started, finished = runtime_result(files, states)
            class_events(files, cache_hit, states, started, finished)
            for name, pattern in AUXILIARY_LOG_PATTERNS.items():
                for line in log_lines(files[name], name):
                    match = pattern.fullmatch(line)
                    require(match is not None, f"{name} の行形式が不正")
                    log_instant(match[1])
            if "worker-resources.log" in files:
                # 監視出力は自由形式で、起動直後の終了では空にもなる。inventory と上限、デコードだけ検査する。
                log_lines(files["worker-resources.log"], "worker-resources.log")
            if "archunit-execution.json" in files:
                check_archunit(files["archunit-execution.json"])
        except VerificationError as exc:
            raise VerificationError(f"shard {shard}: {exc}") from None
        verified.append({
            "shard": shard,
            "current_job_id": entry["current_job"]["id"],
            "current_job_attempt": entry["current_job"]["run_attempt"],
            "producer_job_id": entry["producer_job"]["id"],
            "producer_attempt": entry["producer_job"]["run_attempt"],
            "artifact_id": artifact_id,
            "mode": "cache" if cache_hit else "fresh",
        })
    return verified


def read_bounded(path, maximum):
    require(stat.S_ISREG(path.lstat().st_mode), "入力は通常ファイルであること")
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    fd = os.open(path, flags)
    with os.fdopen(fd, "rb") as stream:
        info = os.fstat(stream.fileno())
        require(stat.S_ISREG(info.st_mode), "入力は通常ファイルであること")
        require(info.st_size <= maximum, "入力サイズが上限超過")
        data = stream.read(maximum + 1)
    require(len(data) <= maximum, "入力サイズが上限超過")
    return data


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--binding", required=True, type=Path)
    parser.add_argument("--metadata", required=True, type=Path)
    parser.add_argument("--archives", required=True, type=Path)
    args = parser.parse_args(argv)
    try:
        binding = strict_json(read_bounded(args.binding, MAX_INPUT_BYTES), "binding")
        metadata = strict_json(read_bounded(args.metadata, MAX_INPUT_BYTES), "metadata")
        shards = verify(binding, metadata, lambda artifact_id: read_bounded(
            args.archives / f"{artifact_id}.zip", MAX_ZIP_BYTES
        ))
    except VerificationError as exc:
        print(f"公開診断の検証失敗: {exc}", file=sys.stderr)
        return 1
    except OSError:
        print("公開診断の検証失敗: 入力ファイルを読めない", file=sys.stderr)
        return 1
    print(json.dumps({
        "repository": binding["repository"],
        "run_id": binding["run_id"],
        "head_sha": binding["head_sha"],
        "run_attempt": binding["run_attempt"],
        "shards": shards,
    }, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
