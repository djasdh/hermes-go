"""在 execute_code 沙箱内使用的手机工具 SDK。

只依赖 Python 标准库，可整份源码注入沙箱。按授权 schema 动态包装原手机工具和
分组操作：原工具保持仅关键字签名并原样返回 data；分组暴露 action 方法，优先
使用可选的 ``sdk: {namespace, actions}`` 元数据生成签名与帮助，缺失时回退到
``parameters.properties.action.enum``。资源快照可点属性/按字典读取，传入 RPC
时只序列化 ``kind/ref/version``；普通字典不会升级。页对象支持惰性翻页，标量
``{value}`` 拆出。``phone.embed`` 按对象 kind 分派到 embedding.text/image/audio。
"""

from __future__ import annotations

import copy
import inspect
import json
import keyword

__all__ = ["Phone", "PhoneError"]

_RESERVED_LABELS = frozenset({"tools", "describe"})
_GROUP_LABELS = frozenset({
    "media", "video", "audio", "contacts", "calendar_list", "calendar",
    "notifications", "embedding", "vectors", "vision", "annotation",
    "resources", "models", "permissions", "index",
})
_RESOURCE_KINDS = frozenset((
    "image video audio contact contact_card event event_instance calendar_event "
    "notification notification_item embedding embedding_vector vector annotation "
    "annotation_entry album media media_file media_item frame frame_snapshot "
    "thumbnail thumbnail_ref segment audio_segment audio_clip track clip resource "
    "resource_snapshot snapshot file document person location vision vision_result meme "
    "index_source index_job"
).split())
_KIND_GROUPS = {
    "image": ("media", "video"), "video": ("video", "media"),
    "audio": ("audio",), "contact": ("contacts",), "person": ("contacts",),
    "event": ("calendar_list", "calendar"),
    "notification": ("notifications",),
    "embedding": ("embedding", "vectors"), "vector": ("embedding", "vectors"),
    "annotation": ("annotation",), "album": ("media",), "media": ("media",),
    "frame": ("media", "video"), "thumbnail": ("media",),
    "segment": ("audio",), "track": ("audio",), "meme": ("vision", "annotation"),
    "index_source": ("index",), "index_job": ("index",),
}
for _alias, _base in {
    "contact_card": "contact", "event_instance": "event", "calendar_event": "event",
    "notification_item": "notification", "embedding_vector": "embedding",
    "annotation_entry": "annotation", "media_file": "media", "media_item": "media",
    "frame_snapshot": "frame", "thumbnail_ref": "thumbnail",
    "audio_segment": "segment", "audio_clip": "segment", "clip": "segment",
}.items():
    _KIND_GROUPS[_alias] = _KIND_GROUPS[_base]
_MAPPING_METHODS = frozenset({
    "get", "keys", "items", "values", "pop", "popitem", "clear", "copy",
    "setdefault", "fromkeys",
})
_CURSOR_NAMES = ("cursor", "page_cursor", "next_cursor", "after", "page_token")
_EMBED_IMAGE_KINDS = frozenset({"image", "frame", "thumbnail"})
_EMBED_AUDIO_KINDS = frozenset({
    "audio", "audio_segment", "audio_clip", "segment", "clip", "track",
})


class PhoneError(Exception):
    """手机工具调用错误，字段与宿主标准错误回执一致。"""

    __slots__ = ("code", "message", "effect", "details")

    def __init__(self, code, message, effect="none", details=None):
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


def _valid_name(name):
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
    """普通回执字典：可点属性、可按字典读取。"""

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
    """资源快照；序列化只保留 kind/ref/version，可按对象方法继续调用。"""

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
    """单页结果；迭代当前页，.iter() 按 next_cursor 惰性翻页。"""

    __slots__ = ("_items", "_next_cursor", "_coverage", "_extra", "_owner", "_continuation")

    def __init__(self, items, next_cursor=None, coverage=None, extra=None,
                 owner=None, continuation=None):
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
                raise PhoneError("INVALID_CURSOR", "分页游标未前进", "none", {"cursor": cursor})
            seen.add(cursor)
            continuation = self._continuation
            if continuation is None:
                raise PhoneError("INVALID_RESPONSE", "分页结果缺少后续请求上下文", "possible", None)
            page = continuation(cursor)
            if isinstance(page, list):
                for item in page:
                    yield item
                return
            if not isinstance(page, _Page):
                raise PhoneError("INVALID_RESPONSE", "分页结果不是页对象", "possible", None)
            following = page.next_cursor
            if following and (following == cursor or following in seen):
                raise PhoneError("INVALID_CURSOR", "分页游标未前进", "none", {"cursor": following})
            for item in page.items:
                yield item
            cursor = following


def _build_doc(label, full_name, description, properties, required, names, *,
               action=None, accepts=None, returns=None, positional=()):
    text = description.strip() if isinstance(description, str) else ""
    if not text:
        text = f"调用手机工具 {label}。"
    suffix = f"，action={action!r}" if action is not None else ""
    lines = [text, "", f"工具：{label}（RPC: {full_name}{suffix}）"]
    if returns:
        lines.append(f"返回：{returns}")
    if accepts:
        lines.append("接收：" + "、".join(str(item) for item in accepts))
    lines.append("参数：")
    if not names:
        lines.append("  （无参数）")
    positional_set = set(positional)
    for name in names:
        schema = properties.get(name)
        if not isinstance(schema, dict):
            schema = {}
        status = "必填" if name in required else "可选"
        label_type = _type_label(schema)
        hint = "，可按位置传入" if name in positional_set else ""
        item_desc = schema.get("description")
        desc = f"：{item_desc}" if isinstance(item_desc, str) and item_desc else ""
        lines.append(f"  {name} ({label_type}, {status}{hint}){desc}")
    lines.extend(["", f"完整 schema：phone.describe({label.split('.')[0]!r})"])
    return "\n".join(lines)


def _build_signature(properties, required, names, positional=()):
    positional_set = set(positional)
    params = []
    for name in names:
        if name in positional_set:
            default = inspect.Parameter.empty if name in required else None
            params.append(inspect.Parameter(name, inspect.Parameter.POSITIONAL_OR_KEYWORD, default=default))
    for name in names:
        if name not in positional_set:
            default = inspect.Parameter.empty if name in required else None
            params.append(inspect.Parameter(name, inspect.Parameter.KEYWORD_ONLY, default=default))
    return inspect.Signature(parameters=params)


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
        if (isinstance(data, str) and data and isinstance(mime, str)
                and mime.startswith("image/")):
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
            if key not in merged or key in ("type", "url", "image_url", "data", "mimeType"):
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
        raise PhoneError("INVALID_RESPONSE", "多模态结果缺少 content", "possible", None)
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
        raise PhoneError("INVALID_RESPONSE", "多模态结果缺少内容", "possible", None)
    data = {}
    text = "".join(texts)
    if text.strip():
        try:
            parsed = json.loads(text)
        except (ValueError, TypeError):
            raise PhoneError("INVALID_RESPONSE", "多模态结果文本不是合法 JSON", "possible", None) from None
        data = _decode_response(parsed)
    return _attach_images(data, images)


def _decode_response(raw):
    if isinstance(raw, str):
        try:
            raw = json.loads(raw)
        except (ValueError, TypeError):
            raise PhoneError("RPC_ERROR", raw or "手机工具执行失败", "none", None) from None
    if not isinstance(raw, dict):
        raise PhoneError("RPC_ERROR", "手机工具返回格式无效", "possible", None)
    if raw.get("_multimodal") is True:
        return _decode_multimodal(raw)
    if "success" in raw:
        if raw.get("success") is True:
            data = raw.get("data")
            if not isinstance(data, dict):
                raise PhoneError("INVALID_RESPONSE", "手机工具返回的 data 不是对象", "possible", None)
            return data
        error = raw.get("error")
        if error is not None:
            _raise_error(error)
        raise PhoneError("RPC_ERROR", "手机工具调用失败", "possible", None)
    if "error" in raw:
        _raise_error(raw.get("error"))
    raise PhoneError("RPC_ERROR", "手机工具返回格式无效", "possible", None)


def _invoke(call, full_name, args):
    try:
        raw = call(full_name, args)
    except PhoneError:
        raise
    except Exception as error:
        raise PhoneError("RPC_ERROR", str(error) or type(error).__name__, "possible", None) from None
    return _decode_response(raw)


def _serialize_arg(value, active=None):
    if active is None:
        active = set()
    if value is None or isinstance(value, (bool, int, float, str)):
        return value
    if isinstance(value, _Resource):
        return {key: value[key] for key in ("kind", "ref", "version") if key in value}
    if isinstance(value, (dict, list, tuple)):
        ident = id(value)
        if ident in active:
            raise PhoneError("INVALID_ARGUMENT", "参数包含循环引用", "none", None)
        active.add(ident)
        try:
            if isinstance(value, dict):
                result = {}
                for key, item in dict.items(value):
                    if not isinstance(key, str):
                        raise PhoneError("INVALID_ARGUMENT", "字典参数键必须是字符串", "none", None)
                    result[key] = _serialize_arg(item, active)
                return result
            return [_serialize_arg(item, active) for item in value]
        finally:
            active.discard(ident)
    raise PhoneError("INVALID_ARGUMENT", f"不支持的参数类型: {type(value).__name__}", "none", None)


def _decode_value(value, owner=None, top=False):
    if isinstance(value, dict):
        if isinstance(value.get("items"), list) and ("next_cursor" in value or "coverage" in value):
            extra = {
                key: _decode_value(item, owner)
                for key, item in value.items()
                if key not in ("items", "next_cursor", "coverage")
            }
            return _Page(
                [_decode_value(item, owner) for item in value["items"]],
                next_cursor=_decode_value(value.get("next_cursor"), owner),
                coverage=_decode_value(value.get("coverage"), owner),
                extra=extra, owner=owner,
            )
        if top and len(value) == 1 and "value" in value:
            return _decode_value(value["value"], owner)
        kind = value.get("kind")
        ref = value.get("ref")
        if isinstance(kind, str) and kind in _RESOURCE_KINDS and isinstance(ref, str) and ref:
            return _Resource({key: _decode_value(item, owner) for key, item in value.items()}, owner)
        record = _Record()
        for key, item in value.items():
            record[key] = _decode_value(item, owner)
        return record
    if isinstance(value, (list, tuple)):
        return [_decode_value(item, owner) for item in value]
    return value


def _call_operation(call, owner, operation, arguments):
    serialized = {name: _serialize_arg(value) for name, value in arguments.items()}
    result = _decode_value(_invoke(call, operation["full_name"], serialized), owner, top=True)
    if isinstance(result, _Page):
        cursor_prop = operation["cursor_property"]

        def continuation(cursor):
            next_args = dict(arguments)
            next_args[cursor_prop] = cursor
            return _call_operation(call, owner, operation, next_args)

        result._continuation = continuation
    return result


class _Group:
    """操作分组：可像旧工具一样按 schema 调用，也可用 action 方法。"""

    def __init__(self, owner, name, full_name, schema):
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

        sdk = schema.get("sdk")
        if not isinstance(sdk, dict):
            sdk = {}
        meta_actions = sdk.get("actions")
        if not isinstance(meta_actions, dict):
            meta_actions = {}
        actions = _action_enum(schema) or list(meta_actions)
        description = schema.get("description") if isinstance(schema.get("description"), str) else ""
        self.__name__ = name
        self.__qualname__ = f"Phone.{name}"

        for action in actions:
            meta = meta_actions.get(action)
            meta = meta if isinstance(meta, dict) else None
            if meta is not None:
                raw_names = meta.get("parameters")
                if not isinstance(raw_names, (list, tuple)):
                    raw_names = [key for key in properties if key != "action"]
                names = [item for item in raw_names if item != "action" and _valid_name(item)]
                for item in meta.get("required") or ():
                    if _valid_name(item) and item != "action" and item not in names:
                        names.append(item)
                required = {
                    item for item in (meta.get("required") or ())
                    if _valid_name(item) and item != "action"
                }
                accepts = meta.get("accepts")
                returns = meta.get("returns")
            else:
                names = [key for key in properties if key != "action" and _valid_name(key)]
                for item in required_all:
                    if item != "action" and _valid_name(item) and item not in names:
                        names.append(item)
                required = {item for item in required_all if item != "action"}
                accepts = None
                returns = None
            included = {key: properties.get(key, {}) for key in names}
            positional = _positional_keys(name, action, included)
            signature = _build_signature(properties, required, names, positional)
            doc = _build_doc(
                f"{name}.{action}", full_name, description, properties, required, names,
                action=action, accepts=accepts, returns=returns, positional=positional,
            )
            operation = {
                "full_name": full_name,
                "group": name,
                "action": action,
                "properties": included,
                "required": required,
                "positional": positional,
                "signature": signature,
                "cursor_property": _cursor_property(properties),
                "accepts": tuple(accepts) if isinstance(accepts, (list, tuple)) else (),
                "returns": returns if isinstance(returns, str) else "",
            }
            self._operations[action] = operation
            method = self._make_method(operation, doc, signature, is_action=True)
            self._methods[action] = method

        direct_names = [name for name in properties if _valid_name(name)]
        for item in required_all:
            if _valid_name(item) and item not in direct_names:
                direct_names.append(item)
        direct_required = set(required_all)
        if name == "calendar_list":
            direct_required.discard("action")
        direct_signature = _build_signature(properties, direct_required, direct_names)
        direct_doc = _build_doc(
            name, full_name, description, properties, direct_required, direct_names,
        )
        direct_operation = {
            "full_name": full_name,
            "group": name,
            "action": None,
            "properties": properties,
            "required": direct_required,
            "positional": (),
            "signature": direct_signature,
            "cursor_property": _cursor_property(properties),
            "accepts": (),
            "returns": "",
        }
        self._direct_method = self._make_method(direct_operation, direct_doc, direct_signature, is_action=False)
        self.__signature__ = direct_signature
        self.__doc__ = direct_doc

    def _make_method(self, operation, doc, signature, *, is_action):
        owner = self._owner
        call = object.__getattribute__(owner, "_Phone__call")

        def method(*args, **kwargs):
            if self._name == "vectors" and operation["action"] == "delete" and len(args) == 1:
                receipt = args[0]
                if isinstance(receipt, dict) and "record_id" in receipt and "collection" in receipt:
                    if "collection" in kwargs or "record_id" in kwargs or "id" in kwargs:
                        raise TypeError("删除回执不能与其它目标混用")
                    kwargs.update(collection=receipt["collection"], record_id=receipt["record_id"])
                    args = ()
            bound = signature.bind(*args, **kwargs)
            arguments = dict(bound.arguments)
            if is_action:
                arguments["action"] = operation["action"]
            return _call_operation(call, owner, operation, arguments)

        method.__name__ = operation["action"] or self._name
        method.__qualname__ = (
            f"Phone.{self._name}.{operation['action']}" if is_action else f"Phone.{self._name}"
        )
        method.__doc__ = doc
        method.__signature__ = signature
        return method

    def __getattr__(self, name):
        if name.startswith("_"):
            raise AttributeError(f"Phone.{self._name} 没有属性 {name!r}")
        methods = self.__dict__.get("_methods", {})
        if name in methods:
            return methods[name]
        operations = self.__dict__.get("_operations", {})
        if name == "iter" and "list" in operations and "iter" not in operations:
            return self._make_iter()
        raise AttributeError(f"Phone.{self._name} 没有操作 {name!r}")

    def __call__(self, *args, **kwargs):
        return self._direct_method(*args, **kwargs)

    def __dir__(self):
        names = {item for item in object.__dir__(self) if not item.startswith("_")}
        names.update(self.__dict__.get("_methods", {}))
        operations = self.__dict__.get("_operations", {})
        if "list" in operations and "iter" not in operations:
            names.add("iter")
        return sorted(names)

    def __repr__(self):
        return f"PhoneGroup({self._name!r}, actions={tuple(self._operations)!r})"

    def _make_iter(self):
        operation = self._operations["list"]
        signature = operation["signature"]
        owner = self._owner
        call = object.__getattribute__(owner, "_Phone__call")

        def iterate(*args, **kwargs):
            bound = signature.bind(*args, **kwargs)
            base = dict(bound.arguments)
            base["action"] = "list"

            def generator():
                arguments = dict(base)
                seen = set()
                previous = None
                while True:
                    page = _call_operation(call, owner, operation, arguments)
                    if isinstance(page, list):
                        for item in page:
                            yield item
                        return
                    if not isinstance(page, _Page):
                        yield page
                        return
                    following = page.next_cursor
                    if following and previous is not None and (
                            following == previous or following in seen):
                        raise PhoneError("INVALID_CURSOR", "分页游标未前进", "none", {"cursor": following})
                    for item in page.items:
                        yield item
                    if not following:
                        return
                    if following in seen:
                        raise PhoneError("INVALID_CURSOR", "分页游标未前进", "none", {"cursor": following})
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
    result = []
    for value in values:
        if isinstance(value, str) and _valid_name(value) and value not in result:
            result.append(value)
    return result or None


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
    if group == "models" and action == "info":
        candidates = ("model",)
    elif group == "search":
        candidates = ("query",)
    elif action == "similarity":
        candidates = ("left", "right")
    elif group == "embedding" and action == "text":
        candidates = ("text",)
    elif group == "vectors" and action == "search":
        candidates = ("vector",)
    elif group == "vectors" and action == "upsert":
        candidates = ("input",)
    elif group == "vectors" and action in ("upsert_batch", "delete_batch"):
        candidates = ("items",)
    elif group == "embedding" and action == "batch":
        candidates = ("inputs",)
    elif action in ("resolve_batch", "validate_batch") and "resources" in properties:
        candidates = ("resources",)
    else:
        candidates = ("resource",)
    return tuple(key for key in candidates if key in properties)


class Phone:
    """授权手机工具与分组操作的只读代理。"""

    __slots__ = ("__entries", "__names", "__groups", "__aliases", "__call")

    def __init__(self, schemas, call):
        if not isinstance(schemas, (list, tuple)):
            raise TypeError("schemas 必须是列表")
        if not callable(call):
            raise TypeError("call 必须是可调用对象")
        object.__setattr__(self, "_Phone__call", call)
        entries = {}
        names = []
        groups = {}
        aliases = {}
        namespace_aliases = []

        for item in schemas:
            if not isinstance(item, dict):
                continue
            full_name = item.get("name")
            if not isinstance(full_name, str) or not full_name.startswith("phone_"):
                continue
            short = full_name[6:]
            if (not short or short.casefold() == "diagnostics"
                    or short in _RESERVED_LABELS or short.startswith("_")
                    or not _valid_name(short) or short in entries):
                continue
            schema = _copy_value(item)
            parameters = schema.get("parameters")
            if not isinstance(parameters, dict):
                parameters = {"type": "object", "properties": {}}
            properties = parameters.get("properties")
            if not isinstance(properties, dict):
                properties = {}
            required_raw = parameters.get("required")
            required = [
                name for name in (required_raw if isinstance(required_raw, list) else [])
                if isinstance(name, str)
            ]
            sdk = schema.get("sdk")
            sdk = sdk if isinstance(sdk, dict) else {}
            if short in _GROUP_LABELS and (_action_enum(schema) or isinstance(sdk.get("actions"), dict)):
                group = _Group(self, short, full_name, schema)
                groups[short] = group
                entries[short] = (full_name, schema, group)
                names.append(short)
                namespace = sdk.get("namespace")
                if isinstance(namespace, str) and namespace != short and _valid_name(namespace):
                    namespace_aliases.append((namespace, group))
                continue

            if short == "search":
                meta_actions = sdk.get("actions") if isinstance(sdk.get("actions"), dict) else {}
                meta = meta_actions.get("search")
                meta = meta if isinstance(meta, dict) else None
                if meta is not None:
                    raw_names = meta.get("parameters")
                    if not isinstance(raw_names, (list, tuple)):
                        raw_names = list(properties)
                    param_names = [name for name in raw_names if _valid_name(name)]
                    for name in meta.get("required") or ():
                        if _valid_name(name) and name not in param_names:
                            param_names.append(name)
                    required_set = {
                        name for name in (meta.get("required") or ()) if _valid_name(name)
                    }
                    accepts = meta.get("accepts")
                    returns = meta.get("returns")
                else:
                    param_names = [name for name in properties if _valid_name(name)]
                    for name in required:
                        if _valid_name(name) and name not in param_names:
                            param_names.append(name)
                    required_set = {name for name in required if _valid_name(name)}
                    accepts = None
                    returns = None
                display_signature = _build_signature(properties, required_set, param_names)
                bind_positional = ("query",) if "query" in param_names else ()
                bind_signature = _build_signature(properties, required_set, param_names, bind_positional)
                description = schema.get("description") if isinstance(schema.get("description"), str) else ""
                doc = _build_doc(
                    "search", full_name, description, properties, required_set, param_names,
                    accepts=accepts, returns=returns, positional=bind_positional,
                )
                operation = {
                    "full_name": full_name, "group": "search", "action": None,
                    "properties": properties, "required": required_set,
                    "positional": bind_positional, "signature": bind_signature,
                    "cursor_property": _cursor_property(properties),
                    "accepts": tuple(accepts) if isinstance(accepts, (list, tuple)) else (),
                    "returns": returns if isinstance(returns, str) else "",
                }

                def make_search(operation=operation, bind_signature=bind_signature,
                                display_signature=display_signature, doc=doc,
                                owner=self, call=call):
                    def search(*args, **kwargs):
                        bound = bind_signature.bind(*args, **kwargs)
                        return _call_operation(call, owner, operation, dict(bound.arguments))

                    search.__name__ = "search"
                    search.__qualname__ = "Phone.search"
                    search.__doc__ = doc
                    search.__signature__ = display_signature
                    return search

                entries[short] = (full_name, schema, make_search())
                names.append(short)
                continue

            names_in_order = [name for name in properties if _valid_name(name)]
            for name in required:
                if _valid_name(name) and name not in names_in_order:
                    names_in_order.append(name)
            signature = _build_signature(properties, set(required), names_in_order)
            description = schema.get("description") if isinstance(schema.get("description"), str) else ""
            doc = _build_doc(short, full_name, description, properties, set(required), names_in_order)

            def make_legacy(full_name=full_name, signature=signature, doc=doc):
                def tool(*args, **kwargs):
                    bound = signature.bind(*args, **kwargs)
                    arguments = {
                        name: _serialize_arg(value)
                        for name, value in bound.arguments.items()
                    }
                    return _invoke(call, full_name, arguments)

                tool.__name__ = full_name[6:]
                tool.__qualname__ = f"Phone.{tool.__name__}"
                tool.__doc__ = doc
                tool.__signature__ = signature
                return tool

            entries[short] = (full_name, schema, make_legacy())
            names.append(short)

        for namespace, group in namespace_aliases:
            if namespace not in entries and namespace not in aliases:
                aliases[namespace] = group
        for group_name, alias in (("calendar_list", "calendar"), ("calendar", "calendar_list")):
            if group_name in groups and alias not in entries and alias not in aliases:
                aliases[alias] = groups[group_name]
        embedding = groups.get("embedding")
        if embedding is not None and "embed" not in entries and "embed" not in aliases:
            aliases["embed"] = _make_embed(self, embedding)

        object.__setattr__(self, "_Phone__entries", entries)
        object.__setattr__(self, "_Phone__names", tuple(names))
        object.__setattr__(self, "_Phone__groups", groups)
        object.__setattr__(self, "_Phone__aliases", aliases)

    def _resource_method(self, resource, name):
        if not isinstance(name, str) or name.startswith("_"):
            return None
        groups = object.__getattribute__(self, "_Phone__groups")
        kind = dict.get(resource, "kind") if isinstance(resource, dict) else None

        if name == "similarity":
            for label in ("embedding", "vectors"):
                group = groups.get(label)
                if group is not None and "similarity" in group._operations:
                    return self._bind_resource(group, "similarity", resource)
            for group in groups.values():
                if "similarity" in group._operations:
                    return self._bind_resource(group, "similarity", resource)
            return None

        for group_name in _KIND_GROUPS.get(kind, ()):
            group = groups.get(group_name)
            if group is None:
                continue
            if kind == "video" and name in ("audio", "tracks"):
                audio = groups.get("audio")
                if audio is not None:
                    wanted = ("audio", "extract", "segment") if name == "audio" else ("tracks",)
                    for action in wanted:
                        operation = audio._operations.get(action)
                        if operation is not None and self._accepts_resource(operation):
                            return self._bind_resource(audio, action, resource)
            operation = group._operations.get(name)
            if operation is not None and self._accepts_resource(operation):
                return self._bind_resource(group, name, resource)
        matches = []
        for group in groups.values():
            operation = group._operations.get(name)
            if operation is not None and self._accepts_resource(operation):
                matches.append((group, name))
        if len(matches) == 1:
            group, action = matches[0]
            return self._bind_resource(group, action, resource)
        return None

    @staticmethod
    def _accepts_resource(operation):
        return (
            "resource" in operation["properties"]
            or (operation["positional"] and operation["positional"][0] == "resource")
        )

    def _bind_resource(self, group, action, resource):
        def bound(*args, **kwargs):
            operation = group._operations[action]
            method = group._methods[action]
            if operation["positional"]:
                return method(resource, *args, **kwargs)
            if "resource" in operation["properties"]:
                if args:
                    raise TypeError(f"Phone.{group._name}.{action} 不接受额外位置参数")
                return method(resource=resource, **kwargs)
            raise AttributeError(f"Phone.{group._name}.{action} 不接收资源对象")

        bound.__name__ = action
        bound.__qualname__ = f"Phone.{group._name}.{action}"
        return bound

    def tools(self):
        """返回当前授权的手机工具短名称列表。"""
        return list(object.__getattribute__(self, "_Phone__names"))

    def describe(self, name):
        """返回指定短名称、分组或分组.操作的 schema 副本。"""
        if not isinstance(name, str):
            raise TypeError("工具名必须是字符串")
        entries = object.__getattribute__(self, "_Phone__entries")
        entry = entries.get(name)
        if entry is not None:
            return _copy_value(entry[1])
        aliases = object.__getattribute__(self, "_Phone__aliases")
        group = aliases.get(name)
        if group is not None and hasattr(group, "_schema"):
            return _copy_value(group._schema)
        if "." in name:
            label, _, action = name.partition(".")
            group = object.__getattribute__(self, "_Phone__groups").get(label) or aliases.get(label)
            if group is not None and hasattr(group, "_operations") and action in group._operations:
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
        names = {item for item in object.__dir__(self) if not item.startswith("_Phone__")}
        names.update(object.__getattribute__(self, "_Phone__names"))
        names.update(object.__getattribute__(self, "_Phone__aliases"))
        return sorted(names)

    def __repr__(self):
        return f"Phone(tools={self.tools()!r})"


def _make_embed(owner, group):
    call = object.__getattribute__(owner, "_Phone__call")

    def embed(value):
        if isinstance(value, str):
            action, arguments = "text", {"action": "text", "text": value}
        elif isinstance(value, dict):
            kind = dict.get(value, "kind")
            if kind in _EMBED_IMAGE_KINDS:
                action, arguments = "image", {"action": "image", "resource": value}
            elif kind in _EMBED_AUDIO_KINDS:
                action, arguments = "audio", {"action": "audio", "resource": value}
            else:
                raise PhoneError("INVALID_ARGUMENT", f"无法按资源类型编码：{kind!r}", "none", None)
        else:
            raise PhoneError("INVALID_ARGUMENT", "embed 需要文本或资源对象", "none", None)
        operation = group._operations.get(action)
        if operation is None:
            raise PhoneError("INVALID_ARGUMENT", f"embedding 不支持操作：{action}", "none", None)
        return _call_operation(call, owner, operation, arguments)

    embed.__name__ = "embed"
    embed.__qualname__ = "Phone.embed"
    embed.__doc__ = (
        "按输入类型编码：字符串转 embedding.text，图片/帧转 embedding.image，"
        "音频片段转 embedding.audio。资源对象只传 kind/ref/version。"
    )
    embed.__signature__ = inspect.Signature(parameters=[
        inspect.Parameter("value", inspect.Parameter.POSITIONAL_OR_KEYWORD),
    ])
    return embed
