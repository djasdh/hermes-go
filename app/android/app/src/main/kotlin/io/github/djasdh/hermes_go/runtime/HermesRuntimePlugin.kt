package io.github.djasdh.hermes_go.runtime

import android.util.Log
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * Flutter bridge for the local Hermes runtime:
 *
 *   MethodChannel  hermes/runtime
 *   EventChannel   hermes/runtime/events
 *
 * `bridgeCall` is a thin escape hatch for Hermes Gateway methods that do not
 * yet have a typed Dart service; the Node Bridge owns protocol translation.
 */
class HermesRuntimePlugin :
    FlutterPlugin,
    MethodChannel.MethodCallHandler,
    EventChannel.StreamHandler {
    private lateinit var appContext: android.content.Context
    private lateinit var controller: HermesRuntimeController
    private lateinit var methods: MethodChannel
    private lateinit var events: EventChannel
    private var sink: EventChannel.EventSink? = null
    private val eventSink = HermesRuntimeController.EventSink { event ->
        sink?.success(event)
    }

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        appContext = binding.applicationContext
        controller = HermesRuntimeController.get(appContext)
        methods = MethodChannel(binding.binaryMessenger, "hermes/runtime").also {
            it.setMethodCallHandler(this)
        }
        events = EventChannel(binding.binaryMessenger, "hermes/runtime/events").also {
            it.setStreamHandler(this)
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        controller.removeSink(eventSink)
        sink = null
        methods.setMethodCallHandler(null)
        events.setStreamHandler(null)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getStatus" -> result.success(controller.statusMap())
            "getRuntime" -> result.success(controller.runtimeMap())
            "listRuntimes" -> result.success(controller.installedRuntimes())
            "selectRuntime" -> {
                val version = call.argument<String>("version")
                if (version.isNullOrBlank()) {
                    result.error("INVALID_RUNTIME", "selectRuntime requires version", null)
                    return
                }
                controller.selectRuntime(version).fold(
                    onSuccess = result::success,
                    onFailure = { error ->
                        val code = (error as? HermesRuntimeInstaller.Failure)?.code
                            ?: "RUNTIME_SWITCH_FAILED"
                        result.error(code, error.message, null)
                    },
                )
            }
            "start" -> {
                HermesRuntimeService.start(appContext)
                result.success(true)
            }
            "install" -> {
                // Install is deliberately separate from start. This avoids
                // racing a newly started process with an archive replacement.
                controller.install()
                result.success(true)
            }
            "stop" -> {
                HermesRuntimeService.stop(appContext)
                result.success(true)
            }
            "bridgeCall" -> {
                val method = call.argument<String>("method")
                if (method.isNullOrBlank()) {
                    result.error("bad_method", "bridgeCall requires a method", null)
                    return
                }
                val args = call.argument<Map<String, Any?>>("params")
                val params = args?.let { HermesJson.fromMap(it) }
                val gatewayMethod = (args?.get("method") as? String)
                controller.call(method, params) { outcome ->
                    outcome.fold(
                        onSuccess = { value -> result.success(value) },
                        onFailure = { error ->
                            if (error is HermesBridgeProcess.Failure) {
                                Log.i("HermesRuntime", "bridgeCall $method($gatewayMethod) failed: ${error.code} ${error.data}")
                                result.error(error.code, error.message, error.data)
                            } else {
                                Log.i("HermesRuntime", "bridgeCall $method($gatewayMethod) failed: ${error.message}")
                                result.error("bridge_error", error.message, null)
                            }
                        },
                    )
                }
            }
            "getLogs" -> result.success(controller.logs(call.argument<Int>("limit") ?: 100))
            "getConnectionConfig" -> result.success(controller.connectionConfigMap())
            "setConnectionConfig" -> {
                val raw = call.arguments as? Map<*, *>
                val next = try {
                    HermesConnectionConfig.fromMap(raw)
                } catch (error: Exception) {
                    result.error("INVALID_CONFIG", error.message ?: "Invalid connection configuration", null)
                    return
                }
                controller.saveConnectionConfig(next) { outcome ->
                    outcome.fold(
                        onSuccess = { result.success(it) },
                        onFailure = { error ->
                            val code = when (error) {
                                is HermesConnectionSaveException -> error.code
                                is HermesConnectionConfigException -> "INVALID_CONFIG"
                                else -> "CONFIG_SAVE_FAILED"
                            }
                            result.error(code, error.message ?: "Could not save connection configuration", null)
                        },
                    )
                }
            }
            else -> result.notImplemented()
        }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        sink = events
        controller.addSink(eventSink)
        events.success(mapOf("type" to "status", "status" to controller.statusMap()))
        controller.consumeFocus()?.let(events::success)
    }

    override fun onCancel(arguments: Any?) {
        controller.removeSink(eventSink)
        sink = null
    }
}
