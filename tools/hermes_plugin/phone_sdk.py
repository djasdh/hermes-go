"""在 execute_code 沙箱内使用的手机工具 SDK。

本模块只依赖 Python 标准库，可整份源码直接放进沙箱执行。它根据宿主授权的
schema 动态包装手机工具：``Phone.tools()`` 返回短名称，``Phone.describe(name)``
返回 schema 副本，工具属性按 schema 自动生成仅关键字参数签名与文档；属性访问
不暴露诊断工具、非手机工具或内部实现。

调用宿主提供的 ``call(full_name, args)`` 后，成功信封的 ``data`` 直接返回；
标准错误转为 ``PhoneError``；多模态信封会解析其中的文本回执并保留图像。
"""

from __future__ import annotations

import copy
import inspect
import json
import keyword

__all__ = ["Phone", "PhoneError"]

_RESERVED_NAMES = frozenset({"tools", "describe"})


class PhoneError(Exception):
    """手机工具调用错误，字段与宿主标准错误回执一致。"""

    __slots__ = ("code", "message", "effect", "details")

    def __init__(
        self,
        code: str,
        message: str,
        effect: str = "none",
        details: object = None,
    ) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.effect = effect
        self.details = details


def _copy_value(value):
    try:
        return copy.deepcopy(value)
    except Exception:
        if isinstance(value, dict):
            return dict(value)
        if isinstance(value, list):
            return list(value)
        return value


def _valid_parameter_name(name):
    return (
        isinstance(name, str)
        and bool(name)
        and name.isidentifier()
        and not keyword.iskeyword(name)
    )


def _type_label(schema):
    if not isinstance(schema, dict):
        return "any"
    kind = schema.get("type")
    if isinstance(kind, str) and kind:
        return kind
    if isinstance(kind, list):
        labels = [item for item in kind if isinstance(item, str) and item]
        if labels:
            return " | ".join(labels)
    if isinstance(schema.get("enum"), list):
        return "enum"
    return "any"


def _build_doc(short_name, full_name, description, properties, required, names):
    text = description.strip() if isinstance(description, str) else ""
    if not text:
        text = f"调用手机工具 {short_name}。"
    lines = [
        text,
        "",
        f"工具：{short_name}（RPC: {full_name}）",
        "所有参数均为仅关键字参数：",
    ]
    if not names:
        lines.append("  （无参数）")
    for name in names:
        schema = properties.get(name)
        if not isinstance(schema, dict):
            schema = {}
        status = "必填" if name in required else "可选"
        label = _type_label(schema)
        item_desc = schema.get("description")
        suffix = f"：{item_desc}" if isinstance(item_desc, str) and item_desc else ""
        lines.append(f"  {name} ({label}, {status}){suffix}")
    lines.extend(["", f"完整 schema：phone.describe({short_name!r})"])
    return "\n".join(lines)


def _build_signature(properties, required, names):
    parameters = []
    for name in names:
        default = inspect.Parameter.empty if name in required else None
        parameters.append(
            inspect.Parameter(
                name,
                inspect.Parameter.KEYWORD_ONLY,
                default=default,
            )
        )
    return inspect.Signature(parameters=parameters)


def _raise_error(error):
    if isinstance(error, dict):
        code = error.get("code")
        message = error.get("message")
        effect = error.get("effect")
        details = error.get("details")
        if not isinstance(code, str) or not code:
            code = "INTERNAL_ERROR"
        if not isinstance(message, str) or not message:
            message = "手机工具执行失败"
        if not isinstance(effect, str) or not effect:
            effect = "possible"
        raise PhoneError(code, message, effect, details)
    if isinstance(error, str):
        raise PhoneError("RPC_ERROR", error or "手机工具执行失败", "none", None)
    raise PhoneError("RPC_ERROR", "手机工具执行失败", "possible", None)


def _normalize_image(part):
    if isinstance(part, dict):
        info = _copy_value(part)
    else:
        info = {"type": "image", "value": _copy_value(part)}
    url = None
    image_url = info.get("image_url")
    if isinstance(image_url, str):
        url = image_url
    elif isinstance(image_url, dict):
        candidate = image_url.get("url")
        if isinstance(candidate, str):
            url = candidate
    if url is None:
        candidate = info.get("url")
        if isinstance(candidate, str):
            url = candidate
    if url is None:
        data = info.get("data")
        mime = info.get("mimeType") or info.get("mime_type")
        if (
            isinstance(data, str)
            and data
            and isinstance(mime, str)
            and mime.startswith("image/")
        ):
            url = f"data:{mime};base64,{data}"
    if url is not None:
        info.setdefault("url", url)
        if url.startswith("data:") and "," in url:
            header, payload = url.split(",", 1)
            if ";base64" in header:
                mime = header[5:].split(";")[0]
                if mime:
                    info.setdefault("mimeType", mime)
                info.setdefault("data", payload)
                info.setdefault("type", "image")
    return info, url


def _attach_images(data, image_parts):
    if not image_parts:
        return data
    result = dict(data) if isinstance(data, dict) else {}
    images = []
    urls = []
    for part in image_parts:
        info, url = _normalize_image(part)
        images.append(info)
        if url is not None:
            urls.append(url)
    result["images"] = images
    first = _copy_value(images[0])
    existing = result.get("image")
    if isinstance(existing, dict):
        merged = dict(existing)
        for key, value in first.items():
            if key not in merged or key in (
                "type",
                "url",
                "image_url",
                "data",
                "mimeType",
            ):
                merged[key] = value
        result["image"] = merged
    else:
        result["image"] = first
    if urls:
        result.setdefault("image_url", urls[0])
    return result


def _decode_multimodal(envelope):
    content = envelope.get("content")
    if not isinstance(content, list):
        raise PhoneError(
            "INVALID_RESPONSE", "多模态结果缺少 content", "possible", None
        )
    texts = []
    images = []
    for part in content:
        if not isinstance(part, dict):
            continue
        kind = part.get("type")
        if kind == "text" and isinstance(part.get("text"), str):
            texts.append(part["text"])
        elif kind in ("image_url", "image") or "image_url" in part:
            images.append(part)
    if not texts and not images:
        raise PhoneError(
            "INVALID_RESPONSE", "多模态结果缺少内容", "possible", None
        )
    data = {}
    text = "".join(texts)
    if text.strip():
        try:
            parsed = json.loads(text)
        except (ValueError, TypeError):
            raise PhoneError(
                "INVALID_RESPONSE",
                "多模态结果文本不是合法 JSON",
                "possible",
                None,
            ) from None
        data = _decode_response(parsed)
    return _attach_images(data, images)


def _decode_response(raw):
    if isinstance(raw, str):
        try:
            raw = json.loads(raw)
        except (ValueError, TypeError):
            raise PhoneError(
                "RPC_ERROR", raw or "手机工具执行失败", "none", None
            ) from None
    if not isinstance(raw, dict):
        raise PhoneError(
            "RPC_ERROR", "手机工具返回格式无效", "possible", None
        )
    if raw.get("_multimodal") is True:
        return _decode_multimodal(raw)
    if "success" in raw:
        if raw.get("success") is True:
            data = raw.get("data")
            if not isinstance(data, dict):
                raise PhoneError(
                    "INVALID_RESPONSE",
                    "手机工具返回的 data 不是对象",
                    "possible",
                    None,
                )
            return data
        error = raw.get("error")
        if error is not None:
            _raise_error(error)
        raise PhoneError(
            "RPC_ERROR", "手机工具调用失败", "possible", None
        )
    if "error" in raw:
        _raise_error(raw.get("error"))
    raise PhoneError(
        "RPC_ERROR", "手机工具返回格式无效", "possible", None
    )


def _invoke(call, full_name, args):
    try:
        raw = call(full_name, args)
    except PhoneError:
        raise
    except Exception as error:
        message = str(error) or type(error).__name__
        raise PhoneError("RPC_ERROR", message, "possible", None) from None
    return _decode_response(raw)


def _build_tool(call, full_name, signature, doc):
    def tool(*args, **kwargs):
        bound = signature.bind(*args, **kwargs)
        arguments = dict(bound.arguments)
        return _invoke(call, full_name, arguments)

    tool.__name__ = full_name[6:]
    tool.__qualname__ = f"Phone.{tool.__name__}"
    tool.__doc__ = doc
    tool.__signature__ = signature
    return tool


class Phone:
    """手机工具代理；工具短名称以只读属性形式动态提供。"""

    __slots__ = ("__entries", "__names")

    def __init__(self, schemas, call):
        if not isinstance(schemas, (list, tuple)):
            raise TypeError("schemas 必须是列表")
        if not callable(call):
            raise TypeError("call 必须是可调用对象")

        entries = {}
        names = []
        for item in schemas:
            if not isinstance(item, dict):
                continue
            full_name = item.get("name")
            if not isinstance(full_name, str) or not full_name.startswith("phone_"):
                continue
            short_name = full_name[6:]
            if not short_name or short_name.casefold() == "diagnostics":
                continue
            if short_name in _RESERVED_NAMES:
                continue
            if short_name.startswith("_"):
                continue
            if not _valid_parameter_name(short_name):
                continue
            if short_name in entries:
                continue

            stored_schema = _copy_value(item)
            parameters = stored_schema.get("parameters")
            if not isinstance(parameters, dict):
                parameters = {"type": "object", "properties": {}}
            properties = parameters.get("properties")
            if not isinstance(properties, dict):
                properties = {}
            required_raw = parameters.get("required")
            required = []
            if isinstance(required_raw, list):
                for name in required_raw:
                    if isinstance(name, str) and name not in required:
                        required.append(name)
            required_set = set(required)

            names_in_order = []
            for name in properties:
                if _valid_parameter_name(name) and name not in names_in_order:
                    names_in_order.append(name)
            for name in required:
                if _valid_parameter_name(name) and name not in names_in_order:
                    names_in_order.append(name)

            description = stored_schema.get("description")
            if not isinstance(description, str):
                description = ""
            signature = _build_signature(properties, required_set, names_in_order)
            doc = _build_doc(
                short_name,
                full_name,
                description,
                properties,
                required_set,
                names_in_order,
            )
            entries[short_name] = (
                full_name,
                stored_schema,
                _build_tool(call, full_name, signature, doc),
            )
            names.append(short_name)

        object.__setattr__(self, "_Phone__entries", entries)
        object.__setattr__(self, "_Phone__names", tuple(names))

    def tools(self):
        """返回当前授权的手机工具短名称列表。"""
        return list(object.__getattribute__(self, "_Phone__names"))

    def describe(self, name):
        """返回指定短名称工具的 schema 副本。"""
        if not isinstance(name, str):
            raise TypeError("工具名必须是字符串")
        entries = object.__getattribute__(self, "_Phone__entries")
        entry = entries.get(name)
        if entry is None:
            raise KeyError(name)
        return _copy_value(entry[1])

    def __getattr__(self, name):
        entries = object.__getattribute__(self, "_Phone__entries")
        entry = entries.get(name)
        if entry is not None:
            return entry[2]
        raise AttributeError(f"Phone 没有属性 {name!r}")

    def __setattr__(self, name, value):
        raise AttributeError("Phone 属性只读")

    def __delattr__(self, name):
        raise AttributeError("Phone 属性只读")

    def __dir__(self):
        names = set(object.__dir__(self))
        names = {item for item in names if not item.startswith("_Phone__")}
        names.update(object.__getattribute__(self, "_Phone__names"))
        return sorted(names)

    def __repr__(self):
        return f"Phone(tools={self.tools()!r})"
