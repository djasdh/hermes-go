package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import io.github.djasdh.hermes_go.offline.models.ImageInput
import io.github.djasdh.hermes_go.offline.vectors.VectorRecord
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Android 生产依赖：资源/媒体/向量动作通过同包约定接口接入，不引用其他工作包的源码。 */
internal fun androidVisionDependencies(context: Context): VisionDependencies {
    val app = context.applicationContext ?: context
    val filesDir = app.filesDir
    val modelDir = File(filesDir, "models")
    val dbFile = app.getDatabasePath("phone-vectors.db") ?: File(filesDir, "databases/phone-vectors.db")
    val roots = listOfNotNull(
        filesDir,
        app.noBackupFilesDir,
        app.cacheDir,
        runCatching { File(app.applicationInfo.dataDir) }.getOrNull(),
        dbFile.parentFile,
    ).distinctBy { it.absolutePath }
    val modelPathResolver = LocalModelPathResolver(privateRoots = roots, defaultModelDir = modelDir)
    val annotationStore = AnnotationStore(File(File(filesDir, "offline"), "annotations.json"))
    return VisionDependencies(
        resolveResource = { resource -> ReflectionActions.resolveResource(app, resource) },
        loadImage = { resource -> ReflectionActions.loadImage(app, resource) },
        embedText = { text -> ReflectionActions.embedText(app, text) },
        vectorIndex = VectorStoreVisionIndex(dbFile),
        resolveModelPath = modelPathResolver::resolve,
        openModel = { path, threads, maxOutputTokens ->
            LiteRtVisionModelOpener.open(path, threads, maxOutputTokens)
        },
        annotationStore = annotationStore,
        clock = { System.currentTimeMillis() },
    )
}

/**
 * 通过约定类名调用本组外的三个依赖：
 * - `PhoneActions.call(context, "resources", {action: resolve, resource})`
 * - `MediaActions(context).image(resource): ImageInput`
 * - `VectorActions(context).embed(input): VectorRecord`
 *
 * 依赖缺失时明确报 DEPENDENCY_UNAVAILABLE；集成分支合并后直接命中真实实现。
 */
internal object ReflectionActions {
    private const val PHONE_ACTIONS = "io.github.djasdh.hermes_go.offline.actions.PhoneActions"
    private const val MEDIA_ACTIONS = "io.github.djasdh.hermes_go.offline.actions.MediaActions"
    private const val VECTOR_ACTIONS = "io.github.djasdh.hermes_go.offline.actions.VectorActions"

    fun resolveResource(context: Context, resource: Any?): ResolvedResource {
        val args = linkedMapOf<String, Any?>("action" to "resolve", "resource" to resource)
        val raw = invokePhoneActions(context, "resources", args)
        return ResourceSnapshotParser.parse(raw, resource)
    }

    fun loadImage(context: Context, resource: Any?): ImageInput {
        val result = invokeActionMethod(MEDIA_ACTIONS, "媒体动作模块", context, "image", resource)
        return result as? ImageInput
            ?: throw VisionActionException("INVALID_RESPONSE", "MediaActions.image 返回类型无效")
    }

    fun embedText(context: Context, text: String): VectorRecord {
        val result = invokeActionMethod(VECTOR_ACTIONS, "向量动作模块", context, "embed", text)
        return result as? VectorRecord
            ?: throw VisionActionException("INVALID_RESPONSE", "VectorActions.embed 返回类型无效")
    }

    private fun invokeActionMethod(
        className: String,
        label: String,
        context: Context,
        methodName: String,
        argument: Any?,
    ): Any? {
        val clazz = loadClass(className, label)
        val target = instantiateOrSingleton(clazz, context, label)
        val method = methodsOf(target.javaClass).firstOrNull { method ->
            isNamed(method, methodName) && method.parameterCount == 1 &&
                (method.parameterTypes[0] == Any::class.java || method.parameterTypes[0].isInstance(argument))
        } ?: throw VisionActionException(
            "DEPENDENCY_UNAVAILABLE",
            "$label 缺少方法：$className.$methodName",
        )
        return invoke(method, target, argument)
    }

    private fun invokePhoneActions(
        context: Context,
        name: String,
        args: Map<String, Any?>,
    ): Any? {
        val clazz = loadClass(PHONE_ACTIONS, "资源动作模块")
        val copiedArgs = LinkedHashMap(args)
        // 1) 静态 / 对象 / 伴生对象 / 实例的 call(context, name, args)。
        for (method in methodsOf(clazz)) {
            if (!isNamed(method, "call") || !matchesCall3(method, context, name, copiedArgs)) continue
            val receiver = if (Modifier.isStatic(method.modifiers)) {
                null
            } else {
                receiverFor(clazz, method, context)
            }
            if (receiver == null && !Modifier.isStatic(method.modifiers)) continue
            return invoke(method, receiver, context, name, copiedArgs)
        }
        // 2) 单例/伴生对象上的 call(name, args)。
        val singleton = findFieldInstance(clazz, "INSTANCE") ?: findFieldInstance(clazz, "Companion")
        if (singleton != null) {
            for (method in methodsOf(singleton.javaClass)) {
                if (!isNamed(method, "call")) continue
                if (matchesCall3(method, context, name, copiedArgs)) {
                    return invoke(method, singleton, context, name, copiedArgs)
                }
                if (matchesCall2(method, name, copiedArgs)) {
                    return invoke(method, singleton, name, copiedArgs)
                }
            }
        }
        // 3) 以 Context 构造的实例上的 call(name, args)。
        val constructed = constructWithContext(clazz, context)
        if (constructed != null) {
            for (method in methodsOf(constructed.javaClass)) {
                if (!isNamed(method, "call") || !matchesCall2(method, name, copiedArgs)) continue
                return invoke(method, constructed, name, copiedArgs)
            }
        }
        throw VisionActionException("DEPENDENCY_UNAVAILABLE", "缺少 PhoneActions.call 接口：$PHONE_ACTIONS")
    }

    private fun matchesCall3(
        method: Method,
        context: Context,
        name: String,
        args: Map<String, Any?>,
    ): Boolean {
        val types = method.parameterTypes
        return types.size == 3 &&
            types[0].isInstance(context) &&
            types[1].isInstance(name) &&
            types[2].isInstance(args)
    }

    private fun matchesCall2(method: Method, name: String, args: Map<String, Any?>): Boolean {
        val types = method.parameterTypes
        return types.size == 2 && types[0].isInstance(name) && types[1].isInstance(args)
    }

    private fun receiverFor(ownerClass: Class<*>, method: Method, context: Context): Any? {
        val declaring = method.declaringClass
        if (declaring == ownerClass || declaring.name == ownerClass.name) {
            findFieldInstance(ownerClass, "INSTANCE")?.let { return it }
        }
        findFieldInstance(ownerClass, "INSTANCE")?.let { return it }
        findFieldInstance(ownerClass, "Companion")?.let { return it }
        if (declaring != ownerClass) {
            findFieldInstance(declaring, "INSTANCE")?.let { return it }
        }
        return constructWithContext(declaring, context) ?: constructWithContext(ownerClass, context)
    }

    private fun instantiateOrSingleton(clazz: Class<*>, context: Context, label: String): Any {
        findFieldInstance(clazz, "INSTANCE")?.let { return it }
        constructWithContext(clazz, context)?.let { return it }
        findFieldInstance(clazz, "Companion")?.let { return it }
        throw VisionActionException("DEPENDENCY_UNAVAILABLE", "$label 无法构造：${clazz.name}")
    }

    private fun constructWithContext(clazz: Class<*>, context: Context): Any? {
        val constructors = (clazz.constructors + clazz.declaredConstructors)
            .distinctBy { constructor -> constructor.parameterTypes.joinToString(",") { it.name } }
        val sorted = constructors.sortedBy { constructor ->
            when {
                constructor.parameterCount == 1 && constructor.parameterTypes[0].isInstance(context) -> 0
                constructor.parameterCount == 0 -> 1
                else -> 2
            }
        }
        for (constructor in sorted) {
            val matches = when {
                constructor.parameterCount == 1 && constructor.parameterTypes[0].isInstance(context) -> true
                constructor.parameterCount == 0 -> true
                else -> false
            }
            if (!matches) continue
            try {
                try {
                    constructor.isAccessible = true
                } catch (_: Throwable) {
                }
                return if (constructor.parameterCount == 0) {
                    constructor.newInstance()
                } else {
                    constructor.newInstance(context)
                }
            } catch (error: InvocationTargetException) {
                throw toActionException(error.targetException ?: error)
            } catch (error: VisionActionException) {
                throw error
            } catch (error: Exception) {
                throw toActionException(error)
            }
        }
        return null
    }

    private fun findFieldInstance(clazz: Class<*>, fieldName: String): Any? = try {
        val field = clazz.getDeclaredField(fieldName)
        if (!Modifier.isStatic(field.modifiers)) {
            null
        } else {
            field.isAccessible = true
            field.get(null)
        }
    } catch (_: Throwable) {
        null
    }

    private fun isNamed(method: Method, expected: String): Boolean =
        method.name == expected ||
            (method.name.length > expected.length &&
                method.name.startsWith(expected) &&
                method.name[expected.length] == '$')

    private fun methodsOf(clazz: Class<*>): List<Method> {
        val methods = ArrayList<Method>()
        val seen = HashSet<String>()
        for (method in clazz.methods + clazz.declaredMethods) {
            val key = method.name + "(" + method.parameterTypes.joinToString(",") { it.name } + ")"
            if (seen.add(key)) methods += method
        }
        return methods
    }

    private fun loadClass(className: String, label: String): Class<*> = try {
        Class.forName(className)
    } catch (error: Throwable) {
        throw VisionActionException(
            "DEPENDENCY_UNAVAILABLE",
            "$label 不可用：$className",
            cause = error,
        )
    }

    private fun invoke(method: Method, receiver: Any?, vararg args: Any?): Any? = try {
        try {
            method.isAccessible = true
        } catch (_: Throwable) {
        }
        method.invoke(receiver, *args)
    } catch (error: InvocationTargetException) {
        throw toActionException(error.targetException ?: error)
    } catch (error: VisionActionException) {
        throw error
    } catch (error: Exception) {
        throw toActionException(error)
    }
}
