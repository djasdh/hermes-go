package io.github.djasdh.hermes_go.phone

import io.github.djasdh.hermes_go.offline.actions.PhoneActionException
import io.github.djasdh.hermes_go.offline.actions.PhoneNotificationListener
import io.github.djasdh.hermes_go.phone.trace.PhoneTrace
import io.github.djasdh.hermes_go.phone.trace.PhoneTraceStore
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Native dispatch contract for the offline object-chain groups (C). */
class PhoneOfflineDispatchTest {
    private val calendarQueries = mutableListOf<Triple<LocalDate, LocalDate, ZoneId>>()
    private val dataCalls = mutableListOf<Pair<String, Map<String, Any?>>>()
    private var dataFailure: Exception? = null
    private var dataResult: Map<String, Any?> = mapOf("ok" to true, "items" to emptyList<Any?>())
    private val core = PhoneCore(object : PhoneEnv {
        override fun enabled() = true
        override fun policies() = PhonePolicies()
        override fun isLocked() = false
        override fun a11yState() = A11yState.DISABLED
        override fun backgroundUnavailable() = "unavailable"
        override fun zone() = ZoneId.of("Asia/Shanghai")
        override fun notifyFix(kind: String) {}
        override fun sleep(ms: Long) {}
        override fun driver(screen: PhoneScreen): PhoneDriver? = null
        override fun gate(): UserGate? = null
        override fun dataAction(name: String, args: Map<String, Any?>): Map<String, Any?> {
            dataCalls += name to args
            dataFailure?.let { throw it }
            return dataResult
        }
        override fun system() = object : SystemApi {
            override fun apps() = emptyList<AppEntry>()
            override fun isInstalled(pkg: String) = false
            override fun prepareLaunch(app: AppEntry): Either<String, SystemLaunch> = error("unexpected")
            override fun prepareUrl(url: String): Either<String, SystemLaunch> = error("unexpected")
            override fun prepareIntent(spec: IntentSpec, selectedApp: AppEntry?): Either<String, SystemLaunch> = error("unexpected")
            override fun launch(plan: SystemLaunch, dispatch: PhoneTasks.SystemDispatch): SysResult = error("unexpected")
            override fun notify(title: String, text: String): SysResult = error("unexpected")
            override fun clipboardSet(text: String): SysResult = error("unexpected")
            override fun clipboardGet(): SysResult = error("unexpected")
            override fun calendarList(start: LocalDate, until: LocalDate, zone: ZoneId): SysResult {
                calendarQueries += Triple(start, until, zone)
                return SysResult(true, """{"status":"verified","events":[]}""")
            }
        }
    }, PhoneTasks(), ActionLog())

    @After fun close() = core.worker.shutdown()

    @Test fun catalogExposesEveryObjectActionGroup() {
        val groups = listOf(
            "media", "video", "audio", "contacts", "notifications",
            "embedding", "vectors", "vision", "annotation", "resources", "search",
        )
        for (name in groups) {
            val tool = PhoneToolCatalog.tools.singleOrNull { it.name == name }
            assertNotNull("missing native catalog tool $name", tool)
            val action = tool!!.properties["action"] as? Map<*, *>
            if (name == "search") {
                assertNull(action)
                assertEquals(listOf("query"), tool.required)
                continue
            }
            assertNotNull("$name needs action property", action)
            val values = action!!["enum"] as? List<*>
            assertNotNull("$name action needs enum", values)
            assertTrue("$name action enum must not be empty", values!!.isNotEmpty())
            assertTrue("$name must be a known tool name", name in PhoneToolCatalog.names)
        }
        val calendar = PhoneToolCatalog.tools.single { it.name == PhoneToolCatalog.CALENDAR_LIST }
        val calendarAction = calendar.properties["action"] as? Map<*, *>
        assertNotNull("calendar_list needs an action selector for the new group", calendarAction)
        val calendarValues = calendarAction!!["enum"] as? List<*>
        assertTrue(calendarValues.orEmpty().containsAll(listOf("events", "get", "attendees", "reminders")))
    }

    @Test fun calendarListActionRoutesNewGroupWhileLegacyStaysUnchanged() {
        val withAction = core.call(PhoneToolCatalog.CALENDAR_LIST, mapOf("action" to "events"))
        assertFalse(withAction.text, withAction.isError)
        assertTrue("calendar action must not hit legacy system query", calendarQueries.isEmpty())

        val legacy = core.call(PhoneToolCatalog.CALENDAR_LIST,
            mapOf("start_date" to "2026-12-19", "end_date" to "2026-12-20"))
        assertFalse(legacy.text, legacy.isError)
        assertEquals(1, calendarQueries.size)
        assertTrue(dataCalls.none { it.first == PhoneToolCatalog.CALENDAR_LIST && !it.second.containsKey("action") })
    }

    @Test fun everyObjectGroupRoutesToDataDispatcherAndReturnsJsonMap() {
        val groups = PhoneToolCatalog.OBJECT_GROUPS + PhoneToolCatalog.CALENDAR_LIST
        for (name in groups) {
            dataCalls.clear()
            val props = PhoneToolCatalog.tools.single { it.name == name }.properties
            val args = if (name == "search") mapOf("query" to "猫") else {
                val actions = (props.getValue("action") as Map<*, *>)["enum"] as List<*>
                mapOf("action" to actions.first())
            }
            val out = core.call(name, args)
            assertFalse("$name: ${out.text}", out.isError)
            assertEquals(name, dataCalls.single().first)
            assertEquals(args, dataCalls.single().second)
            @Suppress("UNCHECKED_CAST")
            val parsed = Json.parse(out.text) as Map<String, Any?>
            assertEquals(true, parsed["ok"])
            assertEquals(emptyList<Any?>(), parsed["items"])
        }
        assertTrue(calendarQueries.isEmpty())
    }

    @Test fun phoneActionExceptionKeepsStablePhoneErrorCode() {
        dataFailure = PhoneActionException("PERMISSION_DENIED", "没有读取相册的权限")
        val out = core.call("media", mapOf("action" to "list"))
        assertTrue(out.isError)
        assertFalse(out.text.contains("INTERNAL_ERROR"))
        @Suppress("UNCHECKED_CAST")
        val parsed = Json.parse(out.text) as Map<String, Any?>
        assertEquals("PERMISSION_DENIED", parsed["code"])
        assertEquals("没有读取相册的权限", parsed["message"])
    }

    @Test fun securityExceptionBecomesPermissionErrorAndBlankCodeFallsBack() {
        dataFailure = SecurityException("denied by provider")
        val denied = core.call("contacts", mapOf("action" to "list"))
        assertTrue(denied.isError)
        @Suppress("UNCHECKED_CAST")
        val deniedJson = Json.parse(denied.text) as Map<String, Any?>
        assertEquals("PERMISSION_DENIED", deniedJson["code"])

        dataFailure = PhoneActionException("", "empty code")
        val blank = core.call("audio", mapOf("action" to "tracks"))
        @Suppress("UNCHECKED_CAST")
        val blankJson = Json.parse(blank.text) as Map<String, Any?>
        assertEquals("ERROR", blankJson["code"])
    }

    @Test fun traceAcceptsNewGroupsAndPersistsThem() {
        val time = AtomicLong(100)
        val saved = mutableListOf<Map<String, Any?>>()
        val trace = PhoneTrace(time::get, saved::add, "00000000-0000-0000-0000-000000000002")
        val tasks = PhoneTasks(clock = time::get).also { task -> task.addListener { trace.state(task, it) } }
        val caller = PhoneCaller("session", "run", "call", 1)
        val output = trace.call(tasks, caller, "media", time.get()) {
            (tasks.begin() as PhoneTasks.Begin.Go).owner.also(trace::bind)
            time.addAndGet(5)
            ToolOutput("""{"ok":true}""")
        }
        assertEquals("""{"ok":true}""", output.text)
        tasks.endTask()
        @Suppress("UNCHECKED_CAST")
        val call = (saved.single()["calls"] as List<Map<String, Any?>>).single()
        assertEquals("media", call["tool"])
        var disk: String? = null
        assertTrue(PhoneTraceStore({ disk }, { disk = it; true }).append(saved.single()))
        val reloaded = PhoneTraceStore({ disk }, { true }).all().single()
        @Suppress("UNCHECKED_CAST")
        val kept = (reloaded["calls"] as List<Map<String, Any?>>).single()
        assertEquals("media", kept["tool"])
        assertTrue(PhoneToolCatalog.TRACE_TOOL_NAMES.containsAll(PhoneToolCatalog.names))
    }

    @Test fun notificationListenerUsesSystemListenerBaseAndSharedDatabaseName() {
        assertEquals(
            "android.service.notification.NotificationListenerService",
            PhoneNotificationListener::class.java.superclass?.name,
        )
        assertEquals("phone-notifications.db", io.github.djasdh.hermes_go.offline.actions.NotificationActionContract.DATABASE_NAME)
    }
}
