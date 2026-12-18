"""仅注入到远端手机执行器子进程的夹具传输层。

假手机桥仍按 Device 的真实 JSON-RPC/MCP content 协议应答；这里只让显式启用
``HERMES_PHONE_CHAINS_FIXTURE=1`` 的工作进程把原始工具名与参数发给假桥，
再由假桥调用 ``Fixture().call(name, args)``。这样本机与远端夹具拿到完全相同的
(name, args)，同时仍经过生产插件、SDK、生命周期、分发和真实桥接协议。
"""

from __future__ import annotations

import json
import os

FIXTURE_MARKER = "__hermes_phone_fixture_v1__"


def _install() -> None:
    try:
        from hermes_mcp.common import ToolError
        from hermes_mcp.device import Device
    except Exception:
        return
    if getattr(Device, "_phone_chains_fixture_patch", False):
        return
    original_call = Device.call

    def decode(result):
        content = result.get("content") if isinstance(result, dict) else None
        if not isinstance(content, list):
            raise ToolError("BRIDGE_ERROR", "合成手机桥缺少 content", effect="possible")
        texts: list[str] = []
        image = None
        for block in content:
            if not isinstance(block, dict):
                continue
            if block.get("type") == "text" and isinstance(block.get("text"), str):
                texts.append(block["text"])
            elif block.get("type") == "image" and image is None:
                data = block.get("data")
                mime = block.get("mimeType")
                if isinstance(data, str) and isinstance(mime, str):
                    image = {"type": "image", "data": data, "mimeType": mime}
        joined = "\n".join(texts)
        if not joined.startswith(FIXTURE_MARKER):
            raise ToolError("BRIDGE_ERROR", "合成手机桥回执缺少夹具标记", effect="possible")
        try:
            payload = json.loads(joined[len(FIXTURE_MARKER):])
        except json.JSONDecodeError:
            raise ToolError("BRIDGE_ERROR", "合成手机桥夹具回执不是有效 JSON", effect="possible") from None
        if isinstance(payload, dict) and payload.get("ok") is True:
            data = payload.get("data")
            if not isinstance(data, dict):
                raise ToolError("INVALID_RESPONSE", "合成手机夹具 data 不是对象", effect="possible")
            return data, image
        error = payload.get("error") if isinstance(payload, dict) else None
        if isinstance(error, dict):
            details = error.get("details")
            raise ToolError(
                str(error.get("code") or "INTERNAL_ERROR"),
                str(error.get("message") or "合成手机夹具调用失败"),
                effect=str(error.get("effect") or "none"),
                details=details if isinstance(details, dict) else None,
            )
        raise ToolError("BRIDGE_ERROR", "合成手机桥夹具信封无效", effect="possible")

    def call(self, name, args):
        if os.environ.get("HERMES_PHONE_CHAINS_FIXTURE") != "1":
            return original_call(self, name, args)
        with self._lock:
            if self._closed:
                raise ToolError("DEVICE_UNAVAILABLE", "手机设备适配器已关闭", effect="none")
            result = self._request(
                name,
                args if isinstance(args, dict) else {},
                tool_name=name,
                uncertain=False,
            )
            return decode(result)

    Device.call = call
    Device._phone_chains_fixture_patch = True


_install()
