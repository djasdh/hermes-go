package io.github.djasdh.hermes_go.runtime

import android.content.Context
import org.json.JSONObject

/**
 * Manifest emitted by `runtime/hermes/build_runtime.py` and packaged in
 * assets/runtime/hermes-manifest.json for the arm64 flavor.
 */
data class HermesRuntimeManifest(
    val runtimeVersion: String,
    val abi: String,
    val archive: String,
    val archiveBytes: Long,
    val archiveSha256: String,
    val uncompressedBytes: Long,
    val hermesVersion: String,
    val nodeVersion: String,
    val pythonVersion: String,
    val bridgeVersion: String,
) {
    companion object {
        const val ASSET = "runtime/hermes-manifest.json"

        fun load(context: Context): HermesRuntimeManifest =
            context.assets.open(ASSET).use(::parse)

        fun parse(input: java.io.InputStream): HermesRuntimeManifest {
            val text = input.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(text)
            return HermesRuntimeManifest(
                runtimeVersion = json.getString("runtimeVersion"),
                abi = json.getString("abi"),
                archive = json.getString("archive"),
                archiveBytes = json.getLong("archiveBytes"),
                archiveSha256 = json.getString("archiveSha256"),
                uncompressedBytes = json.optLong("uncompressedBytes", -1L),
                hermesVersion = json.optString("hermesVersion"),
                nodeVersion = json.optString("nodeVersion"),
                pythonVersion = json.optString("pythonVersion"),
                bridgeVersion = json.optString("bridgeVersion"),
            )
        }
    }
}
