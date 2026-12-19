package io.github.djasdh.hermes_go.offline.management

import android.content.Context
import android.net.Uri

/**
 * Flutter 离线模型通道的生产实现入口。
 *
 * 方法面与 `app/test/offline/support.dart` 冻结的 `models.*` 契约一致：
 * `models.list/info/download/pause/resume/cancel/import/verify/test/unload/delete`。
 * 返回的单个模型 Map 同时包含 Flutter 的 camelCase 字段与离线验收的
 * `available/state/size_bytes` 字段，列表统一放在 `items`。
 *
 * [importUri] 供宿主 SAF 文件选择回调直接调用；[recover] 在进程重启后恢复持久化下载任务
 * （用户暂停的保持暂停，进行中的按断点继续）。实际状态与互斥由 [ModelTaskCoordinator] 管理。
 */
class ModelTasks(context: Context) {
    private val coordinator = ModelTaskCoordinator.get(context)

    fun call(method: String, args: Map<String, Any?>): Map<String, Any?> =
        coordinator.call(method, args)

    fun importUri(id: String, uri: Uri): Map<String, Any?> =
        coordinator.importUri(id, uri)

    fun recover() {
        coordinator.recover()
    }
}
