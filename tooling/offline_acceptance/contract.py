"""OfflineManagement 黑盒验收的冻结契约常量。

只包含测试侧常量；不依赖生产代码。Kotlin 探针中保持同一份常量，
变更时必须同时修改 androidTest 与 README。
"""

from __future__ import annotations

TARGET_PACKAGE = "io.github.djasdh.hermes_go"
TEST_PACKAGE = "io.github.djasdh.hermes_go.test"
TEST_RUNNER = "android.test.InstrumentationTestRunner"
INSTRUMENTATION_COMPONENT = f"{TEST_PACKAGE}/{TEST_RUNNER}"
TEST_CLASS = "io.github.djasdh.hermes_go.offline.OfflineManagementDeviceTest"
MANAGEMENT_CLASS = "io.github.djasdh.hermes_go.offline.OfflineManagement"

MANAGEMENT_METHODS = (
    "models.list",
    "models.info",
    "permissions.list",
    "index.status",
    "index.sync",
    "index.pause",
    "index.resume",
    "index.rebuild",
    "index.clear",
    "index.configure",
    "index.failures",
    "storage.stats",
)

MODEL_IDS = ("embedding", "vision")
PERMISSION_IDS = (
    "images",
    "videos",
    "audio",
    "contacts",
    "calendar",
    "notifications",
    "listener",
)
SOURCE_IDS = (
    "image",
    "video",
    "audio",
    "contact",
    "calendar",
    "notification",
    "annotation",
)

MODEL_STATES = ("ready", "missing", "invalid", "error")
PERMISSION_STATES = ("granted", "partial", "denied")
INDEX_STATES = (
    "idle",
    "running",
    "paused",
    "waiting_model",
    "permission_denied",
    "error",
)
SOURCE_STATES = (
    "idle",
    "ready",
    "running",
    "paused",
    "waiting_model",
    "permission_denied",
    "error",
)

# 权限变化测试覆盖的运行时权限；listener 由系统“通知使用权”控制，不在 pm grant 范围。
RUNTIME_PERMISSIONS = {
    "images": "android.permission.READ_MEDIA_IMAGES",
    "videos": "android.permission.READ_MEDIA_VIDEO",
    "audio": "android.permission.READ_MEDIA_AUDIO",
    "contacts": "android.permission.READ_CONTACTS",
    "calendar": "android.permission.READ_CALENDAR",
    "notifications": "android.permission.POST_NOTIFICATIONS",
}

# 来源行 id -> 权限行 id（annotation 为本地标注，无系统权限联动）。
SOURCE_PERMISSION_LINKS = {
    "image": "images",
    "video": "videos",
    "audio": "audio",
    "contact": "contacts",
    "calendar": "calendar",
    "notification": "listener",
}

CHAPTER_METHODS = {
    "CH41": "testCh41ModelsContract",
    "CH42": "testCh42PermissionsMatchSystem",
    "CH43": "testCh43IndexStatusSources",
    "CH44": "testCh44SyncPauseResume",
    "CH45": "testCh45RebuildClearConfigure",
    "CH46": "testCh46FailuresAndStorage",
    "CH47": "testCh47NoModelWait",
    "CH48": "testCh48HomeStart",
    "CH49": "testCh49LockStart",
    "CH50": "testCh50ProcessStart",
    "CH51": "testCh51PermissionStep",
    "CH52": "testCh52AutoIncremental",
}

ALL_CHAPTERS = tuple(f"CH{i}" for i in range(41, 53))

# 多阶段章节由运行器编排；每个值是该章节会用到的探针方法名。
MULTI_PHASE_METHODS = {
    "CH48": ("testCh48HomeStart", "testCh48HomeVerify"),
    "CH49": ("testCh49LockStart", "testCh49LockVerify"),
    "CH50": ("testCh50ProcessStart", "testCh50ProcessVerify"),
    "CH51": (
        "testCh51PermissionStep",
        "testCh51PermissionStep",
        "testCh51PermissionStep",
        "testCh51PermissionStep",
        "testCh51PermissionStep",
    ),
}

# 需要提前授予 READ_MEDIA_IMAGES 才能发现真实 MediaStore 图片夹具的章节。
NEEDS_MEDIA_IMAGES_PERMISSION = ("CH44", "CH45", "CH47", "CH48", "CH49", "CH50", "CH52")
