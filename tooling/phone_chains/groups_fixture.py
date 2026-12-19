"""新分组 models / permissions / index 的独立测试夹具（手机设备数据层）。

只模拟设备侧数据与新分组契约，不实现 SDK、注册、校验或分发；这些均由生产
``Device`` / ``Backend`` / 插件 / 官方 ``execute_code`` 链路完成。
"""

from __future__ import annotations

import copy
import sys
from pathlib import Path
from typing import Any, NoReturn

_ROOT = Path(__file__).resolve().parents[2]
_TOOLS_DIR = str(_ROOT / "tools")
if _TOOLS_DIR not in sys.path:
    sys.path.insert(0, _TOOLS_DIR)

from hermes_mcp.common import ToolError  # noqa: E402

MODEL_IDS = ("embedding", "vision")
SOURCE_IDS = (
    "image",
    "video",
    "audio",
    "contact",
    "calendar",
    "notification",
    "annotation",
)

_MODELS: dict[str, dict[str, Any]] = {
    "embedding": {
        "id": "embedding",
        "name": "EmbeddingGemma 2 740M",
        "kind": "text_image_audio",
        "dimensions": 768,
        "state": "ready",
    },
    "vision": {
        "id": "vision",
        "name": "本地视觉模型",
        "kind": "image",
        "state": "ready",
    },
}

_PERMISSIONS: list[dict[str, Any]] = [
    {"id": "media", "status": "granted"},
    {"id": "calendar", "status": "partial"},
    {"id": "notifications", "status": "denied"},
]

_FAILURES: list[dict[str, Any]] = [
    {
        "id": "failure:video:1",
        "source": "video",
        "ref": "video:1",
        "code": "DECODE_FAILED",
        "message": "视频音轨解码失败",
        "retryable": True,
    },
    {
        "id": "failure:audio:1",
        "source": "audio",
        "ref": "audio:1",
        "code": "TRACK_MISSING",
        "message": "无可用音轨",
        "retryable": False,
    },
]

_SOURCE_INDEXED = {
    "image": 5,
    "video": 1,
    "audio": 1,
    "contact": 3,
    "calendar": 1,
    "notification": 1,
    "annotation": 0,
}


def _invalid(message: str) -> NoReturn:
    raise ToolError("INVALID_ARGUMENT", message, effect="none")


def _not_found(message: str) -> NoReturn:
    raise ToolError("NOT_FOUND", message, effect="none")


def _fields(args: dict[str, Any], allowed: set[str], action: str) -> None:
    extra = sorted(set(args) - allowed)
    if extra:
        raise ToolError(
            "INVALID_ARGUMENT",
            f"{action} 不接受字段：{', '.join(extra)}",
            effect="none",
        )


def _source_list(value: Any, field: str) -> list[str]:
    if not isinstance(value, list) or not value:
        _invalid(f"{field} 必须是非空列表")
    if len(set(value)) != len(value):
        _invalid(f"{field} 不能包含重复来源")
    for item in value:
        if not isinstance(item, str) or item not in SOURCE_IDS:
            _invalid(f"{field} 包含未知来源：{item!r}")
    return list(value)


def _source_id(value: Any) -> str:
    if isinstance(value, str):
        text = value.strip()
        if text.startswith("index_source:"):
            source_id = text.split(":", 1)[1]
            if source_id in SOURCE_IDS:
                return source_id
        _invalid("resource 不是有效的索引来源引用")
    if isinstance(value, dict):
        if value.get("kind") != "index_source":
            _invalid("resource 必须是 index_source 快照")
        ref = value.get("ref")
        if isinstance(ref, str) and ref.startswith("index_source:"):
            source_id = ref.split(":", 1)[1]
            if source_id in SOURCE_IDS:
                return source_id
    _invalid("resource 不是有效的索引来源快照")


def _job_ref(value: Any) -> str:
    if isinstance(value, str):
        text = value.strip()
        if text.startswith("index_job:"):
            return text
        _invalid("resource 不是有效的索引任务引用")
    if isinstance(value, dict):
        if value.get("kind") != "index_job":
            _invalid("resource 必须是 index_job 快照")
        ref = value.get("ref")
        if isinstance(ref, str) and ref.startswith("index_job:"):
            return ref
    _invalid("resource 不是有效的索引任务快照")


class GroupsFixture:
    """确定性新分组设备夹具；记录真实到达设备层的调用。"""

    def __init__(self) -> None:
        self.history: list[dict[str, Any]] = []
        self.calls = 0
        self.closed = False
        self._jobs: dict[str, dict[str, Any]] = {}
        self._next_job = 1

    def call(self, name: str, args: Any) -> tuple[dict[str, Any], dict[str, Any] | None]:
        self.calls += 1
        if not isinstance(args, dict):
            _invalid("参数必须是对象")
        self.history.append({"name": name, "args": copy.deepcopy(args)})
        try:
            if name == "models":
                data = self._models(args)
            elif name == "permissions":
                data = self._permissions(args)
            elif name == "index":
                data = self._index(args)
            else:
                raise ToolError("UNKNOWN_TOOL", f"夹具不提供工具：{name}", effect="none")
        except ToolError:
            self.history[-1]["ok"] = False
            raise
        self.history[-1]["ok"] = True
        return copy.deepcopy(data), None

    def close(self) -> None:
        self.closed = True

    def actions(self) -> list[tuple[str, str]]:
        return [
            (entry["name"], entry["args"].get("action"))
            for entry in self.history
        ]

    def _models(self, args: dict[str, Any]) -> dict[str, Any]:
        action = args.get("action")
        if action == "list":
            _fields(args, {"action"}, "models.list")
            return {
                "items": [copy.deepcopy(_MODELS[model_id]) for model_id in MODEL_IDS],
                "next_cursor": None,
            }
        if action == "info":
            _fields(args, {"action", "model"}, "models.info")
            model = args.get("model")
            if model not in _MODELS:
                _invalid(f"未知模型：{model!r}")
            return copy.deepcopy(_MODELS[model])
        _invalid(f"models 不支持动作：{action!r}")

    def _permissions(self, args: dict[str, Any]) -> dict[str, Any]:
        if args.get("action") != "list":
            _invalid(f"permissions 不支持动作：{args.get('action')!r}")
        _fields(args, {"action"}, "permissions.list")
        return {"items": copy.deepcopy(_PERMISSIONS), "next_cursor": None}

    def _source_items(self) -> list[dict[str, Any]]:
        return [
            {
                "kind": "index_source",
                "ref": f"index_source:{source_id}",
                "version": "v1",
                "id": source_id,
                "state": "ready",
                "enabled": True,
                "indexed": _SOURCE_INDEXED[source_id],
            }
            for source_id in SOURCE_IDS
        ]

    def _new_job(self, prefix: str, sources: list[str]) -> dict[str, Any]:
        job_id = f"{prefix}-{self._next_job}"
        self._next_job += 1
        job = {
            "kind": "index_job",
            "ref": f"index_job:{job_id}",
            "version": "v1",
            "id": job_id,
            "state": "running",
            "sources": list(sources),
            "done": False,
        }
        self._jobs[job["ref"]] = job
        return copy.deepcopy(job)

    def _index(self, args: dict[str, Any]) -> dict[str, Any]:
        action = args.get("action")
        if action == "status":
            _fields(args, {"action"}, "index.status")
            return {
                "state": "idle",
                "running": False,
                "paused": False,
                "pending_failures": len(_FAILURES),
            }
        if action == "sources":
            _fields(args, {"action"}, "index.sources")
            return {"items": self._source_items(), "next_cursor": None}
        if action == "sync":
            _fields(args, {"action", "sources", "resource"}, "index.sync")
            has_sources = "sources" in args
            has_resource = "resource" in args
            if has_sources and has_resource:
                _invalid("index.sync 不能同时传 sources 和 resource")
            if has_resource:
                sources = [_source_id(args["resource"])]
            elif has_sources:
                sources = _source_list(args["sources"], "sources")
            else:
                sources = list(SOURCE_IDS)
            return self._new_job("sync", sources)
        if action in ("pause", "resume"):
            _fields(args, {"action", "resource"}, f"index.{action}")
            if "resource" not in args:
                _invalid(f"index.{action} 需要 resource")
            ref = _job_ref(args["resource"])
            job = self._jobs.get(ref)
            if job is None:
                _not_found(f"索引任务不存在：{ref}")
            job["state"] = "paused" if action == "pause" else "running"
            return copy.deepcopy(job)
        if action == "rebuild":
            _fields(args, {"action", "sources"}, "index.rebuild")
            if "sources" in args:
                sources = _source_list(args["sources"], "sources")
            else:
                sources = list(SOURCE_IDS)
            return self._new_job("rebuild", sources)
        if action == "failures":
            _fields(args, {"action"}, "index.failures")
            return {"items": copy.deepcopy(_FAILURES), "next_cursor": None}
        _invalid(f"index 不支持动作：{action!r}")
