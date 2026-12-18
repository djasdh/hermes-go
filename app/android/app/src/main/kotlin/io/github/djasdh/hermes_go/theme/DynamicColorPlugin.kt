package io.github.djasdh.hermes_go.theme

import android.content.Context
import android.os.Build
import io.github.djasdh.hermes_go.phone.PhoneRegistry
import io.github.djasdh.hermes_go.phone.a11y.OverlayPalette
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * Wallpaper colours for 设置 › 外观 › 跟随壁纸: MethodChannel `hermes/dynamic_color`
 * (see lib/state/appearance_state.dart).
 *
 * `palette` answers the system's Monet tones (`system_accent1_*`, `system_neutral1_500`) on
 * Android 12 and later, null before that. The app only takes the hue and chroma and builds its
 * own quiet palette from them, so no Material dependency is needed.
 *
 * `overlay` receives the active Hermes Go light/dark ColorScheme for the accessibility overlays.
 * It is kept in memory for the running process, persisted so an accessibility service started
 * without Flutter still sees the app's actual theme, and pushes a relayout to the mascot overlay.
 */
class DynamicColorPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    private lateinit var methods: MethodChannel
    private lateinit var context: Context

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        methods = MethodChannel(binding.binaryMessenger, CHANNEL).also { it.setMethodCallHandler(this) }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methods.setMethodCallHandler(null)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "palette" -> result.success(palette())
            "overlay" -> setOverlay(call, result)
            else -> result.notImplemented()
        }
    }

    private fun setOverlay(call: MethodCall, result: MethodChannel.Result) {
        val dark = call.argument<Boolean>("dark") ?: false
        val values = OVERLAY_KEYS.associateWith { call.argument<Number>(it)?.toInt() }
        if (values.values.any { it == null }) {
            result.error("INVALID_ARGS", "overlay colours are required", null)
            return
        }
        val base = if (dark) OverlayPalette.DARK else OverlayPalette.LIGHT
        fun color(key: String) = values.getValue(key)!!
        val palette = OverlayPalette(
            surfaceTop = color("surface"), surfaceBottom = color("surfaceAlt"),
            hairline = color("line"), outline = color("outline"), rim = base.rim, shadow = base.shadow,
            ink = color("ink"), muted = color("muted"), faint = color("faint"),
            accent = color("accent"), onAccent = color("onAccent"),
            accentSoft = color("soft"), onAccentSoft = color("onSoft"),
            field = color("field"), tonal = color("tonal"), ripple = base.ripple,
            danger = color("danger"), dangerSoft = color("dangerSoft"), onDangerSoft = color("onDangerSoft"), dark = dark,
        )
        overlay = palette
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(K_DARK, dark)
        for ((key, value) in values) prefs.putInt(key, value!!)
        prefs.apply()
        PhoneRegistry.mascotHost?.refreshTheme()
        result.success(null)
    }

    private fun palette(): Map<String, Long>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return runCatching {
            fun tone(id: Int): Long = context.getColor(id).toLong() and 0xFFFFFFFFL
            mapOf(
                "accent" to tone(android.R.color.system_accent1_500),
                "accentLight" to tone(android.R.color.system_accent1_600),
                "accentDark" to tone(android.R.color.system_accent1_200),
                "neutral" to tone(android.R.color.system_neutral1_500),
            )
        }.getOrNull()
    }

    companion object {
        private const val CHANNEL = "hermes/dynamic_color"
        private const val PREFS = "hermes_overlay_theme"
        private const val K_DARK = "dark"
        private val OVERLAY_KEYS = listOf(
            "surface", "surfaceAlt", "field", "tonal", "ink", "muted", "faint", "line", "outline",
            "accent", "onAccent", "soft", "onSoft", "danger", "dangerSoft", "onDangerSoft",
        )

        @Volatile internal var overlay: OverlayPalette? = null
            private set

        /** 当前实际主题调色板：优先内存值，进程被重建时回退到上次 Flutter 同步并持久化的值。 */
        internal fun currentOverlay(context: Context): OverlayPalette? {
            overlay?.let { return it }
            val prefs = (context.applicationContext ?: context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!prefs.contains("surface")) return null
            val dark = prefs.getBoolean(K_DARK, false)
            val base = if (dark) OverlayPalette.DARK else OverlayPalette.LIGHT
            fun read(key: String, fallback: Int): Int =
                if (prefs.contains(key)) prefs.getInt(key, fallback) else fallback
            val loaded = OverlayPalette(
                surfaceTop = read("surface", base.surfaceTop),
                surfaceBottom = read("surfaceAlt", base.surfaceBottom),
                hairline = read("line", base.hairline),
                outline = read("outline", base.outline),
                rim = base.rim,
                shadow = base.shadow,
                ink = read("ink", base.ink),
                muted = read("muted", base.muted),
                faint = read("faint", base.faint),
                accent = read("accent", base.accent),
                onAccent = read("onAccent", base.onAccent),
                accentSoft = read("soft", base.accentSoft),
                onAccentSoft = read("onSoft", base.onAccentSoft),
                field = read("field", base.field),
                tonal = read("tonal", base.tonal),
                ripple = base.ripple,
                danger = read("danger", base.danger),
                dangerSoft = read("dangerSoft", base.dangerSoft),
                onDangerSoft = read("onDangerSoft", base.onDangerSoft),
                dark = dark,
            )
            overlay = loaded
            return loaded
        }
    }
}

/**
 * The palette's light accent, for notification colour: the Dart side keeps it in
 * SharedPreferences (`appearance.notify_color`) whenever the palette changes.
 */
object ThemeAccent {
    private const val PREFS = "FlutterSharedPreferences"
    private const val KEY = "flutter.appearance.notify_color"

    /** 雾蓝, until the app has written one. */
    private const val DEFAULT = 0xFF4B67B4.toInt()

    fun notificationColor(context: Context): Int = runCatching {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(KEY)) prefs.getLong(KEY, 0L).toInt() else DEFAULT
    }.getOrDefault(DEFAULT)
}
