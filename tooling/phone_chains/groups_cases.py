"""models / permissions / index 新分组的官方 execute_code 黑盒脚本。

与 ``cases.py`` 的旧 CH01–CH15 完全独立；只把同一份脚本交给本机或远端官方
``execute_code``，由生产插件、注册、SDK、Device 与桥接协议分发到夹具。
"""

from __future__ import annotations

NG01 = '''from hermes_phone import phone, PhoneError

assert {"models", "permissions", "index"} <= set(phone.tools())
models = phone.models.list()
assert {item.id for item in models.items} == {"embedding", "vision"}, models
info = phone.models.info("embedding")
assert info.id == "embedding" and info.kind == "text_image_audio", info

permissions = phone.permissions.list()
assert permissions.items, permissions
assert all(isinstance(item, dict) and item.id for item in permissions.items)

status = phone.index.status()
assert status.state == "idle", status
sources = phone.index.sources()
assert {item.id for item in sources.items} == {
    "image", "video", "audio", "contact", "calendar", "notification", "annotation",
}, sources

job = phone.index.sync(sources=["image"])
assert job.kind == "index_job" and job.ref.startswith("index_job:"), job
assert job.state == "running" and job.sources == ["image"], job
paused = phone.index.pause(job)
assert paused.ref == job.ref and paused.state == "paused", paused
running = phone.index.resume(job)
assert running.ref == job.ref and running.state == "running", running

source = next(item for item in sources.items if item.id == "image")
assert source.kind == "index_source" and source.ref == "index_source:image", source
source_job = source.sync()
assert source_job.kind == "index_job" and source_job.sources == ["image"], source_job
assert source_job.state == "running"
assert source_job.pause().state == "paused"
assert source_job.resume().state == "running"
assert phone.index.pause(source_job).state == "paused"
assert phone.index.resume(source_job).state == "running"

rebuilt = phone.index.rebuild(sources=["image"])
assert rebuilt.kind == "index_job" and rebuilt.sources == ["image"], rebuilt
assert rebuilt.state == "running"

failures = phone.index.failures()
assert failures.items, failures
valid_sources = {"image", "video", "audio", "contact", "calendar", "notification", "annotation"}
assert {item.source for item in failures.items} <= valid_sources, failures

try:
    phone.models.info("missing")
except PhoneError as error:
    assert error.code == "INVALID_ARGUMENT", error.code
else:
    raise AssertionError("未知模型未拒绝")
try:
    phone.index.sync(sources=["video_unknown"])
except PhoneError as error:
    assert error.code == "INVALID_ARGUMENT", error.code
else:
    raise AssertionError("未知索引来源未拒绝")
print("PASS NG01")
'''

NG02 = '''from hermes_phone import phone

assert "models" in phone.tools(), phone.tools()
assert "permissions" not in phone.tools(), phone.tools()
assert "index" not in phone.tools(), phone.tools()
assert not hasattr(phone, "permissions")
assert not hasattr(phone, "index")
models = phone.models.list()
assert {item.id for item in models.items} == {"embedding", "vision"}, models
info = phone.models.info("embedding")
assert info.id == "embedding"
import hermes_tools
denied = hermes_tools._call("phone_index", {"action": "status"})
text = str(denied).lower()
assert ("error" in text or "not available" in text or "未" in str(denied)
        or "disabled" in text or "permission" in text), denied
print("PASS NG02")
'''

NG03 = '''from hermes_phone import phone

assert "index" in phone.tools(), phone.tools()
assert "models" not in phone.tools(), phone.tools()
assert "permissions" not in phone.tools(), phone.tools()
assert not hasattr(phone, "models")
sources = phone.index.sources()
assert {item.id for item in sources.items} == {
    "image", "video", "audio", "contact", "calendar", "notification", "annotation",
}, sources
job = phone.index.sync(sources=["image"])
assert job.kind == "index_job" and job.sources == ["image"], job
assert phone.index.pause(job).state == "paused"
print("PASS NG03")
'''

NG_DENIED = '''try:
    from hermes_phone import phone
except (ImportError, AttributeError) as error:
    print("PASS NG_DENIED", type(error).__name__)
else:
    raise AssertionError("未授权手机工具仍注入了 hermes_phone")
'''

NEW_GROUP_CASES = {
    "NG01": NG01,
    "NG02": NG02,
    "NG03": NG03,
    "NG_DENIED": NG_DENIED,
}

__all__ = ["NEW_GROUP_CASES", "NG01", "NG02", "NG03", "NG_DENIED"]
