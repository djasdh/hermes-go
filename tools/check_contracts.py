"""用官方 MCP SDK 和独立 JSON Schema 实现校验源码或单文件包。"""

import asyncio
import base64
import json
import random
import struct
import sys
import tempfile
from pathlib import Path
from typing import Any

from jsonschema import Draft202012Validator
from mcp import ClientSession, StdioServerParameters, stdio_client


def malformed(rng: random.Random, depth: int) -> Any:
    if depth:
        kind = rng.randrange(5)
        if kind == 1:
            return [malformed(rng, depth - 1) for _ in range(rng.randrange(4))]
        if kind == 2:
            keys = ["x", "do", "key", "text", "direction", "in", "id", "on", "screen", "__weird__"]
            return {rng.choice(keys): malformed(rng, depth - 1) for _ in range(rng.randrange(4))}
    return rng.choice(
        [
            None,
            True,
            False,
            10**50,
            0,
            -1,
            0.33,
            1,
            "",
            "🥤",
            "/a/b",
            "\0",
            "\ud800",
            "\u202e",
            "s1",
            "main",
            "read",
            "tap",
            "list",
        ]
    )


async def check(command: list[str], root: Path) -> None:
    target = StdioServerParameters(command=sys.executable, cwd=root, args=[*command, "--synthetic"])
    async with stdio_client(target) as (rx, tx), ClientSession(rx, tx) as client:
        await client.initialize()
        tools = (await client.list_tools()).tools
        assert len(tools) == len({t.name for t in tools}) == 26
        screen = await client.call_tool("screen", {"mode": "image"})
        assert not screen.is_error
        text, image = screen.content
        assert text.type == "text" and image.type == "image" and image.mime_type == "image/png"
        data = json.loads(text.text)["data"]
        png = base64.b64decode(image.data, validate=True)
        width, height = struct.unpack_from(">II", png, 16)
        assert (width, height) == (data["image"]["width"], data["image"]["height"])
        point = {"observation": data["observation"], "x": width // 2, "y": height // 2}
        assert (await client.call_tool("tap_xy", {**point, "x": width})).is_error
        tap = await client.call_tool("tap_xy", point)
        assert not tap.is_error and tap.content[0].type == "text"
        assert json.loads(tap.content[0].text)["data"]["dispatched"] is True

    # 让独立校验器选出一定非法的输入，再经生产分发检查它们是否抵达宿主。
    rng = random.Random(12142026)
    requests = []
    for tool in tools:
        schema = tool.input_schema
        Draft202012Validator.check_schema(schema)
        validator = Draft202012Validator(schema)
        keys = list(schema["properties"])
        for _ in range(170):
            args = {rng.choice(keys): malformed(rng, 4) for _ in range(1 + rng.randrange(5))}
            if not validator.is_valid(args):
                requests.append({"name": tool.name, "arguments": args})

    with tempfile.TemporaryDirectory() as tmp:
        marker = Path(tmp) / "called"
        host = [
            sys.executable,
            "-c",
            "from pathlib import Path;import sys;Path(sys.argv[1]).touch()",
            str(marker),
        ]
        process = await asyncio.create_subprocess_exec(
            sys.executable,
            *command,
            cwd=root,
            env={
                "HOME": tmp,
                "HERMES_DEVICE_COMMAND": json.dumps(host),
                "HERMES_REMINDER_STORE": str(marker),
            },
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
        )
        messages = [
            {
                "method": "initialize",
                "id": 0,
                "params": {
                    "protocolVersion": "2025-11-25",
                    "capabilities": {},
                    "clientInfo": {"name": "check", "version": "1"},
                },
            },
            {"method": "notifications/initialized"},
            *({"method": "tools/call", "id": i, "params": p} for i, p in enumerate(requests, 1)),
            {"method": "ping", "id": "end"},
        ]
        wire = "".join(json.dumps({"jsonrpc": "2.0", **m}) + "\n" for m in messages).encode()
        try:
            raw, _ = await asyncio.wait_for(process.communicate(wire), timeout=60)
        finally:
            if process.returncode is None:
                process.kill()
                await process.wait()
        assert process.returncode == 0 and not marker.exists()
        replies = [json.loads(line) for line in raw.splitlines()]
        assert replies[-1] == {"jsonrpc": "2.0", "id": "end", "result": {}}
        assert len(replies) == len(requests) + 2
        for i, reply in enumerate(replies[1:-1], 1):
            result = reply["result"]
            error = json.loads(result["content"][0]["text"])["error"]
            assert reply["id"] == i and result["isError"] and error["code"] == "INVALID_ARGUMENT", requests[
                i - 1
            ]
    print(
        f"SDK：{len(tools)} 个工具；原图点击通过；种子 12142026，拒绝 {len(requests)} 个非法输入，宿主调用 0 次。"
    )


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("验收需要启用断言，请去掉 -O")
    if len(sys.argv) == 1:
        asyncio.run(check(["-m", "hermes_mcp"], Path(__file__).resolve().parent))
    else:
        with tempfile.TemporaryDirectory() as directory:
            asyncio.run(check([str(Path(sys.argv[1]).resolve())], Path(directory)))
