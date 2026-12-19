#!/usr/bin/env python3
"""可复现的离线模型源测速探针（仅 Python 标准库，不引入依赖）。

行为：
- 对 sources.json 中每个模型 × 源并发发起一次真实 HTTPS GET；
- 固定带 `Range: bytes=0-<max_bytes-1>`，单次最多接收 max_bytes（默认 8 MiB）；
- 每个请求最多持续 duration 秒（默认 5 秒），超时主动断开；
- 支持直连（不读取环境代理）或显式 HTTP 代理（127.0.0.1:7897）；
- 记录重定向链、响应头、Range/Content-Range、声明大小、首字节时间、
  吞吐量、实际接收字节数、与本地完整文件前缀的 SHA-256 一致性、失败原因；
- 输出自动脱敏：URL 去掉查询参数/片段/用户信息，响应头只保留协议与校验白名单，
  不记录会话状态、鉴权信息、临时签名、请求追踪标识或本机路径；
- 不下载完整文件，不写模型文件。

用法示例：
  python3 tooling/offline_sources/probe.py --out evidence/direct.json
  python3 tooling/offline_sources/probe.py --proxy http://127.0.0.1:7897 \
      --only-sources hf_official --out evidence/proxy_hf_official.json
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import http.client
import json
import os
import re
import socket
import ssl
import sys
import threading
import time
from pathlib import Path
from urllib.parse import unquote, urljoin, urlsplit, urlunsplit

MIB = 1024 * 1024
MAX_ALLOWED_BYTES = 8 * MIB
REDIRECT_STATUSES = {301, 302, 303, 307, 308}
MAX_REDIRECTS = 5
CHUNK_SIZE = 65536
CONFIG_PATH = Path(__file__).with_name("sources.json")

# 只保留证明协议行为、Range、大小与内容校验所需的响应头。
# 其余会话状态、鉴权、CDN 临时签名、请求追踪标识与缓存节点信息一律不落盘。
ALLOWED_RESPONSE_HEADERS = frozenset(
    {
        "accept-ranges",
        "content-encoding",
        "content-length",
        "content-range",
        "content-type",
        "etag",
        "last-modified",
        "location",
        "server",
        "x-linked-etag",
        "x-linked-size",
        "x-repo-commit",
        "x-xet-hash",
    }
)
SANITIZATION_NOTE = (
    "URL 已去除查询参数、片段与用户信息；响应头仅保留协议/校验白名单；"
    "不包含会话状态、鉴权信息、临时签名、请求追踪标识或本机路径"
)


def sanitize_url(value: str | None) -> str | None:
    """去掉 URL 的查询串、片段与用户信息，只保留定位资源所需部分。"""
    if not value:
        return None
    parts = urlsplit(value)
    netloc = parts.netloc.rsplit("@", 1)[-1]
    return urlunsplit((parts.scheme, netloc, parts.path, "", ""))


def sanitize_proxy(proxy: str | None) -> str | None:
    """输出代理地址时去掉可能存在的用户信息与查询串。"""
    return sanitize_url(proxy) if proxy else None


URL_PATTERN = re.compile(r"https?://[^\s\"'<>]+")


def sanitize_text(text: str | None) -> str | None:
    """对失败原因等自由文本中的 URL 去查询串，防止异常消息泄露签名。"""
    if not text:
        return text
    return URL_PATTERN.sub(lambda m: sanitize_url(m.group(0)) or "", text)


def sanitize_headers(headers: dict[str, str]) -> dict[str, str]:
    """按白名单过滤响应头并脱敏其中的 URL。"""
    out: dict[str, str] = {}
    for key, value in headers.items():
        lk = key.lower()
        if lk not in ALLOWED_RESPONSE_HEADERS:
            continue
        if lk == "location":
            value = sanitize_url(value) or ""
        out[lk] = value
    return out


def select_headers(message) -> dict[str, str]:
    """把 http.client 响应头转成小写键字典，按白名单脱敏后返回。"""
    raw: dict[str, str] = {}
    for key, value in message.items():
        lk = key.lower()
        if lk not in ALLOWED_RESPONSE_HEADERS:
            continue
        if lk in raw:
            raw[lk] = raw[lk] + ", " + value
        else:
            raw[lk] = value
    return sanitize_headers(raw)


def parse_content_range_total(value: str | None) -> int | None:
    if not value:
        return None
    m = re.search(r"/(\d+)\s*$", value)
    return int(m.group(1)) if m else None


def header_value(headers: dict[str, str], name: str) -> str | None:
    return headers.get(name.lower())


def normalize_etag(value: str | None) -> str | None:
    if not value:
        return None
    value = value.strip()
    if value.startswith("W/"):
        value = value[2:]
    return value.strip('"').lower()


def find_declared_total(headers: dict[str, str]) -> tuple[int | None, str | None]:
    """从最终响应头提取文件总大小（Content-Range 优先，其次 x-linked-size）。"""
    total = parse_content_range_total(header_value(headers, "content-range"))
    if total is not None:
        return total, "content-range"
    linked = header_value(headers, "x-linked-size")
    if linked and linked.isdigit():
        return int(linked), "x-linked-size"
    return None, None


def open_connection(host: str, port: int, timeout: float, proxy: str | None):
    context = ssl.create_default_context()
    if proxy:
        parsed = urlsplit(proxy)
        if parsed.scheme != "http" or not parsed.hostname:
            raise ValueError(
                f"仅支持 http://host:port 形式的代理: {sanitize_proxy(proxy)}"
            )
        tunnel_headers = {}
        if parsed.username:
            credentials = f"{unquote(parsed.username)}:{unquote(parsed.password or '')}"
            token = base64.b64encode(credentials.encode()).decode()
            tunnel_headers["Proxy-Authorization"] = f"Basic {token}"
        conn = http.client.HTTPSConnection(
            parsed.hostname, parsed.port or 8080, timeout=timeout, context=context
        )
        conn.set_tunnel(host, port, headers=tunnel_headers or None)
        return conn
    return http.client.HTTPSConnection(host, port, timeout=timeout, context=context)


def fetch_one(job: dict, duration: float, max_bytes: int, proxy: str | None) -> dict:
    model = job["model"]
    source = job["source"]
    url_initial = source["url"]
    local_info = job["local_info"]
    range_header = f"bytes=0-{max_bytes - 1}"

    start_wall = time.time()
    start_mono = time.monotonic()
    deadline = start_mono + duration

    url_current = url_initial
    hops: list[dict] = []
    final: dict | None = None
    body = bytearray()
    first_byte_at: float | None = None
    last_byte_at: float | None = None
    headers_at: float | None = None
    truncated_by: str | None = None
    failure: str | None = None
    failure_stage: str | None = None

    def remaining() -> float:
        return deadline - time.monotonic()

    for hop_index in range(MAX_REDIRECTS + 1):
        if remaining() <= 0:
            failure = f"5秒/测速窗口耗尽（重定向第 {hop_index} 跳前）"
            failure_stage = "time_budget"
            break
        stage = "connect"
        conn = None
        resp = None
        try:
            parsed = urlsplit(url_current)
            if parsed.scheme != "https" or not parsed.hostname:
                raise ValueError(f"不支持的 URL: {sanitize_url(url_current)}")
            host = parsed.hostname
            port = parsed.port or 443
            timeout = max(0.05, remaining())
            conn = open_connection(host, port, timeout, proxy)
            conn.connect()
            if conn.sock is not None:
                conn.sock.settimeout(max(0.05, remaining()))

            stage = "request"
            target = parsed.path or "/"
            if parsed.query:
                target += "?" + parsed.query
            headers = {
                "Host": parsed.netloc,
                "User-Agent": "hermes-offline-source-probe/1.0",
                "Accept": "*/*",
                "Accept-Encoding": "identity",
                "Range": range_header,
                "Connection": "close",
            }
            conn.request("GET", target, headers=headers)

            stage = "headers"
            if conn.sock is not None:
                conn.sock.settimeout(max(0.05, remaining()))
            resp = conn.getresponse()
            headers_at = time.monotonic()
            raw_location = resp.getheader("location")
            hdrs = select_headers(resp.headers)
            status = resp.status

            if status in REDIRECT_STATUSES and raw_location:
                next_url = urljoin(url_current, raw_location)
                sanitized_next = sanitize_url(next_url)
                if "location" in hdrs:
                    hdrs["location"] = sanitized_next
                hops.append(
                    {
                        "url": sanitize_url(url_current),
                        "status": status,
                        "location": sanitized_next,
                        "headers": hdrs,
                    }
                )
                resp.close()
                resp = None
                conn.close()
                conn = None
                url_current = next_url
                continue

            final = {
                "url": sanitize_url(url_current),
                "status": status,
                "headers": hdrs,
            }
            if status not in (200, 206):
                failure = f"HTTP {status}"
                failure_stage = "http_status"
                resp.close()
                conn.close()
                resp = None
                conn = None
                break

            stage = "body"
            while True:
                if len(body) >= max_bytes:
                    truncated_by = "max_bytes_cap"
                    break
                rem = remaining()
                if rem <= 0:
                    truncated_by = "time_window"
                    break
                if conn.sock is not None:
                    conn.sock.settimeout(max(0.001, rem))
                try:
                    chunk = resp.read1(min(CHUNK_SIZE, max_bytes - len(body)))
                except (TimeoutError, socket.timeout):
                    if len(body) == 0:
                        failure = f"等待响应体首字节超时（{duration:g}秒窗口）"
                        failure_stage = "body"
                    else:
                        truncated_by = "time_window"
                    break
                except Exception as exc:  # noqa: BLE001 - 记录原始失败原因
                    if len(body) == 0:
                        failure = f"读取响应体失败: {type(exc).__name__}: {exc}"
                        failure_stage = "body"
                    else:
                        truncated_by = "read_error"
                        failure = (
                            f"读取响应体中断（已收 {len(body)} 字节）: "
                            f"{type(exc).__name__}: {exc}"
                        )
                        failure_stage = "body"
                    break
                if not chunk:
                    truncated_by = "response_complete"
                    break
                now = time.monotonic()
                if first_byte_at is None:
                    first_byte_at = now
                last_byte_at = now
                body.extend(chunk)
            resp.close()
            conn.close()
            resp = None
            conn = None
            break

        except Exception as exc:  # noqa: BLE001 - 记录原始失败原因
            if isinstance(exc, socket.gaierror):
                failure = f"DNS 解析失败: {exc}"
                failure_stage = "dns"
            elif isinstance(exc, ssl.SSLError):
                failure = f"TLS 失败: {type(exc).__name__}: {exc}"
                failure_stage = "tls"
            elif isinstance(exc, (TimeoutError, socket.timeout)):
                failure = f"连接/等待超时（阶段 {stage}，{duration:g}秒窗口）"
                failure_stage = f"timeout_{stage}"
            elif isinstance(exc, ConnectionRefusedError):
                failure = f"连接被拒绝（阶段 {stage}）"
                failure_stage = f"refused_{stage}"
            elif isinstance(exc, (ConnectionResetError, BrokenPipeError)):
                failure = f"连接被重置（阶段 {stage}）: {exc}"
                failure_stage = f"reset_{stage}"
            else:
                failure = f"{type(exc).__name__}（阶段 {stage}）: {exc}"
                failure_stage = stage
            break
        finally:
            try:
                if resp is not None:
                    resp.close()
            except Exception:
                pass
            try:
                if conn is not None:
                    conn.close()
            except Exception:
                pass

    end_mono = time.monotonic()
    if failure is None and final is None:
        failure = "未收到最终 HTTP 响应"
        failure_stage = "unknown"
    if failure is None and len(body) == 0:
        failure = "响应体为空"
        failure_stage = "body"

    final_headers = final["headers"] if final else (hops[-1]["headers"] if hops else {})
    response_total_size, response_total_source = find_declared_total(final_headers)
    content_range = final_headers.get("content-range")
    final_status = final["status"] if final else None
    range_honored = (
        final_status == 206
        and isinstance(content_range, str)
        and content_range.startswith("bytes 0-")
    )

    # HF 系列响应头 x-linked-etag 是 LFS SHA-256；普通 ETag 可能只是 CDN 对象哈希，
    # 因此只在 x-linked-etag 出现时把它作为哈希校验条件，普通 ETag 仅记录信息。
    linked_etag_candidates = []
    for hdr_set in [final_headers] + [h["headers"] for h in reversed(hops)]:
        value = normalize_etag(header_value(hdr_set, "x-linked-etag"))
        if value and re.fullmatch(r"[0-9a-f]{64}", value):
            linked_etag_candidates.append(value)
    hash_header_match = None
    if linked_etag_candidates:
        hash_header_match = model["official_sha256"].lower() in linked_etag_candidates

    generic_etag = normalize_etag(
        header_value(final_headers, "etag")
        or next(
            (
                normalize_etag(header_value(h["headers"], "etag"))
                for h in reversed(hops)
                if header_value(h["headers"], "etag")
            ),
            None,
        )
    )
    generic_etag_matches = (
        generic_etag == model["official_sha256"].lower() if generic_etag else None
    )

    if (
        truncated_by == "max_bytes_cap"
        and range_honored
        and isinstance(content_range, str)
        and content_range.startswith(f"bytes 0-{max_bytes - 1}/")
    ):
        truncated_by = "requested_range_complete"

    declared_size = source.get("declared_size")
    declared_sha = (source.get("declared_sha256") or "").lower() or None
    size_metadata_match = (
        declared_size == model["official_size"] if declared_size is not None else None
    )
    sha_metadata_match = (
        declared_sha == model["official_sha256"].lower() if declared_sha else None
    )
    metadata_matches = (
        bool(size_metadata_match) and bool(sha_metadata_match)
        if size_metadata_match is not None and sha_metadata_match is not None
        else None
    )

    response_size_matches = (
        response_total_size == model["official_size"]
        if response_total_size is not None
        else None
    )

    received = bytes(body)
    prefix_consistent = None
    prefix_sha256 = None
    local_prefix_sha256 = None
    compared_len = 0
    if received:
        prefix_sha256 = hashlib.sha256(received).hexdigest()
        local_prefix = local_info.get("prefix")
        if local_prefix is not None:
            compared_len = min(len(received), len(local_prefix))
            prefix_consistent = received[:compared_len] == local_prefix[:compared_len]
            local_prefix_sha256 = hashlib.sha256(local_prefix[:compared_len]).hexdigest()

    duration_s = end_mono - start_mono
    headers_ms = (headers_at - start_mono) * 1000 if headers_at is not None else None
    ttfb_ms = (first_byte_at - start_mono) * 1000 if first_byte_at is not None else None
    body_read_s = (
        max(end_mono - first_byte_at, 0.0) if first_byte_at is not None else None
    )
    throughput = len(received) / duration_s / MIB if duration_s > 0 else 0.0
    body_throughput = (
        len(received) / body_read_s / MIB if body_read_s and body_read_s > 0 else 0.0
    )

    ok = failure is None and len(received) > 0
    prefix_ok = prefix_consistent is not False
    usable_equivalent = bool(
        ok
        and prefix_ok
        and metadata_matches is not False
        and response_size_matches is not False
        and hash_header_match is not False
    )

    first_bytes_hex = received[:64].hex()
    magic = received[:16].decode("ascii", errors="replace") if received else None

    return {
        "source_id": source["id"],
        "source_name": source["name"],
        "model_file": model["file"],
        "repo": model["repo"],
        "request_url": sanitize_url(url_initial),
        "final_url": final["url"] if final else (hops[-1]["location"] if hops else None),
        "proxy_used": sanitize_proxy(proxy),
        "range_request": range_header,
        "http_status": final_status,
        "status_chain": [h["status"] for h in hops]
        + ([final["status"]] if final else []),
        "redirects": hops,
        "response_headers": final_headers,
        "content_range": content_range,
        "content_length": final_headers.get("content-length"),
        "accept_ranges": final_headers.get("accept-ranges"),
        "range_honored": range_honored if final_status is not None else None,
        "etag": final_headers.get("etag"),
        "x_linked_etag": final_headers.get("x-linked-etag"),
        "hash_header_matches_official": hash_header_match,
        "generic_etag_matches_official_sha256": generic_etag_matches,
        "official_size": model["official_size"],
        "official_sha256": model["official_sha256"],
        "source_declared_size": declared_size,
        "source_declared_sha256": declared_sha,
        "size_metadata_matches_official": size_metadata_match,
        "sha_metadata_matches_official": sha_metadata_match,
        "source_metadata_matches_official": metadata_matches,
        "response_declared_total_size": response_total_size,
        "response_declared_size_from": response_total_source,
        "response_size_matches_official": response_size_matches,
        "bytes_received": len(received),
        "truncated_by": truncated_by,
        "headers_ms": round(headers_ms, 3) if headers_ms is not None else None,
        "ttfb_ms": round(ttfb_ms, 3) if ttfb_ms is not None else None,
        "duration_ms": round(duration_s * 1000, 3),
        "body_read_ms": round(body_read_s * 1000, 3)
        if body_read_s is not None
        else None,
        "throughput_mib_s": round(throughput, 4),
        "body_throughput_mib_s": round(body_throughput, 4),
        "prefix_bytes_compared": compared_len,
        "prefix_sha256": prefix_sha256,
        "local_prefix_sha256": local_prefix_sha256,
        "prefix_consistent_with_local": prefix_consistent,
        "first_64_bytes_hex": first_bytes_hex,
        "magic_ascii": magic,
        "local_file_size": local_info.get("size"),
        "local_file_size_matches_official": local_info.get("size")
        == model["official_size"],
        "ok": ok,
        "usable_as_official_equivalent": usable_equivalent,
        "failure_stage": failure_stage,
        "failure_reason": sanitize_text(failure),
        "_start_wall": start_wall,
        "_start_mono": start_mono,
    }


def load_local_info(model: dict, max_bytes: int) -> dict:
    path = Path(os.path.expandvars(os.path.expanduser(model["local_path"])))
    info = {"path": str(path), "exists": path.is_file(), "size": None, "prefix": None}
    if not info["exists"]:
        return info
    info["size"] = path.stat().st_size
    with path.open("rb") as fh:
        info["prefix"] = fh.read(max_bytes)
    return info


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, default=CONFIG_PATH)
    parser.add_argument("--duration", type=float, default=5.0, help="每请求最长秒数")
    parser.add_argument(
        "--max-bytes",
        type=int,
        default=MAX_ALLOWED_BYTES,
        help="单请求最多接收字节数（硬上限 8 MiB）",
    )
    parser.add_argument("--proxy", default=None, help="如 http://127.0.0.1:7897；缺省直连")
    parser.add_argument(
        "--only-sources",
        default=None,
        help="逗号分隔的源 ID 过滤，如 hf_official,hf_mirror",
    )
    parser.add_argument(
        "--only-models",
        default=None,
        help="逗号分隔的模型文件名过滤",
    )
    parser.add_argument("--out", type=Path, required=True, help="输出 JSON 证据路径")
    args = parser.parse_args()

    if not (0 < args.duration <= 5.0):
        parser.error("--duration 必须在 (0, 5] 秒内（任务要求 5 秒窗口）")
    if not (0 < args.max_bytes <= MAX_ALLOWED_BYTES):
        parser.error(f"--max-bytes 必须在 (0, {MAX_ALLOWED_BYTES}] 内（8 MiB 硬上限）")

    config = json.loads(args.config.read_text(encoding="utf-8"))
    source_filter = (
        {s.strip() for s in args.only_sources.split(",") if s.strip()}
        if args.only_sources
        else None
    )
    model_filter = (
        {s.strip() for s in args.only_models.split(",") if s.strip()}
        if args.only_models
        else None
    )

    models = []
    for model in config["models"]:
        if model_filter and model["file"] not in model_filter:
            continue
        model = dict(model)
        model["local_info"] = load_local_info(model, args.max_bytes)
        models.append(model)

    jobs = []
    for model in models:
        for source in model["sources"]:
            if source_filter and source["id"] not in source_filter:
                continue
            jobs.append(
                {
                    "model": model,
                    "source": source,
                    "local_info": model["local_info"],
                }
            )
    if not jobs:
        parser.error("过滤后没有可执行的模型×源任务")

    batch_wall_start = time.time()
    batch_mono_start = time.monotonic()
    barrier = threading.Barrier(len(jobs))
    results: list[dict | None] = [None] * len(jobs)

    def worker(index: int, job: dict) -> None:
        try:
            barrier.wait(timeout=10)
            results[index] = fetch_one(
                job, args.duration, args.max_bytes, args.proxy
            )
        except Exception as exc:  # noqa: BLE001 - 保证线程结果可诊断
            model = job["model"]
            source = job["source"]
            results[index] = {
                "source_id": source["id"],
                "source_name": source["name"],
                "model_file": model["file"],
                "repo": model["repo"],
                "request_url": sanitize_url(source["url"]),
                "proxy_used": sanitize_proxy(args.proxy),
                "range_request": f"bytes=0-{args.max_bytes - 1}",
                "ok": False,
                "usable_as_official_equivalent": False,
                "failure_stage": "worker_exception",
                "failure_reason": sanitize_text(f"{type(exc).__name__}: {exc}"),
                "_start_wall": time.time(),
                "_start_mono": time.monotonic(),
            }

    threads = [
        threading.Thread(target=worker, args=(i, job), name=f"probe-{i}")
        for i, job in enumerate(jobs)
    ]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()

    completed = [r for r in results if r is not None]
    earliest_start = min(r["_start_wall"] for r in completed)
    for result in completed:
        result["parallel_start_offset_ms"] = round(
            (result["_start_wall"] - earliest_start) * 1000, 3
        )
        result.pop("_start_wall", None)
        result.pop("_start_mono", None)

    order = {s["id"]: i for i, s in enumerate(config["models"][0]["sources"])}
    completed.sort(key=lambda r: (r["model_file"], order.get(r["source_id"], 99)))

    output = {
        "schema": 1,
        "probe": "tooling/offline_sources/probe.py",
        "mode": "proxy" if args.proxy else "direct",
        "proxy": sanitize_proxy(args.proxy),
        "sanitization": SANITIZATION_NOTE,
        "duration_window_s": args.duration,
        "max_bytes_per_request": args.max_bytes,
        "range_request": f"bytes=0-{args.max_bytes - 1}",
        "range_limit_mib": round(args.max_bytes / MIB, 4),
        "parallel_requests": len(jobs),
        "batch_started_at_unix": round(batch_wall_start, 6),
        "batch_elapsed_ms": round((time.monotonic() - batch_mono_start) * 1000, 3),
        "python_version": sys.version.split()[0],
        "results": completed,
    }

    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(
        json.dumps(output, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    print(
        f"mode={output['mode']} proxy={output['proxy']} window={args.duration:g}s "
        f"cap={args.max_bytes} bytes parallel={len(jobs)} "
        f"batch_elapsed={output['batch_elapsed_ms']}ms"
    )
    for r in completed:
        print(
            f"- {r['model_file']} | {r['source_id']}: "
            f"ok={r.get('ok')} usable={r.get('usable_as_official_equivalent')} "
            f"status={r.get('http_status')} bytes={r.get('bytes_received')} "
            f"ttfb_ms={r.get('ttfb_ms')} thr={r.get('throughput_mib_s')}MiB/s "
            f"range_ok={r.get('range_honored')} prefix_ok={r.get('prefix_consistent_with_local')} "
            f"meta_ok={r.get('source_metadata_matches_official')} "
            f"failure={r.get('failure_reason')}"
        )
    print(f"evidence -> {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
