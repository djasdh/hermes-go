package io.github.djasdh.hermes_go.offline.management

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 反射桥接尚未实现的 G 组纯逻辑 API，使基线可编译、行为明确 RED。
 *
 * 约定实现（包 `io.github.djasdh.hermes_go.offline.management`）：
 *
 * `object PermissionManagement`
 * - `requestPermissions(sdkInt: Int, id: String): List<String>`
 * - `resolveStatus(sdkInt: Int, id: String, granted: Set<String>,
 *                  notificationsEnabled: Boolean, listenerEnabled: Boolean,
 *                  permanentlyDenied: Set<String>): String`
 * - `refreshStatuses(sdkInt: Int, granted: Set<String>,
 *                   notificationsEnabled: Boolean, listenerEnabled: Boolean,
 *                   permanentlyDenied: Set<String>): Map<String, String>`
 * - `settingsRoute(sdkInt: Int, id: String, status: String,
 *                 canRequestAgain: Boolean): Map<String, Any?>`
 *
 * `object StorageManagement`
 * - `categoryIds(): List<String>`
 * - `isClearable(category: String): Boolean`
 * - `classify(relativePath: String): String?`
 * - `stats(entries: List<Map<String, Any?>>): Map<String, Any?>`
 * - `planClear(category: String, entries: List<Map<String, Any?>>): Map<String, Any?>`
 */
internal object PermissionStorageReflection {
    private const val PACKAGE = "io.github.djasdh.hermes_go.offline.management"
    private const val PERMISSION_CLASS = "$PACKAGE.PermissionManagement"
    private const val STORAGE_CLASS = "$PACKAGE.StorageManagement"

    private data class Handle(val owner: Any?, val type: Class<*>)

    private fun load(className: String): Handle {
        val type = try {
            Class.forName(className)
        } catch (error: ClassNotFoundException) {
            throw AssertionError("RED: 缺少离线管理实现类 $className", error)
        } catch (error: LinkageError) {
            throw AssertionError("RED: 无法加载离线管理实现类 $className", error)
        }
        val instanceField = type.declaredFields.firstOrNull {
            it.name == "INSTANCE" && Modifier.isStatic(it.modifiers)
        }
        if (instanceField != null) {
            instanceField.isAccessible = true
            return Handle(instanceField.get(null), type)
        }
        return try {
            val constructor = type.getDeclaredConstructor()
            constructor.isAccessible = true
            Handle(constructor.newInstance(), type)
        } catch (error: ReflectiveOperationException) {
            throw AssertionError("RED: $className 应为 Kotlin object 或提供无参构造", error)
        }
    }

    private fun findMethod(handle: Handle, name: String, parameterCount: Int): Method {
        val matches = handle.type.declaredMethods.filter {
            it.name == name && it.parameterCount == parameterCount && !it.isSynthetic && !it.isBridge
        }
        return matches.firstOrNull() ?: throw AssertionError(
            "RED: ${handle.type.name} 缺少约定方法 $name/${parameterCount} 参数",
        )
    }

    private fun call(handle: Handle, name: String, vararg args: Any?): Any? {
        val method = findMethod(handle, name, args.size)
        method.isAccessible = true
        val receiver = if (Modifier.isStatic(method.modifiers)) null else handle.owner
        return try {
            method.invoke(receiver, *args)
        } catch (error: InvocationTargetException) {
            throw error.targetException ?: error
        }
    }

    private fun permission(): Handle = load(PERMISSION_CLASS)

    private fun storage(): Handle = load(STORAGE_CLASS)

    private fun expectList(value: Any?, label: String): List<String> {
        val list = value as? List<*> ?: throw AssertionError("$label 应返回 List")
        return list.map { it as? String ?: throw AssertionError("$label 应只包含字符串") }
    }

    private fun expectMap(value: Any?, label: String): Map<String, Any?> {
        val map = value as? Map<*, *> ?: throw AssertionError("$label 应返回 Map")
        val result = LinkedHashMap<String, Any?>()
        for ((key, item) in map) {
            result[key as? String ?: throw AssertionError("$label 的键必须是字符串")] = item
        }
        return result
    }

    fun requestPermissions(sdkInt: Int, id: String): List<String> =
        expectList(call(permission(), "requestPermissions", sdkInt, id), "requestPermissions")

    fun resolveStatus(
        sdkInt: Int,
        id: String,
        granted: Set<String>,
        notificationsEnabled: Boolean,
        listenerEnabled: Boolean,
        permanentlyDenied: Set<String> = emptySet(),
    ): String {
        val value = call(
            permission(),
            "resolveStatus",
            sdkInt,
            id,
            granted,
            notificationsEnabled,
            listenerEnabled,
            permanentlyDenied,
        )
        return value as? String ?: throw AssertionError("resolveStatus 应返回 String")
    }

    fun refreshStatuses(
        sdkInt: Int,
        granted: Set<String>,
        notificationsEnabled: Boolean,
        listenerEnabled: Boolean,
        permanentlyDenied: Set<String> = emptySet(),
    ): Map<String, String> {
        val raw = call(
            permission(),
            "refreshStatuses",
            sdkInt,
            granted,
            notificationsEnabled,
            listenerEnabled,
            permanentlyDenied,
        )
        val map = raw as? Map<*, *> ?: throw AssertionError("refreshStatuses 应返回 Map")
        val result = LinkedHashMap<String, String>()
        for ((key, value) in map) {
            result[key as? String ?: throw AssertionError("refreshStatuses 的键必须是字符串")] =
                value as? String ?: throw AssertionError("refreshStatuses 的值必须是字符串")
        }
        return result
    }

    fun settingsRoute(
        sdkInt: Int,
        id: String,
        status: String,
        canRequestAgain: Boolean,
    ): Map<String, Any?> =
        expectMap(call(permission(), "settingsRoute", sdkInt, id, status, canRequestAgain), "settingsRoute")

    fun categoryIds(): List<String> =
        expectList(call(storage(), "categoryIds"), "categoryIds")

    fun isClearable(category: String): Boolean {
        val value = call(storage(), "isClearable", category)
        return value as? Boolean ?: throw AssertionError("isClearable 应返回 Boolean")
    }

    fun classify(relativePath: String): String? {
        val value = call(storage(), "classify", relativePath)
        if (value != null && value !is String) throw AssertionError("classify 应返回 String?")
        return value
    }

    fun stats(entries: List<Map<String, Any?>>): Map<String, Any?> =
        expectMap(call(storage(), "stats", entries), "stats")

    fun planClear(category: String, entries: List<Map<String, Any?>>): Map<String, Any?> =
        expectMap(call(storage(), "planClear", category, entries), "planClear")
}
