package io.github.djasdh.hermes_go.offline.actions

import android.content.Context
import java.io.File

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
        resolveResource = { resource ->
            val args = mapOf("action" to "resolve", "resource" to resource)
            ResourceSnapshotParser.parse(PhoneActions.call(app, "resources", args), resource)
        },
        loadImage = { resource -> DirectMediaInputSource(app).image(resource) },
        embedText = { text -> VectorActions(app).use { it.embed(text) } },
        vectorIndex = VectorStoreVisionIndex(dbFile),
        resolveModelPath = modelPathResolver::resolve,
        openModel = { path, threads, maxOutputTokens ->
            LiteRtVisionModelOpener.open(path, threads, maxOutputTokens)
        },
        annotationStore = annotationStore,
        clock = { System.currentTimeMillis() },
    )
}
