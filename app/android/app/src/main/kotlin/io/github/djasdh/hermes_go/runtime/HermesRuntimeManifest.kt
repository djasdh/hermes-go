package io.github.djasdh.hermes_go.runtime

import android.content.Context
import org.json.JSONObject

/**
 * Manifest emitted by `runtime/hermes/build_runtime.py` and packaged in
 * assets/runtime/hermes-manifest.json for the arm64 flavor.
 */
data class HermesRuntimeManifest(
    val runtime: String,
    val protocolVersion: Int,
    val hostVersion: String,
    val runtimeVersion: String,
    val abi: String,
    val archive: String,
    val archiveBytes: Long,
    val archiveSha256: String,
    val uncompressedBytes: Long,
    val hermesVersion: String,
    val hermesCommit: String,
    val sharedCommit: String,
    val desktopCommit: String,
    val nodeVersion: String,
    val nodeMinimumMajor: Int,
    val pythonVersion: String,
    val bridgeVersion: String,
    val capabilities: List<String>,
) {
    companion object {
        const val SUPPORTED_PROTOCOL = 2
        const val ASSET = "runtime/hermes-manifest.json"

        fun load(context: Context): HermesRuntimeManifest =
            context.assets.open(ASSET).use(::parse)

        fun parse(input: java.io.InputStream): HermesRuntimeManifest {
            val text = input.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(text)
            return HermesRuntimeManifest(
                runtime = json.optString("runtime", "hermes-headless"),
                protocolVersion = json.optInt("protocolVersion"),
                hostVersion = json.optString("hostVersion", json.optString("bridgeVersion")),
                runtimeVersion = json.getString("runtimeVersion"),
                abi = json.getString("abi"),
                archive = json.getString("archive"),
                archiveBytes = json.getLong("archiveBytes"),
                archiveSha256 = json.getString("archiveSha256"),
                uncompressedBytes = json.optLong("uncompressedBytes", -1L),
                hermesVersion = json.optString("hermesVersion"),
                hermesCommit = json.optString("hermesCommit"),
                sharedCommit = json.optString("sharedCommit"),
                desktopCommit = json.optString("desktopCommit"),
                nodeVersion = json.optString("nodeVersion"),
                nodeMinimumMajor = json.optInt("nodeMinimumMajor", 24),
                pythonVersion = json.optString("pythonVersion"),
                bridgeVersion = json.optString("bridgeVersion"),
                capabilities = buildList {
                    val values = json.optJSONArray("capabilities") ?: return@buildList
                    for (index in 0 until values.length()) {
                        values.optString(index).takeIf { it.isNotBlank() }?.let(::add)
                    }
                },
            )
        }
    }
}
