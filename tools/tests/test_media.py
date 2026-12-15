import json
import os
import tempfile
import unittest
from unittest import mock

from hermes_mcp.common import ToolError
from hermes_mcp.media import HttpResponse, Media, TOOLS, validate

ARK_KEY = "ark-secret-key-123456"
ALI_KEY = "ali-secret-key-987654"
ARK_TASK = "cgt-20260414114820-task1"
ALI_TASK = "af6efbc0-4bef-4194-8246-task1"
VIDEO_URL = "https://media.example.com/videos/out.mp4?Expires=1776225000&Signature=abc"
FTYP = (24).to_bytes(4, "big") + b"ftyp" + b"isom" + (0).to_bytes(4, "big") + b"isom" + b"mp41"
VIDEO_BYTES = FTYP + b"mdat-payload"


def make_env(download_dir=None, allowed=None, **overrides):
    env = {
        "HERMES_MEDIA_ARK_API_KEY": ARK_KEY,
        "HERMES_MEDIA_ALIYUN_API_KEY": ALI_KEY,
        "HERMES_MEDIA_ALLOWED_TASKS": allowed or f"ark:{ARK_TASK},aliyun:{ALI_TASK}",
    }
    if download_dir is not None:
        env["HERMES_MEDIA_DOWNLOAD_DIR"] = str(download_dir)
    env.update(overrides)
    return env


def json_response(payload, status=200, headers=None):
    merged = {"content-type": "application/json", **(headers or {})}
    return HttpResponse(status, merged, json.dumps(payload).encode("utf-8"))


def ark(status="succeeded", task_id=ARK_TASK, **extra):
    payload = {
        "id": task_id,
        "model": "doubao-seedance-2-5-260628",
        "status": status,
        "created_at": 1776138520,
        "updated_at": 1776139219,
        "duration": 5,
        "output_format": "mp4",
        "error": None,
    }
    if status == "succeeded":
        payload["content"] = {"video_url": VIDEO_URL}
    if status == "failed":
        payload["error"] = {"code": "InternalError", "message": "failed detail"}
    payload.update(extra)
    return payload


def ali(status="SUCCEEDED", task_id=ALI_TASK, **extra):
    output = {
        "task_id": task_id,
        "task_status": status,
        "submit_time": "2025-09-25 11:07:28.590",
        "end_time": "2025-09-25 11:17:11.650",
    }
    if status == "SUCCEEDED":
        output["video_url"] = VIDEO_URL
    if status == "FAILED":
        output.update(code="InvalidParameter", message="failed detail")
    payload = {
        "request_id": "req-1",
        "output": output,
        "usage": {"output_video_duration": 10, "duration": 10, "video_count": 1},
    }
    payload.update(extra)
    return payload


class FakeClock:
    def __init__(self):
        self.now = 1000.0
        self.sleeps = []

    def __call__(self):
        return self.now

    def sleep(self, seconds):
        self.sleeps.append(seconds)
        self.now += seconds


class FakeTransport:
    """合成 HTTP 适配层：只记录请求并返回预设响应，绝不连接真实网络。"""

    def __init__(self, *responses):
        self.responses = list(responses)
        self.calls = []

    def __call__(self, method, url, *, headers, body, timeout_ms, max_bytes, sink=None):
        self.calls.append(
            {
                "method": method,
                "url": url,
                "headers": dict(headers),
                "body": body,
                "timeout_ms": timeout_ms,
                "max_bytes": max_bytes,
            }
        )
        if method != "GET" or body is not None:
            raise AssertionError("媒体工具只允许只读 GET")
        if not self.responses:
            raise AssertionError("unexpected extra HTTP request: " + url)
        item = self.responses.pop(0)
        if callable(item):
            return item(
                method, url, headers=headers, body=body, timeout_ms=timeout_ms, max_bytes=max_bytes, sink=sink
            )
        if isinstance(item, BaseException):
            raise item
        return item


class MediaTestCase(unittest.TestCase):
    def setUp(self):
        for name, target in (
            ("socket.create_connection", "测试禁止真实网络连接"),
            ("socket.getaddrinfo", "测试禁止真实 DNS 解析"),
        ):
            patcher = mock.patch(name, side_effect=AssertionError(target))
            patcher.start()
            self.addCleanup(patcher.stop)

    def make_media(self, transport, env=None, clock=None):
        clock = clock or FakeClock()
        return Media(
            env=make_env() if env is None else env, transport=transport, clock=clock, sleep=clock.sleep
        ), clock

    def assert_error(self, code, fn, *args):
        with self.assertRaises(ToolError) as ctx:
            fn(*args)
        err = ctx.exception
        self.assertEqual(err.code, code)
        self.assertEqual(err.effect, "none")
        return err

    def assert_no_secret(self, value, *secrets):
        text = value if isinstance(value, str) else json.dumps(value, ensure_ascii=False, default=str)
        for secret in secrets:
            self.assertNotIn(secret, text)


class ToolTests(MediaTestCase):
    def test_tools_and_validation(self):
        self.assertEqual(set(TOOLS), {"get_media_result", "resume_media"})
        for description, schema in TOOLS.values():
            self.assertIn("视频", description)
            self.assertEqual(schema["type"], "object")
            self.assertIs(schema["additionalProperties"], False)
            self.assertEqual(schema["required"], ["provider", "task_id"])
        self.assertEqual(
            TOOLS["get_media_result"][1]["properties"]["provider"],
            {"type": "string", "enum": ["ark", "aliyun"]},
        )
        resume = TOOLS["resume_media"][1]["properties"]
        self.assertEqual(resume["timeout_ms"], {"type": "integer", "minimum": 1, "maximum": 1_800_000})
        self.assertEqual(resume["poll_interval_ms"], {"type": "integer", "minimum": 1, "maximum": 300_000})

        valid = [
            (
                "get_media_result",
                {"provider": "ark", "task_id": ARK_TASK},
                {"provider": "ark", "task_id": ARK_TASK, "download": False},
            ),
            (
                "resume_media",
                {"provider": "aliyun", "task_id": ALI_TASK, "model": "wan2.7-t2v-2026-06-12"},
                {
                    "provider": "aliyun",
                    "task_id": ALI_TASK,
                    "model": "wan2.7-t2v-2026-06-12",
                    "download": True,
                    "timeout_ms": 120_000,
                    "poll_interval_ms": 5_000,
                },
            ),
        ]
        for name, args, expected in valid:
            self.assertEqual(validate(name, args), expected)

        invalid = [
            ("unknown", {"provider": "ark", "task_id": ARK_TASK}, "UNKNOWN_TOOL"),
            ("get_media_result", [], "INVALID_ARGUMENT"),
            ("get_media_result", {"provider": "ark"}, "INVALID_ARGUMENT"),
            ("get_media_result", {"provider": "other", "task_id": ARK_TASK}, "INVALID_ARGUMENT"),
            ("get_media_result", {"provider": "ark", "task_id": "../other"}, "INVALID_ARGUMENT"),
            ("get_media_result", {"provider": "ark", "task_id": "a/b"}, "INVALID_ARGUMENT"),
            ("get_media_result", {"provider": "ark", "task_id": "-bad"}, "INVALID_ARGUMENT"),
            (
                "get_media_result",
                {"provider": "ark", "task_id": ARK_TASK, "download": "true"},
                "INVALID_ARGUMENT",
            ),
            ("get_media_result", {"provider": "ark", "task_id": ARK_TASK, "extra": 1}, "INVALID_ARGUMENT"),
            (
                "get_media_result",
                {"provider": "ark", "task_id": ARK_TASK, "model": "../x"},
                "INVALID_ARGUMENT",
            ),
            (
                "resume_media",
                {"provider": "ark", "task_id": ARK_TASK, "timeout_ms": True},
                "INVALID_ARGUMENT",
            ),
            ("resume_media", {"provider": "ark", "task_id": ARK_TASK, "timeout_ms": 0}, "INVALID_ARGUMENT"),
            (
                "resume_media",
                {"provider": "ark", "task_id": ARK_TASK, "poll_interval_ms": 0},
                "INVALID_ARGUMENT",
            ),
            (
                "resume_media",
                {"provider": "ark", "task_id": ARK_TASK, "timeout_ms": 1_800_001},
                "INVALID_ARGUMENT",
            ),
        ]
        for name, args, code in invalid:
            with self.subTest(name=name, code=code, args=args):
                err = self.assert_error(code, validate, name, args)
                self.assert_no_secret(str(err), ARK_KEY, ALI_KEY)

    def test_nonascii_digit_config_rejected_cleanly(self):
        # int() 对非 ASCII 数字（²）与超长数字串（Python 3.11+ 全局位数限制）
        # 都会抛 ValueError；配置解析必须返回 UNAVAILABLE/none，不能让异常逃逸。
        with tempfile.TemporaryDirectory() as tmp:
            for value in ("²", "3" * 5000):
                with self.subTest(value=value[:8]):
                    env = make_env(
                        download_dir=tmp, **{"HERMES_MEDIA_MAX_DOWNLOAD_BYTES": value}
                    )
                    media, _ = self.make_media(FakeTransport(), env=env)
                    self.assert_error(
                        "UNAVAILABLE",
                        media.call,
                        "get_media_result",
                        {"provider": "ark", "task_id": ARK_TASK, "download": True},
                    )

    def test_no_arg_constructor_fails_closed(self):
        with mock.patch.dict(os.environ, {}, clear=True):
            err = self.assert_error(
                "UNAVAILABLE", Media().call, "get_media_result", {"provider": "ark", "task_id": ARK_TASK}
            )
            self.assert_no_secret(str(err), ARK_KEY, ALI_KEY)


class QueryTests(MediaTestCase):
    def test_provider_query_path_auth_and_result(self):
        cases = [
            (
                "ark",
                ARK_TASK,
                ARK_KEY,
                ark(),
                "https://ark.cn-beijing.volces.com/api/v3/contents/generations/tasks/" + ARK_TASK,
                {
                    "provider": "ark",
                    "task_id": ARK_TASK,
                    "model": "doubao-seedance-2-5-260628",
                    "status": "completed",
                    "created_at": "2026-04-14T03:48:40Z",
                    "updated_at": "2026-04-14T04:00:19Z",
                    "files": [
                        {"type": "video", "url": VIDEO_URL, "mime_type": "video/mp4", "duration_ms": 5000}
                    ],
                },
                None,
            ),
            (
                "aliyun",
                ALI_TASK,
                ALI_KEY,
                ali(),
                "https://dashscope.aliyuncs.com/api/v1/tasks/" + ALI_TASK,
                {
                    "provider": "aliyun",
                    "task_id": ALI_TASK,
                    "status": "completed",
                    "created_at": "2025-09-25T11:07:28.590",
                    "updated_at": "2025-09-25T11:17:11.650",
                    "files": [
                        {"type": "video", "url": VIDEO_URL, "mime_type": "video/mp4", "duration_ms": 10000}
                    ],
                },
                "wan2.7-t2v-2026-06-12",
            ),
        ]
        for provider, task_id, key, payload, url, expected, model in cases:
            with self.subTest(provider=provider):
                transport = FakeTransport(json_response(payload))
                media, _ = self.make_media(transport)
                args = {"provider": provider, "task_id": task_id}
                if model:
                    args["model"] = model
                    expected = {**expected, "model": model}
                data, extra = media.call("get_media_result", args)
                self.assertIsNone(extra)
                self.assertEqual(data, expected)
                call = transport.calls[0]
                self.assertEqual((call["method"], call["url"]), ("GET", url))
                self.assertEqual(call["headers"]["Authorization"], "Bearer " + key)
                self.assertEqual(call["headers"]["Accept-Encoding"], "identity")
                self.assertEqual(call["timeout_ms"], 30_000)
                self.assertEqual(call["max_bytes"], 1024 * 1024)
                self.assert_no_secret(data, ARK_KEY, ALI_KEY)

    def test_status_mapping_and_failure_redaction(self):
        ark_map = {
            "queued": "queued",
            "running": "running",
            "cancelled": "cancelled",
            "expired": "expired",
            "succeeded": "completed",
            "failed": "failed",
        }
        ali_map = {
            "PENDING": "queued",
            "RUNNING": "running",
            "CANCELED": "cancelled",
            "FAILED": "failed",
            "UNKNOWN": "unknown",
            "SUCCEEDED": "completed",
        }
        cases = [("ark", ARK_TASK, raw, norm, ark(raw)) for raw, norm in ark_map.items()]
        cases += [("aliyun", ALI_TASK, raw, norm, ali(raw)) for raw, norm in ali_map.items()]
        for provider, task_id, raw, normalized, payload in cases:
            with self.subTest(provider=provider, status=raw):
                secret = ARK_KEY if provider == "ark" else ALI_KEY
                if normalized == "failed":
                    if provider == "ark":
                        payload["error"] = {
                            "code": "InternalError",
                            "message": f"bad {secret} https://leak.example/x Bearer token",
                        }
                    else:
                        payload["output"]["message"] = f"bad {secret} https://leak.example/x Bearer token"
                transport = FakeTransport(json_response(payload))
                media, _ = self.make_media(transport)
                data, _ = media.call("get_media_result", {"provider": provider, "task_id": task_id})
                self.assertEqual(data["status"], normalized)
                if normalized == "failed":
                    self.assertEqual(
                        data["failure"]["code"], "InternalError" if provider == "ark" else "InvalidParameter"
                    )
                    self.assert_no_secret(data["failure"]["message"], secret, "https://", "token")
                else:
                    self.assertNotIn("failure", data)

    def test_response_rejections(self):
        bad_payload = ark()
        bad_payload["content"] = {}
        cases = [
            ("ark", json_response(ark(task_id="other-task")), {}, "PROVIDER_ERROR", 1),
            ("ark", json_response(ark(status="future-state")), {}, "PROVIDER_ERROR", 1),
            ("ark", json_response(bad_payload), {}, "PROVIDER_ERROR", 1),
            ("ark", json_response(ark(error={"code": "Bad"})), {}, "PROVIDER_ERROR", 1),
            (
                "ark",
                json_response(ark(model="other-model")),
                {"model": "doubao-seedance-2-5-260628"},
                "PERMISSION_DENIED",
                1,
            ),
            ("aliyun", json_response(ali(task_id="other-task")), {}, "PROVIDER_ERROR", 1),
            ("aliyun", json_response(ali(status="NEW_STATE")), {}, "PROVIDER_ERROR", 1),
            (
                "aliyun",
                json_response({"code": "InvalidApiKey", "message": "secret"}),
                {},
                "PROVIDER_ERROR",
                1,
            ),
            (
                "ark",
                HttpResponse(200, {"content-type": "application/json"}, b"not-json"),
                {},
                "PROVIDER_ERROR",
                1,
            ),
            ("ark", json_response([1, 2]), {}, "PROVIDER_ERROR", 1),
            (
                "ark",
                HttpResponse(200, {"content-type": "application/json"}, b"{" + b"x" * (1024 * 1024) + b"}"),
                {},
                "TOO_LARGE",
                1,
            ),
            ("ark", TimeoutError("slow"), {}, "TIMEOUT", 1),
            ("ark", OSError("broken"), {}, "NETWORK_ERROR", 1),
        ]
        for provider, response, extra, code, calls in cases:
            with self.subTest(provider=provider, code=code, response=type(response).__name__):
                task_id = ARK_TASK if provider == "ark" else ALI_TASK
                transport = FakeTransport(response)
                media, _ = self.make_media(transport)
                err = self.assert_error(
                    code, media.call, "get_media_result", {"provider": provider, "task_id": task_id, **extra}
                )
                self.assert_no_secret(str(err), ARK_KEY, ALI_KEY, "secret")
                self.assertEqual(len(transport.calls), calls)

    def test_url_config_and_allowlist_security(self):
        unsafe = [
            "http://media.example.com/v.mp4",
            "https://127.0.0.1/v.mp4",
            "https://[::1]/v.mp4",
            "https://169.254.169.254/latest",
            "https://10.0.0.1/v.mp4",
            "https://localhost/v.mp4",
            "https://metadata/v.mp4",
            "https://user:pass@media.example.com/v.mp4",
            "https://media.example.com:444/v.mp4",
            "https://media.example.com/v.mp4#frag",
            "https://media.example.com/v.mp4\nx",
            "file:///etc/passwd",
            "https://media.example.com/v.mp4?token=" + ARK_KEY,
        ]
        for url in unsafe:
            with self.subTest(url=url[:80]):
                payload = ark()
                payload["content"]["video_url"] = url
                transport = FakeTransport(json_response(payload))
                media, _ = self.make_media(transport)
                err = self.assert_error(
                    "UNSAFE_URL", media.call, "get_media_result", {"provider": "ark", "task_id": ARK_TASK}
                )
                self.assert_no_secret(str(err), ARK_KEY, ALI_KEY)
                self.assertEqual(len(transport.calls), 1)

        base_env = make_env()
        no_allowed = {k: v for k, v in base_env.items() if k != "HERMES_MEDIA_ALLOWED_TASKS"}
        config_cases = [
            (no_allowed, {"provider": "ark", "task_id": ARK_TASK}, "UNAVAILABLE"),
            (make_env(allowed="bad-format"), {"provider": "ark", "task_id": ARK_TASK}, "UNAVAILABLE"),
            (
                make_env(allowed="ark:other-task"),
                {"provider": "ark", "task_id": ARK_TASK},
                "PERMISSION_DENIED",
            ),
            (
                make_env(allowed="aliyun:" + ARK_TASK),
                {"provider": "ark", "task_id": ARK_TASK},
                "PERMISSION_DENIED",
            ),
            (
                {**base_env, "HERMES_MEDIA_ARK_API_KEY": ""},
                {"provider": "ark", "task_id": ARK_TASK},
                "UNAVAILABLE",
            ),
            (
                make_env(HERMES_MEDIA_ARK_API_KEY="bad\nkey"),
                {"provider": "ark", "task_id": ARK_TASK},
                "UNAVAILABLE",
            ),
            (
                make_env(HERMES_MEDIA_ARK_BASE_URL="http://ark.cn-beijing.volces.com"),
                {"provider": "ark", "task_id": ARK_TASK},
                "UNAVAILABLE",
            ),
            (
                make_env(HERMES_MEDIA_ARK_BASE_URL="https://evil.example.com"),
                {"provider": "ark", "task_id": ARK_TASK},
                "UNAVAILABLE",
            ),
            (
                make_env(HERMES_MEDIA_ALIYUN_BASE_URL="https://dashscope.aliyuncs.com/path"),
                {"provider": "aliyun", "task_id": ALI_TASK},
                "UNAVAILABLE",
            ),
            (
                make_env(download_dir="relative/dir"),
                {"provider": "ark", "task_id": ARK_TASK, "download": True},
                "UNAVAILABLE",
            ),
        ]
        for env, args, code in config_cases:
            with self.subTest(code=code, args=args):
                transport = FakeTransport()
                media, _ = self.make_media(transport, env=env)
                self.assert_error(code, media.call, "get_media_result", args)
                self.assertEqual(transport.calls, [])

    def test_http_failures_do_not_leak_body(self):
        cases = [
            (json_response({"error": {"message": "secret-body"}}, status=401), "PROVIDER_ERROR"),
            (json_response({"error": {"message": "secret-body"}}, status=429), "PROVIDER_ERROR"),
            (json_response({"error": {"message": "secret-body"}}, status=500), "PROVIDER_ERROR"),
            (HttpResponse(302, {"location": "http://127.0.0.1/steal"}, b""), "UNSAFE_URL"),
            (
                json_response(
                    {"error": {"code": "OutputVideoSensitiveContentDetected", "message": "secret-body"}},
                    status=400,
                ),
                "PROVIDER_ERROR",
            ),
        ]
        for response, code in cases:
            with self.subTest(status=response.status, code=code):
                transport = FakeTransport(response)
                media, _ = self.make_media(transport)
                err = self.assert_error(
                    code, media.call, "get_media_result", {"provider": "ark", "task_id": ARK_TASK}
                )
                self.assertNotIn("secret-body", err.message)
                if response.status in (401, 429, 500, 400):
                    self.assertEqual((err.details or {}).get("http_status"), response.status)
                self.assertEqual(len(transport.calls), 1)


class DownloadTests(MediaTestCase):
    def test_download_streams_without_api_key_and_never_overwrites(self):
        with tempfile.TemporaryDirectory() as tmp:
            observed = {}

            def download(method, url, *, headers, body, timeout_ms, max_bytes, sink):
                observed.update(method=method, url=url, headers=dict(headers), body=body)
                for chunk in (VIDEO_BYTES[:5], VIDEO_BYTES[5:13], VIDEO_BYTES[13:19], VIDEO_BYTES[19:]):
                    sink(chunk)
                return HttpResponse(
                    200,
                    {"content-type": "video/mp4; codecs=avc1", "content-length": str(len(VIDEO_BYTES))},
                    b"",
                )

            transport = FakeTransport(json_response(ark()), download)
            media, _ = self.make_media(transport, env=make_env(download_dir=tmp))
            data, _ = media.call(
                "get_media_result", {"provider": "ark", "task_id": ARK_TASK, "download": True}
            )
            path = os.path.join(tmp, f"ark-{ARK_TASK}.mp4")
            self.assertEqual(
                data["files"],
                [
                    {
                        "type": "video",
                        "path": path,
                        "mime_type": "video/mp4",
                        "size": len(VIDEO_BYTES),
                        "duration_ms": 5000,
                    }
                ],
            )
            with open(path, "rb") as handle:
                self.assertEqual(handle.read(), VIDEO_BYTES)
            self.assertEqual(os.listdir(tmp), [f"ark-{ARK_TASK}.mp4"])
            self.assertEqual((observed["method"], observed["url"]), ("GET", VIDEO_URL))
            self.assertNotIn("Authorization", observed["headers"])
            self.assertEqual(observed["headers"]["Accept-Encoding"], "identity")
            self.assertTrue(all(call["method"] == "GET" for call in transport.calls))
            self.assert_no_secret(data, ARK_KEY, ALI_KEY)

            # 已存在目标不覆盖，也不再发起下载请求
            transport = FakeTransport(json_response(ark()))
            media, _ = self.make_media(transport, env=make_env(download_dir=tmp))
            self.assert_error(
                "STORAGE_ERROR",
                media.call,
                "get_media_result",
                {"provider": "ark", "task_id": ARK_TASK, "download": True},
            )
            with open(path, "rb") as handle:
                self.assertEqual(handle.read(), VIDEO_BYTES)
            self.assertEqual(len(transport.calls), 1)

    def test_nonascii_content_length_rejected_as_provider_error(self):
        # content-length 含非 ASCII 数字或超长数字串时，int() 会抛 ValueError
        # （Python 3.11+ 全局位数限制）；必须报 PROVIDER_ERROR/none，
        # 不能逃逸成 INTERNAL_ERROR/possible。
        for declared in ("²", "3" * 5000):
            with self.subTest(declared=declared[:8]):
                with tempfile.TemporaryDirectory() as tmp:

                    def download(method, url, *, headers, body, timeout_ms, max_bytes, sink):
                        sink(VIDEO_BYTES)
                        return HttpResponse(
                            200,
                            {"content-type": "video/mp4", "content-length": declared},
                            b"",
                        )

                    transport = FakeTransport(json_response(ark()), download)
                    media, _ = self.make_media(transport, env=make_env(download_dir=tmp))
                    self.assert_error(
                        "PROVIDER_ERROR",
                        media.call,
                        "get_media_result",
                        {"provider": "ark", "task_id": ARK_TASK, "download": True},
                    )
                    self.assertEqual(os.listdir(tmp), [])

    def test_query_transport_rejects_bad_content_length(self):
        # _HttpsTransport 解析供应商 content-length 时同样不能让 int() 的
        # ValueError（非 ASCII 数字或超长数字）逃逸。
        class FakeResponse:
            def __init__(self, declared: str):
                self.declared = declared
                self.status = 200

            def getheaders(self):
                return [("Content-Type", "application/json"), ("Content-Length", self.declared)]

            def read(self, _size=65536):
                return b""

        class FakeConnection:
            def __init__(self, *args, **kwargs):
                self.declared = kwargs["_declared"]

            def request(self, *args, **kwargs):
                pass

            def getresponse(self):
                return FakeResponse(self.declared)

            def close(self):
                pass

        url = "https://ark.cn-beijing.volces.com/api/v3/contents/generations/tasks/x"
        import hermes_mcp.media as media_module

        infos = [
            (
                media_module.socket.AF_INET,
                media_module.socket.SOCK_STREAM,
                6,
                "",
                ("93.184.216.34", 443),
            )
        ]
        for declared in ("²", "3" * 5000):
            with self.subTest(declared=declared[:8]):
                connection = mock.patch.object(
                    media_module,
                    "_PinnedHTTPSConnection",
                    lambda *args, **kwargs: FakeConnection(_declared=declared),
                )
                with connection, mock.patch.object(
                    media_module.socket, "getaddrinfo", return_value=infos
                ):
                    transport = media_module._HttpsTransport()
                    with self.assertRaises(ToolError) as ctx:
                        transport(
                            "GET",
                            url,
                            headers={},
                            body=None,
                            timeout_ms=1000,
                            max_bytes=1024,
                            sink=None,
                        )
                    self.assertEqual(ctx.exception.code, "PROVIDER_ERROR")
                    self.assertEqual(ctx.exception.effect, "none")

    def test_download_accepts_generic_binary_type_with_multi_chunk_ftyp(self):
        with tempfile.TemporaryDirectory() as tmp:

            def download(method, url, *, headers, body, timeout_ms, max_bytes, sink):
                sink(VIDEO_BYTES[:7])
                sink(VIDEO_BYTES[7:])
                return HttpResponse(200, {"content-type": "application/octet-stream"}, b"")

            transport = FakeTransport(json_response(ark()), download)
            media, _ = self.make_media(transport, env=make_env(download_dir=tmp))
            data, _ = media.call(
                "get_media_result", {"provider": "ark", "task_id": ARK_TASK, "download": True}
            )
            path = os.path.join(tmp, f"ark-{ARK_TASK}.mp4")
            self.assertEqual(data["files"][0]["path"], path)
            self.assertEqual(data["files"][0]["mime_type"], "video/mp4")
            self.assertEqual(data["files"][0]["size"], len(VIDEO_BYTES))
            with open(path, "rb") as handle:
                self.assertEqual(handle.read(), VIDEO_BYTES)

    def test_download_failure_cases_clean_partial_files(self):
        def redirect(method, url, **kw):
            kw["sink"](b"partial")
            return HttpResponse(302, {"location": "http://127.0.0.1/internal"}, b"")

        def forbidden(method, url, **kw):
            return HttpResponse(403, {}, b"denied")

        def declared_large(method, url, **kw):
            return HttpResponse(200, {"content-length": "100"}, b"")

        def stream_large(method, url, **kw):
            kw["sink"](b"123456")
            return HttpResponse(200, {}, b"")

        def empty(method, url, **kw):
            return HttpResponse(200, {"content-length": "0"}, b"")

        def network_partial(method, url, **kw):
            kw["sink"](b"abc")
            raise OSError("connection reset")

        def html_type(method, url, **kw):
            kw["sink"](b"<html>error page</html>")
            return HttpResponse(200, {"content-type": "text/html; charset=utf-8"}, b"")

        def html_body(method, url, **kw):
            kw["sink"](b"<html>error page</html>")
            return HttpResponse(200, {"content-type": "video/mp4"}, b"")

        def truncated_ftyp(method, url, **kw):
            kw["sink"](FTYP[:12])
            return HttpResponse(200, {"content-type": "video/mp4"}, b"")

        cases = [
            ("redirect", {}, redirect, "UNSAFE_URL", None),
            ("forbidden", {}, forbidden, "PROVIDER_ERROR", 403),
            ("declared_large", {"HERMES_MEDIA_MAX_DOWNLOAD_BYTES": "5"}, declared_large, "TOO_LARGE", None),
            ("stream_large", {"HERMES_MEDIA_MAX_DOWNLOAD_BYTES": "5"}, stream_large, "TOO_LARGE", None),
            ("empty", {}, empty, "PROVIDER_ERROR", None),
            ("network_partial", {}, network_partial, "NETWORK_ERROR", None),
            ("non_video_content_type", {}, html_type, "PROVIDER_ERROR", None),
            ("html_body_not_ftyp", {}, html_body, "PROVIDER_ERROR", None),
            ("truncated_ftyp", {}, truncated_ftyp, "PROVIDER_ERROR", None),
        ]
        for name, env_extra, handler, code, http_status in cases:
            with self.subTest(name=name):
                with tempfile.TemporaryDirectory() as tmp:
                    env = make_env(download_dir=tmp, **env_extra)
                    transport = FakeTransport(json_response(ark()), handler)
                    media, _ = self.make_media(transport, env=env)
                    err = self.assert_error(
                        code,
                        media.call,
                        "get_media_result",
                        {"provider": "ark", "task_id": ARK_TASK, "download": True},
                    )
                    if http_status is not None:
                        self.assertEqual((err.details or {}).get("http_status"), http_status)
                    self.assertEqual(os.listdir(tmp), [])
                    self.assertEqual(len(transport.calls), 2)

    def test_download_rejects_symlink_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            real_dir = os.path.join(tmp, "real")
            os.mkdir(real_dir)
            link_dir = os.path.join(tmp, "link")
            os.symlink(real_dir, link_dir)
            transport = FakeTransport(json_response(ark()))
            media, _ = self.make_media(transport, env=make_env(download_dir=link_dir))
            self.assert_error(
                "PERMISSION_DENIED",
                media.call,
                "get_media_result",
                {"provider": "ark", "task_id": ARK_TASK, "download": True},
            )
            self.assertEqual(os.listdir(real_dir), [])
            self.assertEqual(len(transport.calls), 1)


class ResumeTests(MediaTestCase):
    def test_poll_timeout_returns_last_status_without_writes(self):
        def running(method, url, **kw):
            return json_response(ark(status="running"))

        transport = FakeTransport(running, running, running, running)
        clock = FakeClock()
        media, _ = self.make_media(transport, clock=clock)
        data, _ = media.call(
            "resume_media",
            {
                "provider": "ark",
                "task_id": ARK_TASK,
                "timeout_ms": 100,
                "poll_interval_ms": 30,
                "download": False,
            },
        )
        self.assertEqual((data["status"], data["timed_out"], data["waited_ms"]), ("running", True, 100))
        self.assertEqual([call["timeout_ms"] for call in transport.calls], [100, 70, 40, 10])
        self.assertEqual(clock.sleeps, [0.03, 0.03, 0.03, 0.01])
        self.assertTrue(all(call["method"] == "GET" for call in transport.calls))

    def test_resume_completes_and_downloads_by_default(self):
        with tempfile.TemporaryDirectory() as tmp:

            def download(method, url, *, headers, body, timeout_ms, max_bytes, sink):
                sink(VIDEO_BYTES)
                return HttpResponse(200, {"content-type": "video/mp4"}, b"")

            clock = FakeClock()
            transport = FakeTransport(
                json_response(ark(status="queued")),
                json_response(ark(status="running")),
                json_response(ark()),
                download,
            )
            media, _ = self.make_media(transport, env=make_env(download_dir=tmp), clock=clock)
            data, _ = media.call(
                "resume_media",
                {"provider": "ark", "task_id": ARK_TASK, "timeout_ms": 1000, "poll_interval_ms": 50},
            )
            self.assertEqual(
                (data["status"], data["timed_out"], data["waited_ms"]), ("completed", False, 100)
            )
            self.assertEqual(data["files"][0]["path"], os.path.join(tmp, f"ark-{ARK_TASK}.mp4"))
            self.assertNotIn("url", data["files"][0])
            self.assertTrue(all(call["method"] == "GET" for call in transport.calls))
            self.assertNotIn("Authorization", transport.calls[-1]["headers"])

    def test_resume_terminal_table(self):
        cases = [
            ("ark", ARK_TASK, ark(status="cancelled"), "cancelled"),
            ("aliyun", ALI_TASK, ali(status="CANCELED"), "cancelled"),
            ("aliyun", ALI_TASK, ali(status="UNKNOWN"), "unknown"),
            ("aliyun", ALI_TASK, ali(status="FAILED"), "failed"),
        ]
        for provider, task_id, payload, expected in cases:
            with self.subTest(provider=provider, expected=expected):
                transport = FakeTransport(json_response(payload))
                media, _ = self.make_media(transport)
                data, _ = media.call(
                    "resume_media",
                    {"provider": provider, "task_id": task_id, "timeout_ms": 1000, "download": False},
                )
                self.assertEqual((data["status"], data["timed_out"], data["waited_ms"]), (expected, False, 0))
                self.assertEqual(len(transport.calls), 1)
                if expected == "failed":
                    self.assertIn("failure", data)

    def test_resume_query_timeout_at_and_before_deadline(self):
        clock = FakeClock()

        def slow_failure(method, url, **kw):
            clock.sleep(0.04)
            raise TimeoutError("provider slow")

        transport = FakeTransport(json_response(ark(status="running")), slow_failure)
        media, _ = self.make_media(transport, clock=clock)
        data, _ = media.call(
            "resume_media",
            {
                "provider": "ark",
                "task_id": ARK_TASK,
                "timeout_ms": 50,
                "poll_interval_ms": 10,
                "download": False,
            },
        )
        self.assertEqual((data["status"], data["timed_out"], data["waited_ms"]), ("running", True, 50))
        self.assertEqual(len(transport.calls), 2)

        transport = FakeTransport(TimeoutError("provider slow"))
        media, _ = self.make_media(transport)
        self.assert_error(
            "TIMEOUT",
            media.call,
            "resume_media",
            {
                "provider": "ark",
                "task_id": ARK_TASK,
                "timeout_ms": 50,
                "poll_interval_ms": 10,
                "download": False,
            },
        )


if __name__ == "__main__":
    unittest.main()
