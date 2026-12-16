"""进程内 Hermes 原生插件手机生命周期：ContextVar 身份、每回合独立 Backend。"""
from __future__ import annotations

import atexit
import contextvars
import itertools
import secrets
import threading
from typing import Any

from . import device
from .backend import Backend
from .common import ToolError

__all__ = ["PhoneLifecycle", "PLUGIN_BRIDGE_CONFIG"]
PLUGIN_BRIDGE_CONFIG = "/opt/hermes-go/phone/bridge.json"
_CALL = contextvars.ContextVar("hermes_phone_call", default=None)


def _ident(value: Any) -> str:
    if not isinstance(value, str) or not (1 <= len(value) <= 256) or not value.strip():
        return ""
    if any(ord(char) < 32 or ord(char) == 127 for char in value):
        return ""
    return value


def _completion(kwargs: dict[str, Any]) -> str:
    reason = str(kwargs.get("reason") or kwargs.get("turn_exit_reason") or "").casefold()
    if kwargs.get("interrupted") is True or kwargs.get("failed") is True or "interrupt" in reason or "cancel" in reason:
        return "other"
    return "completed" if kwargs.get("completed") is True else "unknown"


class _Turn:
    __slots__ = ("session_id", "turn_id", "run_id", "backend", "cancelled", "used", "pending", "end_sent")

    def __init__(self, session_id: str, turn_id: str) -> None:
        self.session_id, self.turn_id = session_id, turn_id
        self.run_id = turn_id or f"run-{secrets.token_hex(12)}"
        self.backend: Backend | None = None
        self.cancelled = threading.Event()
        self.used, self.pending, self.end_sent = False, 0, False


class PhoneLifecycle:
    """无参构造；插件调用 ``register(ctx)``，handler 调用 ``call(name, args, **kwargs)``。"""

    def __init__(self) -> None:
        self._turns: dict[tuple[str, str], _Turn] = {}
        self._lock = threading.RLock()
        self._call_lock = threading.Lock()
        self._closed = self._registered = False
        self._call_ids = itertools.count(1)
        atexit.register(self.close)

    def register(self, ctx: Any) -> "PhoneLifecycle":
        if self._registered:
            return self
        ctx.register_middleware("tool_execution", self._middleware)
        for name in ("on_session_end", "on_session_finalize", "on_session_reset", "on_session_delete", "agent_loop_stopped"):
            ctx.register_hook(name, getattr(self, "_" + name.removeprefix("on_")))
        on_unload = getattr(ctx, "on_unload", None)
        if callable(on_unload):
            on_unload(self.close)
        self._registered = True
        return self

    def _middleware(self, tool_name: Any, args: Any, next_call: Any, session_id: Any = "",
                    turn_id: Any = "", tool_call_id: Any = "", **_: Any) -> Any:
        if not isinstance(tool_name, str) or not tool_name.startswith("phone_"):
            return next_call(args)
        token = _CALL.set((session_id, turn_id, tool_call_id))
        try:
            return next_call(args)
        finally:
            _CALL.reset(token)

    def call(self, name: str, args: Any, **kwargs: Any) -> tuple[dict[str, Any], dict[str, Any] | None]:
        context = _CALL.get()
        session_id = _ident(context[0] if context else None) or _ident(kwargs.get("session_id"))
        if not session_id:
            raise ToolError("INVALID_ARGUMENT", "缺少 session_id，无法确认手机调用所属会话", effect="none")
        turn_id = _ident(context[1] if context else None) or _ident(kwargs.get("turn_id"))
        call_id = _ident(context[2] if context else None) or _ident(kwargs.get("tool_call_id"))
        if not call_id:
            call_id = f"call-{next(self._call_ids)}"
        key = (session_id, turn_id)
        with self._lock:
            if self._closed:
                raise ToolError("DEVICE_UNAVAILABLE", "手机生命周期适配器已关闭", effect="none")
            turn = self._turns.get(key)
            if turn is None:
                turn = self._turns[key] = _Turn(session_id, turn_id)
            turn.pending += 1
        try:
            while not self._call_lock.acquire(timeout=0.05):
                if turn.cancelled.is_set():
                    raise ToolError("CANCELLED", "本回合已结束，手机调用未执行", effect="none")
            try:
                with self._lock:
                    if turn.cancelled.is_set() or self._closed:
                        raise ToolError("CANCELLED", "本回合已结束，手机调用未执行", effect="none")
                    if turn.backend is None:
                        turn.backend = Backend()
                    backend, turn.used = turn.backend, True
                with device.caller_context(session_id, turn.run_id, call_id, config_path=PLUGIN_BRIDGE_CONFIG):
                    return backend.call(name, args)
            finally:
                self._call_lock.release()
        finally:
            closing = None
            with self._lock:
                turn.pending -= 1
                if (turn.cancelled.is_set() or self._closed) and turn.pending == 0 and turn.backend is not None:
                    closing, turn.backend = turn.backend, None
            if closing is not None:
                closing.close()

    def _end(self, completion: str, *, session_id: str | None = None, key: tuple[str, str] | None = None) -> None:
        sends, abort, close = [], [], []
        with self._lock:
            if key is not None:
                turn = self._turns.get(key)
                targets = [turn] if turn is not None else []
            elif session_id is not None:
                targets = [turn for (sid, _), turn in self._turns.items() if sid == session_id]
            else:
                targets = list(self._turns.values())
            for turn in targets:
                turn.cancelled.set()
                self._turns.pop((turn.session_id, turn.turn_id), None)
                if turn.used and not turn.end_sent:
                    turn.end_sent = True
                    sends.append((turn.session_id, turn.run_id, completion))
                if turn.backend is not None:
                    if turn.pending:
                        abort.append(turn.backend)
                    else:
                        close.append(turn.backend)
                        turn.backend = None
        for backend in abort:
            backend.abort()
        for backend in close:
            backend.close()
        for session, run_id, item in sends:
            device.send_run_end(session, run_id, item, config_path=PLUGIN_BRIDGE_CONFIG)

    def _session_end(self, **kwargs: Any) -> None:
        session_id = _ident(kwargs.get("session_id"))
        if session_id:
            self._end(_completion(kwargs), key=(session_id, _ident(kwargs.get("turn_id"))))

    def _session_finalize(self, **kwargs: Any) -> None:
        session_id = _ident(kwargs.get("session_id"))
        if session_id:
            self._end("other", session_id=session_id)

    def _session_reset(self, **kwargs: Any) -> None:
        session_id = _ident(kwargs.get("old_session_id")) or _ident(kwargs.get("session_id"))
        if session_id:
            self._end("other", session_id=session_id)

    def _session_delete(self, **kwargs: Any) -> None:
        session_id = _ident(kwargs.get("session_id"))
        if session_id:
            self._end("other", session_id=session_id)

    def _agent_loop_stopped(self, **kwargs: Any) -> None:
        session_id = _ident(kwargs.get("session_key")) or _ident(kwargs.get("session_id"))
        if session_id:
            self._end("other", session_id=session_id)

    def close(self) -> None:
        with self._lock:
            if self._closed:
                return
            self._closed = True
        self._end("other")
        atexit.unregister(self.close)
