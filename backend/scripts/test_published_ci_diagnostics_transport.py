from email.message import Message
from io import BytesIO
import unittest
from urllib.error import HTTPError

from published_ci_diagnostics_transport import GitHubReadTransport, parse_upload_step_log
from verify_published_ci_diagnostics import VerificationError


REPO = "Mannschaft2026/mannschaft"
TOKEN = "test-token-not-for-storage"
SIGNED = "https://productionresultssa18.blob.core.windows.net/log/one?sig=test-signature"
NAME = "backend-runtime-diag-pr-manual-shard-7-attempt-1"
DIGEST = "a" * 64
RECEIPT_LINES = (
    f"SHA256 digest of uploaded artifact is {DIGEST}",
    f"Artifact {NAME} successfully finalized. Artifact ID 15448996778",
    f"Artifact {NAME} has been successfully uploaded! Final size is 56021 bytes. Artifact ID is 15448996778",
)


class Response(BytesIO):
    def __init__(self, status, body=b"", headers=()):
        super().__init__(body)
        self.status = status
        self.headers = Message()
        for key, value in headers:
            self.headers[key] = value

    def getcode(self):
        return self.status


class FakeOpener:
    def __init__(self, *responses):
        self.responses = iter(responses)
        self.calls = []

    def open(self, request, timeout):
        self.calls.append((request, timeout))
        response = next(self.responses)
        if isinstance(response, Exception):
            raise response
        return response


class TransportTests(unittest.TestCase):
    def transport(self, *responses, **kwargs):
        opener = FakeOpener(*responses)
        return GitHubReadTransport(TOKEN, opener=opener, **kwargs), opener.calls

    def test_json_api_path_is_repository_scoped_and_uses_fixed_api_version(self):
        transport, calls = self.transport(Response(200, b'{"total_count":0,"jobs":[]}'))
        self.assertEqual(transport.attempt_jobs(REPO, 456, 2), {"total_count": 0, "jobs": []})
        request, _ = calls[0]
        self.assertEqual(request.full_url,
                         f"https://api.github.com/repos/{REPO}/actions/runs/456/attempts/2/jobs?per_page=100")
        self.assertEqual(request.get_header("Authorization"), f"Bearer {TOKEN}")
        self.assertEqual(request.get_header("X-github-api-version"), "2026-03-10")

    def test_accepts_stateless_installation_tokens_without_reformatting(self):
        token = "ghs_1234_" + "a" * 72 + "." + "b" * 280 + "." + "c" * 180
        opener = FakeOpener(Response(302, headers=[("Location", SIGNED)]), Response(200, b"step"))
        transport = GitHubReadTransport(token, opener=opener)
        self.assertEqual(transport.step_log(REPO, 123, 11), b"step")
        self.assertEqual(opener.calls[0][0].get_header("Authorization"), f"Bearer {token}")
        self.assertIsNone(opener.calls[1][0].get_header("Authorization"))

    def test_rejects_missing_tokens_and_invalid_bearer_characters(self):
        for token in (None, "", "a b", "a\t", "a\r\nb", "ａ", "a=b"):
            with self.subTest(token=token):
                opener = FakeOpener()
                with self.assertRaisesRegex(VerificationError, "GitHub 認証情報が不正"):
                    GitHubReadTransport(token, opener=opener)
                self.assertEqual(opener.calls, [])

    def test_selected_step_uses_one_redirect_and_storage_get_has_no_api_credentials(self):
        transport, calls = self.transport(Response(302, headers=[("Location", SIGNED)]), Response(200, b"step"))
        self.assertEqual(transport.step_log(REPO, 123, 11), b"step")
        api_request, storage_request = [request for request, _ in calls]
        self.assertTrue(api_request.full_url.endswith("/actions/jobs/123/steps/11/logs"))
        self.assertEqual(storage_request.full_url, SIGNED)
        headers = {name.lower() for name, _ in storage_request.header_items()}
        self.assertTrue({"authorization", "cookie", "referer", "x-github-api-version"}.isdisjoint(headers))
        self.assertEqual(storage_request.get_method(), "GET")

    def test_urllib_redirect_exception_keeps_only_the_location_for_the_second_get(self):
        headers = Message()
        headers["Location"] = SIGNED
        redirect = HTTPError("https://api.github.com/", 302, "Found", headers, BytesIO())
        transport, calls = self.transport(redirect, Response(200, b"log"))
        self.assertEqual(transport.step_log(REPO, 123, 11), b"log")
        self.assertIsNone(calls[1][0].get_header("Authorization"))

    def test_direct_200_and_preceding_redirect_are_not_step_proof(self):
        for code in (200, 301, 307, 403, 404):
            with self.subTest(code=code):
                transport, calls = self.transport(Response(code, b"ignored", [("Location", SIGNED)]))
                with self.assertRaises(VerificationError):
                    transport.step_log(REPO, 123, 11)
                self.assertEqual(len(calls), 1)

    def test_invalid_redirects_never_reach_storage(self):
        for headers in (
            [],
            [("Location", SIGNED), ("Location", SIGNED)],
            [("Location", SIGNED.replace("https:", "http:"))],
            [("Location", "//productionresultssa18.blob.core.windows.net/?key=x")],
            [("Location", SIGNED.replace("productionresultssa18", "unknown"))],
            [("Location", SIGNED.replace(".blob.core.windows.net", ".blob.core.windows.net.bad.example"))],
            [("Location", SIGNED.replace("https://", "https://user:secret@"))],
            [("Location", SIGNED.replace(".net/", ".net:443/"))],
            [("Location", SIGNED + "#extra")],
        ):
            with self.subTest(headers=headers):
                transport, calls = self.transport(Response(302, headers=headers))
                with self.assertRaises(VerificationError):
                    transport.step_log(REPO, 123, 11)
                self.assertEqual(len(calls), 1)

    def test_storage_redirect_is_never_followed_and_zip_uses_selected_id(self):
        transport, calls = self.transport(Response(302, headers=[("Location", SIGNED)]),
                                          Response(302, headers=[("Location", SIGNED)]))
        with self.assertRaises(VerificationError):
            transport.artifact_zip(REPO, 15448996778)
        self.assertTrue(calls[0][0].full_url.endswith("/actions/artifacts/15448996778/zip"))
        self.assertEqual(len(calls), 2)

    def test_size_ceiling_applies_with_or_without_a_declared_length(self):
        for headers, payload in (
            ([("Content-Length", "65537")], b"small"),
            ([("Content-Length", "9")], b"small"),
            ([("Content-Length", "5"), ("Content-Length", "5")], b"small"),
            ([("Content-Encoding", "gzip")], b"small"),
            ([], b"x" * 65537),
        ):
            with self.subTest(headers=headers):
                transport, _ = self.transport(Response(302, headers=[("Location", SIGNED)]),
                                              Response(200, payload, headers))
                with self.assertRaises(VerificationError):
                    transport.step_log(REPO, 123, 11)

    def test_deadline_is_shared_across_calls_and_storage(self):
        now = [10]
        transport, calls = self.transport(Response(200, b"{}"), budget_seconds=2, clock=lambda: now[0])
        transport.run(REPO, 456)
        self.assertEqual(calls[0][1], 2)
        now[0] = 12
        with self.assertRaisesRegex(VerificationError, "時間上限"):
            transport.artifact_zip(REPO, 123)
        self.assertEqual(len(calls), 1)

    def test_errors_omit_body_signed_url_and_token(self):
        for item in (Response(403, f"{TOKEN} {SIGNED}".encode()), OSError(f"{TOKEN} {SIGNED}")):
            with self.subTest(error_type=type(item)):
                transport, _ = self.transport(item)
                with self.assertRaises(VerificationError) as error:
                    transport.run(REPO, 456)
                self.assertNotIn(TOKEN, str(error.exception))
                self.assertNotIn(SIGNED, str(error.exception))

    def test_bad_path_inputs_cannot_reach_api(self):
        transport, calls = self.transport()
        for repo, artifact_id in (("x/..", 1), ("x/y/z", 2), (REPO, True), (REPO, -1)):
            with self.assertRaises(VerificationError):
                transport.artifact_zip(repo, artifact_id)
        self.assertEqual(calls, [])


class UploadLogTests(unittest.TestCase):
    def test_extracts_native_receipt_from_plain_or_timestamped_step_log(self):
        for prefix in ("", "2026-12-01T03:16:27.7770218Z "):
            payload = "\r\n".join(prefix + line for line in RECEIPT_LINES).encode()
            receipt = parse_upload_step_log(142350429743, 11, payload)
            self.assertEqual(receipt, (142350429743, 11, NAME, 15448996778, 56021, f"sha256:{DIGEST}"))

    def test_rejects_warning_partial_duplicate_out_of_order_and_inconsistent_receipts(self):
        for lines in (
            ("Warning: No files were found",),
            RECEIPT_LINES[:-1],
            RECEIPT_LINES + RECEIPT_LINES,
            RECEIPT_LINES[::-1],
            (RECEIPT_LINES[0], RECEIPT_LINES[1].replace(NAME, "other"), RECEIPT_LINES[2]),
            (RECEIPT_LINES[0], RECEIPT_LINES[1].replace("15448996778", "15448996779"), RECEIPT_LINES[2]),
            (RECEIPT_LINES[0], RECEIPT_LINES[1], RECEIPT_LINES[2].replace("56021", "4194305")),
        ):
            with self.subTest(lines=lines), self.assertRaises(VerificationError):
                parse_upload_step_log(142350429743, 11, "\n".join(lines).encode())


if __name__ == "__main__":
    unittest.main()
