"""GitHub REST の JSON、指定 step のログ、指定 artifact の ZIP を上限付きで取得する。"""

from http.client import HTTPException
import re
import time
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

from collect_published_ci_diagnostics import UploadReceipt
from verify_published_ci_diagnostics import (
    MAX_INPUT_BYTES,
    MAX_ZIP_BYTES,
    REPO_PATTERN,
    VerificationError,
    is_positive_int,
    require,
    strict_json,
)


API_ORIGIN = "https://api.github.com"
API_VERSION = "2026-03-10"
# RFC 6750 bearer syntax. GitHub installation tokens are opaque and can include JWT separators.
BEARER_TOKEN = re.compile(r"[A-Za-z0-9._~+/-]+=*")
MAX_STEP_LOG_BYTES = 64 * 1024
MAX_IO_SECONDS = 5
READ_BLOCK_BYTES = 32 * 1024
STORAGE_HOST = re.compile(r"productionresultssa[0-9]{1,4}\.blob\.core\.windows\.net")
LOG_TIME = r"(?:[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{1,9})?Z )?"
ARTIFACT_NAME = r"([a-z0-9-]{1,160})"
POSITIVE_NUMBER = r"([1-9][0-9]{0,18})"
DIGEST_LINE = re.compile(LOG_TIME + r"SHA256 digest of uploaded artifact is ([a-f0-9]{64})")
FINALIZED_LINE = re.compile(LOG_TIME + r"Artifact " + ARTIFACT_NAME + r" successfully finalized\. Artifact ID " + POSITIVE_NUMBER)
UPLOADED_LINE = re.compile(LOG_TIME + r"Artifact " + ARTIFACT_NAME + r" has been successfully uploaded! Final size is "
                           + POSITIVE_NUMBER + r" bytes\. Artifact ID is " + POSITIVE_NUMBER)


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def repository_path(repository, *ids):
    require(isinstance(repository, str) and REPO_PATTERN.fullmatch(repository)
            and not {".", ".."}.intersection(repository.split("/")), "GitHub repository が不正")
    require(all(is_positive_int(value) for value in ids), "GitHub 識別子が不正")
    return f"/repos/{repository}/actions"


def checked_location(headers):
    values = headers.get_all("Location", [])
    require(len(values) == 1, "GitHub 取得先の redirect が不正")
    location = values[0]
    require(len(location) <= 4096 and all("!" <= char <= "~" for char in location), "GitHub 取得先の redirect が不正")
    try:
        parts = urlsplit(location)
    except ValueError:
        raise VerificationError("GitHub 取得先の redirect が不正") from None
    require(parts.scheme == "https" and STORAGE_HOST.fullmatch(parts.netloc) and parts.path
            and parts.query and "#" not in location, "GitHub 取得先の redirect が許可範囲外")
    return location


class GitHubReadTransport:
    def __init__(self, token, *, budget_seconds=120, opener=None, clock=time.monotonic):
        require(isinstance(token, str) and BEARER_TOKEN.fullmatch(token), "GitHub 認証情報が不正")
        require(type(budget_seconds) in (int, float) and 0 < budget_seconds <= 300, "GitHub 取得の時間上限が不正")
        self._headers = {
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": API_VERSION,
            "Authorization": f"Bearer {token}",
        }
        self._opener = build_opener(NoRedirect()) if opener is None else opener
        self._clock = clock
        self._deadline = clock() + budget_seconds

    def _remaining(self):
        remaining = self._deadline - self._clock()
        require(remaining > 0, "GitHub 取得の時間上限を超過")
        return remaining

    def _open(self, url, headers):
        timeout = min(MAX_IO_SECONDS, self._remaining())
        try:
            return self._opener.open(Request(url, headers=headers, method="GET"), timeout=timeout)
        except HTTPError as response:
            return response
        except (OSError, HTTPException, ValueError):
            raise VerificationError("GitHub 取得の接続に失敗") from None

    def _read(self, response, limit):
        require(response.getcode() == 200, "GitHub 取得応答が HTTP 200 ではない")
        require(response.headers.get_all("Content-Encoding", []) in ([], ["identity"]), "GitHub 応答の圧縮が未対応")
        lengths = response.headers.get_all("Content-Length", [])
        require(len(lengths) <= 1 and (not lengths or re.fullmatch(r"[0-9]{1,19}", lengths[0])),
                "GitHub 応答の Content-Length が不正")
        expected = int(lengths[0]) if lengths else None
        require(expected is None or expected <= limit, "GitHub 応答のサイズ上限を超過")
        data = bytearray()
        while True:
            self._remaining()
            try:
                block = response.read1(min(READ_BLOCK_BYTES, limit + 1 - len(data)))
            except (OSError, HTTPException, ValueError):
                raise VerificationError("GitHub 応答の読み取りに失敗") from None
            self._remaining()
            if not block:
                break
            data.extend(block)
            require(len(data) <= limit, "GitHub 応答のサイズ上限を超過")
        require(expected is None or len(data) == expected, "GitHub 応答のサイズが Content-Length と不一致")
        return bytes(data)

    def _json(self, path):
        with self._open(API_ORIGIN + path, self._headers) as response:
            data = self._read(response, MAX_INPUT_BYTES)
        return strict_json(data, "GitHub API 応答")

    def _download(self, path, limit):
        with self._open(API_ORIGIN + path, self._headers) as response:
            require(response.getcode() == 302, "GitHub 取得先が HTTP 302 を返さなかった")
            destination = checked_location(response.headers)
        # 署名済み URL は別の無認証リクエストで取得する。2 回目の redirect は _read が拒否する。
        with self._open(destination, {}) as response:
            return self._read(response, limit)

    def run(self, repository, run_id):
        root = repository_path(repository, run_id)
        return self._json(f"{root}/runs/{run_id}")

    def attempt_jobs(self, repository, run_id, attempt):
        root = repository_path(repository, run_id, attempt)
        return self._json(f"{root}/runs/{run_id}/attempts/{attempt}/jobs?per_page=100")

    def artifact_page(self, repository, run_id, page):
        root = repository_path(repository, run_id, page)
        return self._json(f"{root}/runs/{run_id}/artifacts?per_page=100&page={page}")

    def step_log(self, repository, job_id, step_number):
        root = repository_path(repository, job_id, step_number)
        return self._download(f"{root}/jobs/{job_id}/steps/{step_number}/logs", MAX_STEP_LOG_BYTES)

    def artifact_zip(self, repository, artifact_id):
        root = repository_path(repository, artifact_id)
        return self._download(f"{root}/artifacts/{artifact_id}/zip", MAX_ZIP_BYTES)


def parse_upload_step_log(job_id, step_number, payload):
    """個別 step API から取得した upload action のログから receipt を抽出する。"""
    require(is_positive_int(job_id) and is_positive_int(step_number), "upload step の識別子が不正")
    require(isinstance(payload, bytes) and 0 < len(payload) <= MAX_STEP_LOG_BYTES, "upload step log のサイズが不正")
    try:
        lines = payload.decode("utf-8").split("\n")
    except UnicodeError:
        raise VerificationError("upload step log の文字コードが不正") from None
    records = []
    for line in lines:
        line = line.removesuffix("\r")
        for pattern in (DIGEST_LINE, FINALIZED_LINE, UPLOADED_LINE):
            match = pattern.fullmatch(line)
            if match is not None:
                records.append(match)
                require(len(records) <= 3, "upload step log の receipt が重複")
                break
    require([record.re for record in records] == [DIGEST_LINE, FINALIZED_LINE, UPLOADED_LINE],
            "upload step log の receipt が欠落または順序不正")
    digest, finalized, uploaded = records
    name, size_text, id_text = uploaded.groups()
    require(finalized.groups() == (name, id_text), "upload step log の artifact 名または ID が不一致")
    artifact_id, size = int(id_text), int(size_text)
    require(is_positive_int(artifact_id) and 0 < size <= MAX_ZIP_BYTES, "upload step log の ID またはサイズが不正")
    return UploadReceipt(job_id, step_number, name, artifact_id, size, "sha256:" + digest[1])
