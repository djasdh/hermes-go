"""在 execute_code 沙箱内使用的手机工具 SDK。

本模块只依赖 Python 标准库，可整份源码直接放进沙箱执行。它根据宿主授权的
schema 动态包装手机工具与分组操作：``Phone.tools()`` 返回短名称，
``Phone.describe(name)`` 返回 schema 副本，工具属性按 schema 自动生成签名与
文档；属性访问不暴露诊断工具、非手机工具或内部实现。

旧工具保留仅关键字参数与字典回执；带 ``action`` 枚举的分组暴露动作方法，首个
位置参数按操作约定绑定（默认 ``resource``）。成功信封的 ``data`` 会按返回契约
递归解码为可点属性、可按字典读取的快照对象、页对象或标量；普通字典即使带
``ref`` 也不会自动升级。资源对象传入 RPC 时只序列化 ``kind/ref/version``。
标准错误转为 ``PhoneError``；多模态信封解析文本回执并保留图像。
"""

from __future__ import annotations

import copy
import inspect
import json
import keyword

__all__ = ["Phone", "PhoneError"]

_RESERVED_NAMES = frozenset({"tools", "describe"})
_GROUP_NAMES = frozenset({
    "media",
    "video",
    "audio",
    "contacts",
    "calendar_list",
    "calendar",
    "notifications",
    "embedding",
    "vectors",
    "vision",
    "annotation",
    "resources",
})
_DIRECT_OPERATIONS = frozenset({"search", "embed"})
_RESOURCE_KINDS = frozenset({
    "image",
    "video",
    "audio",
    "contact",
    "contact_card",
    "event",
    "event_instance",
    "calendar_event",
    "notification",
    "notification_item",
    "embedding",
    "embedding_vector",
    "vector",
    "annotation",
    "annotation_entry",
    "album",
    "media",
    "media_file",
    "media_item",
    "frame",
    "frame_snapshot",
    "thumbnail",
    "thumbnail_ref",
    "segment",
    "audio_segment",
    "audio_clip",
    "track",
    "clip",
    "resource",
    "resource_snapshot",
    "snapshot",
    "file",
    "document",
    "person",
    "location",
    "vision",
    "vision_result",
    "meme",
})
_KIND_GROUPS = {
    "image": ("media",),
    "thumbnail": ("media",),
    "thumbnail_ref": ("media",),
    "album": ("media",),
    "media": ("media",),
    "media_file": ("media",),
    "media_item": ("media",),
    "frame": ("media", "video"),
    "frame_snapshot": ("media", "video"),
    "video": ("video", "media"),
    "audio": ("audio",),
    "audio_segment": ("audio",),
    "audio_clip": ("audio",),
    "segment": ("audio",),
    "track": ("audio",),
    "contact": ("contacts",),
    "contact_card": ("contacts",),
    "person": ("contacts",),
    "event": ("calendar_list", "calendar"),
    "event_instance": ("calendar_list", "calendar"),
    "calendar_event": ("calendar_list", "calendar"),
    "notification": ("notifications",),
    "notification_item": ("notifications",),
    "embedding": ("embedding", "vectors"),
    "embedding_vector": ("embedding", "vectors"),
    "vector": ("embedding", "vectors"),
    "annotation": ("annotation",),
    "annotation_entry": ("annotation",),
    "meme": ("vision", "annotation"),
}
_MAPPING_METHODS = frozenset({
    "get",
    "keys",
    "items",
    "values",
    "pop",
    "popitem",
    "clear",
    "copy",
    "setdefault",
    "fromkeys",
})
_CURSOR_NAMES = ("cursor", "page_cursor", "next_cursor", "after", "page_token")
_POSITIONAL_HINTS = (
    ("embedding", "text", ("text",)),
    ("vectors", "search", ("vector",)),
    ("embedding", "similarity", ("left", "right")),
    ("vectors", "similarity", ("left", "right")),
    ("embedding", "batch", ("inputs",)),
    ("resources", "resolve_batch", ("resources",)),
    ("resources", "validate_batch", ("resources",)),
)
_UNKNOWN = object()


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


def _hashable_value(value):
    if isinstance(value, dict):
        return tuple(sorted(
            (str(key), _hashable_value(item))
            for key, item in dict.items(value)
        ))
    if isinstance(value, (list, tuple)):
        return tuple(_hashable_value(item) for item in value)
    try:
        hash(value)
    except TypeError:
        return repr(value)
    return value


class _Record(dict):
    """同时支持点属性与字典读取的普通回执字典。"""

    __slots__ = ()

    def __getattribute__(self, name):
        if not name.startswith("_"):
            try:
                return dict.__getitem__(self, name)
            except KeyError:
                pass
        return dict.__getattribute__(self, name)

    def __getattr__(self, name):
        try:
            return dict.__getitem__(self, name)
        except KeyError:
            raise AttributeError(f"没有属性 {name!r}") from None

    def __hash__(self):
        return hash(_hashable_value(self))


class _Resource(_Record):
    """带身份与对象方法的资源快照；RPC 参数只传 kind/ref/version。"""

    __slots__ = ("_owner",)

    def __init__(self, data, owner=None):
        dict.__init__(self, data)
        object.__setattr__(self, "_owner", owner)

    def __getattribute__(self, name):
        if not name.startswith("_"):
            try:
                return dict.__getitem__(self, name)
            except KeyError:
                pass
            if name in _MAPPING_METHODS:
                return dict.__getattribute__(self, name)
            try:
                owner = object.__getattribute__(self, "_owner")
            except AttributeError:
                owner = None
            if owner is not None:
                method = owner._resource_method(self, name)
                if method is not None:
                    return method
        return dict.__getattribute__(self, name)

    def __getattr__(self, name):
        try:
            return dict.__getitem__(self, name)
        except KeyError:
            raise AttributeError(f"资源快照没有属性 {name!r}") from None

    def _identity(self):
        return (
            dict.get(self, "kind"),
            dict.get(self, "ref"),
            dict.get(self, "version"),
        )

    def __eq__(self, other):
        if isinstance(other, _Resource):
            return self._identity() == other._identity()
        if isinstance(other, dict):
            return dict.__eq__(self, other)
        return NotImplemented

    def __hash__(self):
        return hash(self._identity())

    def __repr__(self):
        return f"Resource({dict.__repr__(self)})"


class _Page:
    """单页结果；迭代与索引只访问当前页，.iter() 才按游标惰性翻页。"""

    __slots__ = (
        "_items",
        "_next_cursor",
        "_coverage",
        "_extra",
        "_owner",
        "_continuation",
    )

    def __init__(
        self,
        items,
        next_cursor=None,
        coverage=None,
        extra=None,
        owner=None,
        continuation=None,
    ):
        self._items = list(items)
        self._next_cursor = next_cursor
        self._coverage = coverage
        self._extra = dict(extra) if extra else {}
        self._owner = owner
        self._continuation = continuation

    @property
    def items(self):
        return self._items

    @property
    def next_cursor(self):
        return self._next_cursor

    @property
    def coverage(self):
        return self._coverage

    def __len__(self):
        return len(self._items)

    def __bool__(self):
        return bool(self._items)

    def __iter__(self):
        return iter(self._items)

    def __getitem__(self, key):
        if isinstance(key, str):
            if key == "items":
                return self._items
            if key == "next_cursor":
                return self._next_cursor
            if key == "coverage":
                return self._coverage
            if key in self._extra:
                return self._extra[key]
            raise KeyError(key)
        return self._items[key]

    def __getattr__(self, name):
        if not name.startswith("_") and name in self._extra:
            return self._extra[name]
        raise AttributeError(f"页对象没有属性 {name!r}")

    def __repr__(self):
        return (
            f"Page(items={self._items!r}, next_cursor={self._next_cursor!r}, "
            f"coverage={self._coverage!r})"
        )

    def iter(self):
        """返回惰性翻页迭代器；每次取下一页才调用一次 RPC。"""
        return self._iter_pages()

    def _iter_pages(self):
        for item in self._items:
            yield item
        cursor = self._next_cursor
        if not cursor:
            return
        seen = set()
        while cursor:
            if cursor in seen:
                raise PhoneError(
                    "INVALID_CURSOR",
                    "分页游标未前进",
                    "none",
                    {"cursor": cursor},
                )
            seen.add(cursor)
            continuation = self._continuation
            if continuation is None:
                raise PhoneError(
                    "INVALID_RESPONSE",
                    "分页结果缺少后续请求上下文",
                    "possible",
                    None,
                )
            page = continuation(cursor)
            if isinstance(page, list):
                for item in page:
                    yield item
                return
            if not isinstance(page, _Page):
                raise PhoneError(
                    "INVALID_RESPONSE",
                    "分页结果不是页对象",
                    "possible",
                    None,
                )
            following = page.next_cursor
            if following and (following == cursor or following in seen):
                raise PhoneError(
                    "INVALID_CURSOR",
                    "分页游标未前进",
                    "none",
                    {"cursor": following},
                )
            for item in page.items:
                yield item
            cursor = following


def _action_enum(schema):
    parameters = schema.get("parameters")
    if not isinstance(parameters, dict):
        return None
    properties = parameters.get("properties")
    if not isinstance(properties, dict):
        return None
    action = properties.get("action")
    if not isinstance(action, dict):
        return None
    values = action.get("enum")
    if not isinstance(values, list):
        return None
    actions = []
    for value in values:
        if isinstance(value, str) and _valid_parameter_name(value) and value not in actions:
            actions.append(value)
    return actions or None


def _cursor_property(properties):
    for name in _CURSOR_NAMES:
        if name in properties:
            return name
    for name in properties:
        if isinstance(name, str) and name.endswith("cursor"):
            return name
    return "cursor"


def _positional_keys(group, action, properties):
    candidates = None
    if group == "search":
        candidates = ("query",)
    elif group == "embed":
        candidates = ("resource", "image", "media", "object", "input")
    else:
        for hint_group, hint_action, hint_keys in _POSITIONAL_HINTS:
            if group == hint_group and action == hint_action:
                candidates = hint_keys
                break
        if candidates is None:
            if action == "similarity" and ("left" in properties or "right" in properties):
                candidates = ("left", "right")
            elif action == "text" and "text" in properties:
                candidates = ("text",)
            elif action == "search" and "vector" in properties:
                candidates = ("vector",)
            elif action == "batch" and "inputs" in properties:
                candidates = ("inputs",)
            elif action in ("resolve_batch", "validate_batch") and "resources" in properties:
                candidates = ("resources",)
            else:
                candidates = ("resource",)
    return tuple(key for key in candidates if key in properties)


def _properties_names(properties, required, names):
    result = []
    for name in names:
        if _valid_parameter_name(name) and name not in result:
            result.append(name)
    for name in required:
        if _valid_parameter_name(name) and name not in result:
            result.append(name)
    return result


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


def _build_action_doc(group, action, full_name, description, properties, required, names):
    text = description.strip() if isinstance(description, str) else ""
    if text:
        text = f"{text}\n操作：{action}"
    else:
        text = f"调用手机操作 {group}.{action}。"
    lines = [
        text,
        "",
        f"工具：{group}.{action}（RPC: {full_name}，action={action!r}）",
    ]
    if names:
        lines.append("参数（首个对象参数可按位置传入，其余为仅关键字参数）：")
    else:
        lines.append("（无参数）")
    for name in names:
        schema = properties.get(name)
        if not isinstance(schema, dict):
            schema = {}
        status = "必填" if name in required else "可选"
        label = _type_label(schema)
        item_desc = schema.get("description")
        suffix = f"：{item_desc}" if isinstance(item_desc, str) and item_desc else ""
        lines.append(f"  {name} ({label}, {status}){suffix}")
    lines.extend(["", f"完整 schema：phone.describe({group!r})"])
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


def _build_positional_signature(properties, required, positional_keys, names):
    parameters = []
    positional = set(positional_keys)
    for name in names:
        if name in positional:
            default = inspect.Parameter.empty if name in required else None
            parameters.append(
                inspect.Parameter(
                    name,
                    inspect.Parameter.POSITIONAL_OR_KEYWORD,
                    default=default,
                )
            )
    for name in names:
        if name not in positional:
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


def _is_resource_dict(value):
    if not isinstance(value, dict) or isinstance(value, _Resource):
        return False
    kind = value.get("kind")
    ref = value.get("ref")
    return (
        isinstance(kind, str)
        and bool(kind)
        and isinstance(ref, str)
        and bool(ref)
        and kind in _RESOURCE_KINDS
    )


def _is_page_dict(value):
    if not isinstance(value, dict) or not isinstance(value.get("items"), list):
        return False
    return "next_cursor" in value or "coverage" in value


def _decode_value(value, owner=None, top=False):
    if isinstance(value, dict):
        if _is_page_dict(value):
            extra = {}
            for key, item in value.items():
                if key not in ("items", "next_cursor", "coverage"):
                    extra[key] = _decode_value(item, owner)
            return _Page(
                [_decode_value(item, owner) for item in value["items"]],
                next_cursor=_decode_value(value.get("next_cursor"), owner),
                coverage=_decode_value(value.get("coverage"), owner),
                extra=extra,
                owner=owner,
            )
        if top and len(value) == 1 and "value" in value:
            return _decode_value(value["value"], owner)
        if _is_resource_dict(value):
            data = {}
            for key, item in value.items():
                data[key] = _decode_value(item, owner)
            return _Resource(data, owner)
        record = _Record()
        for key, item in value.items():
            record[key] = _decode_value(item, owner)
        return record
    if isinstance(value, list):
        return [_decode_value(item, owner) for item in value]
    if isinstance(value, tuple):
        return [_decode_value(item, owner) for item in value]
    return value


def _serialize_arg(value, active=None):
    if active is None:
        active = set()
    if value is None or isinstance(value, (bool, int, float, str)):
        return value
    if isinstance(value, _Resource):
        return {
            key: value[key]
            for key in ("kind", "ref", "version")
            if key in value
        }
    if isinstance(value, (dict, list, tuple)):
        ident = id(value)
        if ident in active:
            raise PhoneError(
                "INVALID_ARGUMENT",
                "参数包含循环引用",
                "none",
                None,
            )
        active.add(ident)
        try:
            if isinstance(value, dict):
                result = {}
                for key, item in dict.items(value):
                    if not isinstance(key, str):
                        raise PhoneError(
                            "INVALID_ARGUMENT",
                            "字典参数键必须是字符串",
                            "none",
                            None,
                        )
                    result[key] = _serialize_arg(item, active)
                return result
            return [_serialize_arg(item, active) for item in value]
        finally:
            active.discard(ident)
    raise PhoneError(
        "INVALID_ARGUMENT",
        f"不支持的参数类型: {type(value).__name__}",
        "none",
        None,
    )


def _prepare_arguments(arguments):
    prepared = {}
    for name, value in arguments.items():
        prepared[name] = _serialize_arg(value)
    return prepared


def _call_raw(call, owner, full_name, arguments):
    serialized = _prepare_arguments(arguments)
    raw = _invoke(call, full_name, serialized)
    return _decode_value(raw, owner, top=True)


def _build_tool(call, full_name, signature, doc, owner=None):
    def tool(*args, **kwargs):
        bound = signature.bind(*args, **kwargs)
        arguments = dict(bound.arguments)
        return _call_raw(call, owner, full_name, arguments)

    tool.__name__ = full_name[6:]
    tool.__qualname__ = f"Phone.{tool.__name__}"
    tool.__doc__ = doc
    tool.__signature__ = signature
    return tool


class _Group:
    """手机操作分组：动作方法来自同一 schema 的 action 枚举。"""

    __slots__ = (
        "_owner",
        "_name",
        "_full_name",
        "_schema",
        "_operations",
        "_methods",
        "_cursor_property",
        "_direct_method",
        "_direct_signature",
    )

    def __init__(self, owner, name, full_name, schema, actions):
        self._owner = owner
        self._name = name
        self._full_name = full_name
        self._schema = schema
        self._operations = {}
        self._methods = {}

        parameters = schema.get("parameters")
        if not isinstance(parameters, dict):
            parameters = {"type": "object", "properties": {}}
        properties = parameters.get("properties")
        if not isinstance(properties, dict):
            properties = {}
        required_raw = parameters.get("required")
        required_all = []
        if isinstance(required_raw, list):
            for item in required_raw:
                if isinstance(item, str) and item not in required_all:
                    required_all.append(item)

        action_properties = {
            key: value for key, value in properties.items() if key != "action"
        }
        action_required = [item for item in required_all if item != "action"]
        action_required_set = set(action_required)
        action_names = _properties_names(action_properties, action_required, list(action_properties))

        description = schema.get("description")
        if not isinstance(description, str):
            description = ""

        for action in actions:
            positional_keys = _positional_keys(name, action, action_properties)
            signature = _build_positional_signature(
                action_properties,
                action_required_set,
                positional_keys,
                action_names,
            )
            doc = _build_action_doc(
                name,
                action,
                full_name,
                description,
                action_properties,
                action_required_set,
                action_names,
            )
            operation = {
                "full_name": full_name,
                "group": name,
                "action": action,
                "properties": action_properties,
                "required": action_required_set,
                "positional": positional_keys,
                "signature": signature,
                "cursor_property": _cursor_property(action_properties),
            }
            self._operations[action] = operation
            self._methods[action] = self._make_action_method(operation, doc, signature)

        self._cursor_property = _cursor_property(action_properties)
        direct_properties = dict(properties)
        direct_required = set(required_all)
        direct_required.discard("action")
        direct_names = _properties_names(direct_properties, list(direct_required), list(properties))
        if "action" in direct_properties and "action" not in direct_names:
            direct_names.append("action")
        direct_signature = _build_signature(direct_properties, direct_required, direct_names)
        direct_doc = _build_doc(
            name,
            full_name,
            description,
            direct_properties,
            direct_required,
            direct_names,
        )
        direct_operation = {
            "full_name": full_name,
            "group": name,
            "action": None,
            "properties": direct_properties,
            "required": direct_required,
            "positional": (),
            "signature": direct_signature,
            "cursor_property": _cursor_property(direct_properties),
        }
        self._direct_method = self._make_action_method(direct_operation, direct_doc, direct_signature)
        self._direct_signature = direct_signature

    def _make_action_method(self, operation, doc, signature):
        owner = self._owner

        def method(*args, **kwargs):
            bound = signature.bind(*args, **kwargs)
            arguments = dict(bound.arguments)
            if operation["action"] is not None:
                arguments["action"] = operation["action"]
            return owner._call_operation(operation, arguments)

        method.__name__ = operation["action"] or self._name
        method.__qualname__ = (
            f"Phone.{self._name}.{operation['action']}"
            if operation["action"] is not None
            else f"Phone.{self._name}"
        )
        method.__doc__ = doc
        method.__signature__ = signature
        return method

    @property
    def __signature__(self):
        return self._direct_signature

    def __getattr__(self, name):
        if name.startswith("_"):
            raise AttributeError(f"Phone.{self._name} 没有属性 {name!r}")
        if name in self._methods:
            return self._methods[name]
        if name == "iter" and "list" in self._operations and "iter" not in self._operations:
            return self._make_iter()
        raise AttributeError(f"Phone.{self._name} 没有操作 {name!r}")

    def __call__(self, *args, **kwargs):
        return self._direct_method(*args, **kwargs)

    def __dir__(self):
        names = set(object.__dir__(self))
        names = {item for item in names if not item.startswith("_")}
        names.update(self._methods)
        if "list" in self._operations and "iter" not in self._operations:
            names.add("iter")
        return sorted(names)

    def __repr__(self):
        actions = tuple(self._operations)
        return f"PhoneGroup({self._name!r}, actions={actions!r})"

    def _make_iter(self):
        operation = self._operations["list"]
        signature = operation["signature"]
        owner = self._owner

        def iterate(*args, **kwargs):
            bound = signature.bind(*args, **kwargs)
            base_arguments = dict(bound.arguments)
            base_arguments["action"] = "list"

            def generator():
                arguments = dict(base_arguments)
                seen = set()
                previous = None
                while True:
                    page = owner._call_operation(operation, arguments)
                    if isinstance(page, list):
                        for item in page:
                            yield item
                        return
                    if not isinstance(page, _Page):
                        yield page
                        return
                    following = page.next_cursor
                    if following and previous is not None and (
                        following == previous or following in seen
                    ):
                        raise PhoneError(
                            "INVALID_CURSOR",
                            "分页游标未前进",
                            "none",
                            {"cursor": following},
                        )
                    for item in page.items:
                        yield item
                    if not following:
                        return
                    if following in seen:
                        raise PhoneError(
                            "INVALID_CURSOR",
                            "分页游标未前进",
                            "none",
                            {"cursor": following},
                        )
                    seen.add(following)
                    previous = following
                    arguments = dict(arguments)
                    arguments[operation["cursor_property"]] = following

            return generator()

        iterate.__name__ = "iter"
        iterate.__qualname__ = f"Phone.{self._name}.iter"
        iterate.__doc__ = f"按 {self._name}.list 的 next_cursor 惰性遍历全部分页。"
        iterate.__signature__ = signature
        return iterate


class Phone:
    """手机工具代理；工具短名称与分组操作以只读属性形式动态提供。"""

    __slots__ = (
        "__entries",
        "__names",
        "__groups",
        "__aliases",
        "__call",
    )

    def __init__(self, schemas, call):
        if not isinstance(schemas, (list, tuple)):
            raise TypeError("schemas 必须是列表")
        if not callable(call):
            raise TypeError("call 必须是可调用对象")

        entries = {}
        names = []
        groups = {}
        aliases = {}
        object.__setattr__(self, "_Phone__call", call)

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
            actions = _action_enum(stored_schema)
            if short_name in _GROUP_NAMES and actions:
                group = _Group(self, short_name, full_name, stored_schema, actions)
                groups[short_name] = group
                entries[short_name] = (full_name, stored_schema, group)
                names.append(short_name)
                continue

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

            if short_name in _DIRECT_OPERATIONS:
                positional_keys = _positional_keys(short_name, None, properties)
                names_in_order = _properties_names(properties, required, list(properties))
                signature = _build_positional_signature(
                    properties,
                    required_set,
                    positional_keys,
                    names_in_order,
                )
                description = stored_schema.get("description")
                if not isinstance(description, str):
                    description = ""
                doc = _build_action_doc(
                    short_name,
                    short_name,
                    full_name,
                    description,
                    properties,
                    required_set,
                    names_in_order,
                )
                operation = {
                    "full_name": full_name,
                    "group": short_name,
                    "action": None,
                    "properties": properties,
                    "required": required_set,
                    "positional": positional_keys,
                    "signature": signature,
                    "cursor_property": _cursor_property(properties),
                }
                action_enum = actions

                def make_direct(
                    operation=operation,
                    signature=signature,
                    doc=doc,
                    action_enum=action_enum,
                    short=short_name,
                    direct_properties=properties,
                    parameter_names=names_in_order,
                    owner=self,
                ):
                    def direct(*args, **kwargs):
                        bound = signature.bind(*args, **kwargs)
                        arguments = dict(bound.arguments)
                        if (
                            action_enum
                            and "action" not in arguments
                            and "action" in direct_properties
                            and "action" not in parameter_names
                        ):
                            arguments["action"] = action_enum[0]
                        return owner._call_operation(operation, arguments)

                    direct.__name__ = short
                    direct.__qualname__ = f"Phone.{short}"
                    direct.__doc__ = doc
                    direct.__signature__ = signature
                    return direct

                tool = make_direct()
                entries[short_name] = (full_name, stored_schema, tool)
                names.append(short_name)
                continue

            names_in_order = _properties_names(properties, required, list(properties))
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
                _build_tool(call, full_name, signature, doc, self),
            )
            names.append(short_name)

        for group_name, alias in (("calendar_list", "calendar"), ("calendar", "calendar_list")):
            if group_name in groups and alias not in entries and alias not in aliases:
                aliases[alias] = groups[group_name]

        embedding = groups.get("embedding")
        if embedding is not None and "embed" not in entries and "embed" not in aliases:
            embed_method = embedding._methods.get("embed")
            if embed_method is not None:
                aliases["embed"] = embed_method

        object.__setattr__(self, "_Phone__entries", entries)
        object.__setattr__(self, "_Phone__names", tuple(names))
        object.__setattr__(self, "_Phone__groups", groups)
        object.__setattr__(self, "_Phone__aliases", aliases)

    def _call_operation(self, operation, arguments):
        call = object.__getattribute__(self, "_Phone__call")
        result = _call_raw(call, self, operation["full_name"], arguments)
        if isinstance(result, _Page):
            cursor_property = operation.get("cursor_property") or "cursor"
            owner = self

            def continuation(cursor):
                next_arguments = dict(arguments)
                next_arguments[cursor_property] = cursor
                return owner._call_operation(operation, next_arguments)

            result._continuation = continuation
        return result

    def _resource_method(self, resource, name):
        if not isinstance(name, str) or name.startswith("_"):
            return None
        groups = object.__getattribute__(self, "_Phone__groups")
        kind = dict.get(resource, "kind") if isinstance(resource, dict) else None
        candidates = _KIND_GROUPS.get(kind, ())

        if name == "similarity":
            for group_name in ("embedding", "vectors"):
                group = groups.get(group_name)
                if group is not None and "similarity" in group._operations:
                    return self._bind_resource_operation(group, "similarity", resource)
            for group in groups.values():
                if "similarity" in group._operations:
                    return self._bind_resource_operation(group, "similarity", resource)
            return None

        for group_name in candidates:
            group = groups.get(group_name)
            if group is None:
                continue
            if name in group._methods:
                operation = group._operations[name]
                if self._accepts_resource(operation):
                    return self._bind_resource_operation(group, name, resource)
            if kind == "video" and name == "audio":
                audio_group = groups.get("audio")
                if audio_group is not None:
                    for action in ("audio", "extract", "segment"):
                        if action in audio_group._operations:
                            operation = audio_group._operations[action]
                            if self._accepts_resource(operation):
                                return self._bind_resource_operation(audio_group, action, resource)
            if kind == "video" and name == "tracks":
                audio_group = groups.get("audio")
                if audio_group is not None and "tracks" in audio_group._operations:
                    operation = audio_group._operations["tracks"]
                    if self._accepts_resource(operation):
                        return self._bind_resource_operation(audio_group, "tracks", resource)

        matches = []
        for group in groups.values():
            operation = group._operations.get(name)
            if operation is not None and self._accepts_resource(operation):
                matches.append((group, name))
        if len(matches) == 1:
            group, action = matches[0]
            return self._bind_resource_operation(group, action, resource)
        return None

    @staticmethod
    def _accepts_resource(operation):
        return (
            "resource" in operation["properties"]
            or (operation["positional"] and operation["positional"][0] == "resource")
        )

    def _bind_resource_operation(self, group, action, resource):
        def bound(*args, **kwargs):
            operation = group._operations[action]
            method = group._methods[action]
            if operation["positional"]:
                return method(resource, *args, **kwargs)
            if "resource" in operation["properties"]:
                if args:
                    raise TypeError(
                        f"Phone.{group._name}.{action} 不接受额外位置参数"
                    )
                return method(resource=resource, **kwargs)
            raise AttributeError(
                f"Phone.{group._name}.{action} 不接收资源对象"
            )

        bound.__name__ = action
        bound.__qualname__ = f"Phone.{group._name}.{action}"
        return bound

    def tools(self):
        """返回当前授权的手机工具短名称列表。"""
        return list(object.__getattribute__(self, "_Phone__names"))

    def describe(self, name):
        """返回指定短名称工具或分组/操作的 schema 副本。"""
        if not isinstance(name, str):
            raise TypeError("工具名必须是字符串")
        entries = object.__getattribute__(self, "_Phone__entries")
        entry = entries.get(name)
        if entry is not None:
            return _copy_value(entry[1])
        aliases = object.__getattribute__(self, "_Phone__aliases")
        group = aliases.get(name)
        if group is not None:
            return _copy_value(group._schema)
        if "." in name:
            group_name, _, action = name.partition(".")
            group = object.__getattribute__(self, "_Phone__groups").get(group_name)
            if group is None:
                group = aliases.get(group_name)
            if group is not None and action in group._operations:
                schema = _copy_value(group._schema)
                parameters = schema.get("parameters")
                if isinstance(parameters, dict):
                    properties = parameters.get("properties")
                    if isinstance(properties, dict):
                        action_schema = properties.get("action")
                        if isinstance(action_schema, dict):
                            action_schema["enum"] = [action]
                return schema
        raise KeyError(name)

    def __getattr__(self, name):
        entries = object.__getattribute__(self, "_Phone__entries")
        entry = entries.get(name)
        if entry is not None:
            return entry[2]
        aliases = object.__getattribute__(self, "_Phone__aliases")
        if name in aliases:
            return aliases[name]
        raise AttributeError(f"Phone 没有属性 {name!r}")

    def __setattr__(self, name, value):
        raise AttributeError("Phone 属性只读")

    def __delattr__(self, name):
        raise AttributeError("Phone 属性只读")

    def __dir__(self):
        names = set(object.__dir__(self))
        names = {item for item in names if not item.startswith("_Phone__")}
        names.update(object.__getattribute__(self, "_Phone__names"))
        names.update(object.__getattribute__(self, "_Phone__aliases"))
        return sorted(names)

    def __repr__(self):
        return f"Phone(tools={self.tools()!r})"
