package io.github.djasdh.hermes_go.phone

import io.github.djasdh.hermes_go.phone.runtime.PhonePlan
import io.github.djasdh.hermes_go.phone.runtime.PhonePlanResult
import io.github.djasdh.hermes_go.phone.runtime.PlanOutcome
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Real registry -> real Core -> selected worker. Only device services are synthetic. */
class PhoneTaskSessionsTest {
    private val ids = AtomicLong()
    private val time = AtomicLong(1_000)
    @Volatile private var beforeTaskClock: () -> Unit = {}
    private fun taskClock(): Long { beforeTaskClock(); return time.get() }
    private val worker = SerialWorker("session-test", time::get) { false }
    private val backgroundWorkers = java.util.Collections.synchronizedList(mutableListOf<SerialWorker>())
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var confirm: (ConfirmRequest) -> Decision = { Decision.UNAVAILABLE }
    private val actions = AtomicLong()
    private val reads = AtomicLong()
    private val recordedPlans = java.util.concurrent.CopyOnWriteArrayList<PhonePlanResult>()
    private val backgroundPreparations = AtomicLong()
    @Volatile private var backgroundPreparation: () -> String? = { null }
    private var lastOpenedDriver: PhoneDriver? = null
    @Volatile private var open: (PhoneAppIdentity) -> ActionResult = { error("unexpected launch") }
    @Volatile private var appEntries = listOf(AppEntry("Example", PhoneAppIdentity("example.app", 10123)))
    @Volatile private var prepareLaunch: (AppEntry) -> SystemLaunch = { TestSystemLaunch(SystemTarget.Known(it)) }
    @Volatile private var launch: (SystemLaunch, PhoneTasks.SystemDispatch) -> SysResult = { _, _ -> error("unexpected launch") }
    @Volatile private var prepareUrl: (String) -> SystemLaunch = { error("unexpected URL") }

    @Volatile private var changed: () -> Unit = {}
    @Volatile private var lookup: () -> Unit = {}
    @Volatile private var observe: () -> Unit = {}
    @Volatile private var cleanup: (Long) -> Unit = {}
    @Volatile private var cleanupDispatch: (() -> Unit) -> Unit = { it() }
    @Volatile private var cancelScope: (PhoneTaskSessions.Task, PhoneTasks.Snapshot) -> Unit = { task, state ->
        if (state.stopped) task.activeWorker?.interruptCurrent(task.tasks)
    }
    @Volatile private var enabled = true
    @Volatile private var locked = false
    @Volatile private var beforeRecoveryRead: () -> Unit = {}
    private var handoff: (String) -> HandoffResult = { HandoffResult.STOP }
    private val env = object : PhoneEnv {
        override fun enabled() = enabled
        override fun recordPlanRun(owner: PhoneTasks.Owner, plan: PhonePlan, result: PhonePlanResult,
                                   traceStart: Int?, traceEnd: Int?) { recordedPlans += result }
        override fun policies() = PhonePolicies()
        override fun isLocked() = locked
        override fun gate() = object : UserGate {
            override fun confirm(request: ConfirmRequest) = this@PhoneTaskSessionsTest.confirm(request)
            override fun handoff(reason: String, timeoutMs: Long) = this@PhoneTaskSessionsTest.handoff(reason)
            override fun status(text: String?) {}
        }
        override fun driver(screen: PhoneScreen) = object : PhoneDriver {
            override val screen = screen
            override fun availability() = Availability(true)
            override fun foregroundPackage() = "example.app"
            override fun observe(detail: Boolean, image: Boolean): ScreenSnapshot { reads.incrementAndGet(); this@PhoneTaskSessionsTest.observe(); return ScreenSnapshot("${screen.prefix}1", "screen", "Example", "example.app") }
            override fun collect(screenId: String, listElementId: Int, maxPages: Int, until: String?) = error("unexpected collect")
            override fun target(screenId: String, elementId: Int) = TargetInfo(screenId, elementId, "button", "Button", "example.app", "Example", false, false, false)
            override fun perform(action: PhoneAction): ActionResult { actions.incrementAndGet(); return ActionResult(true, "done") }
            override fun open(target: PhoneAppIdentity): ActionResult =
                this@PhoneTaskSessionsTest.open(target).also { if (it.ok) lastOpenedDriver = this }
        }
        override fun a11yState() = A11yState.CONNECTED
        override fun backgroundUnavailable() = "unavailable"
        override fun zone() = ZoneId.of("UTC")
        override fun notifyFix(kind: String) {}
        override fun system() = object : SystemApi {
            override fun apps(): List<AppEntry> { lookup(); return appEntries }
            override fun isInstalled(pkg: String) = true
            override fun prepareLaunch(app: AppEntry): Either<String, SystemLaunch> = Either.Right(this@PhoneTaskSessionsTest.prepareLaunch(app))
            override fun launch(plan: SystemLaunch, dispatch: PhoneTasks.SystemDispatch): SysResult = this@PhoneTaskSessionsTest.launch(plan, dispatch)
            override fun prepareUrl(url: String): Either<String, SystemLaunch> = Either.Right(this@PhoneTaskSessionsTest.prepareUrl(url))
            override fun prepareIntent(spec: IntentSpec, selectedApp: AppEntry?): Either<String, SystemLaunch> = error("unexpected intent")
            override fun notify(title: String, text: String): SysResult = error("unexpected notify")
            override fun clipboardSet(text: String): SysResult = error("unexpected clipboard")
            override fun clipboardGet(): SysResult = error("unexpected clipboard")
        }
    }
    private val legacy = PhoneTasks(clock = ::taskClock, idSource = ids::incrementAndGet)
    private val legacyCore = PhoneCore(env, legacy, ActionLog(), worker)
    private var journalBytes: String? = null
    @Volatile private var journalCommit: (String) -> Boolean = { journalBytes = it; true }
    private val journal = PhoneTaskJournal({ journalBytes }, { journalCommit(it) })
    // Deadline reads must not trip the Tasks.begin barrier used by the reserved-successor test.
    private val sessions = PhoneTaskSessions(time::get, ids::incrementAndGet,
        { tasks, _ -> PhoneCore(env, tasks, ActionLog(), worker) }, legacy, legacyCore, { changed() }, settleResources = { cleanup(it) }, dispatchCleanup = { cleanupDispatch(it) }, cancelScope = { task, state -> cancelScope(task, state) },
        journal = journal,
        recoveryReady = {
            val ready = env.enabled() && !env.isLocked()
            beforeRecoveryRead()
            ready
        },
        prepareBackground = { _, _ -> backgroundPreparations.incrementAndGet(); backgroundPreparation() },
        createBackgroundWorker = { SerialWorker("session-background", time::get) { false }.also { backgroundWorkers += it } })
    private fun admit(session: String?, run: String = "1") = sessions.admit(session?.let { PhoneCaller(it, run, "call", runLifecycle = 1) })
    private fun invoke(session: String?, run: String = "1", tool: String = PhoneToolCatalog.APPS) =
        sessions.run(admit(session, run), tool, emptyMap())
    private fun task(session: String, run: String = "1") = sessions.all().single { it.sessionId == session && it.runId == run }
    private fun end(session: String, run: String = "1") { sessions.admitEnd(session, run)?.let(sessions::settleEnd) }
    @After fun close() { pool.shutdownNow(); worker.shutdown(); backgroundWorkers.toList().forEach { it.shutdown() } }

    private fun journalCount(): Int = journalBytes?.let { ((Json.parse(it) as Map<*, *>)["records"] as List<*>).size } ?: 0
    private fun journalTokens(): List<Any?> = journalBytes?.let { bytes ->
        ((Json.parse(bytes) as Map<*, *>)["records"] as List<*>).map { (it as Map<*, *>)["token"] } } ?: emptyList()

    @Test fun detachedMascotCallsRespectRunFencesWithoutCreatingPhoneTask() {
        val caller = PhoneCaller("sess-mascot", "run-mascot", "call-1", runLifecycle = 1)
        assertNull(sessions.detachedRefusal(caller))
        assertTrue(sessions.all().none { it.sessionId == "sess-mascot" })
        assertNotNull(sessions.detachedRefusal(PhoneCaller("sess-mascot", "run-mascot", "call-1", runLifecycle = 0)))
        // 精确 run 结束后，该会话/回合的吉祥物调用被拒绝；其他会话仍可用。
        end("sess-mascot", "run-mascot")
        assertEquals(PhoneTasks.RUN_ENDED_MESSAGE, sessions.detachedRefusal(caller))
        assertNull(sessions.detachedRefusal(PhoneCaller("other", "run-other", "call-2", runLifecycle = 1)))
        // 不占任务配额、不产生任务记录。
        assertTrue(sessions.all().none { it.sessionId == "sess-mascot" })
    }

    @Test fun interruptingTheCallerDuringAnAppQueryDoesNotReportAUserStopOrRetryTheQuery() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicLong()
        lookup = {
            calls.incrementAndGet()
            entered.countDown()
            release.await()
        }
        val result = java.util.concurrent.FutureTask { legacyCore.call(PhoneToolCatalog.APPS, emptyMap()) }
        val caller = Thread(result)
        try {
            caller.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val owner = checkNotNull(legacy.activeOwner())
            caller.interrupt()
            val out = result.get(5, TimeUnit.SECONDS)
            assertTrue(out.isError)
            assertEquals("本次手机调用被中断。请先核对回执和当前状态，不要自动重试。", out.text)
            assertEquals(1L, calls.get())
            assertTrue(legacy.isCurrent(owner))
            assertFalse(legacy.isStopped())
        } finally {
            release.countDown()
            caller.interrupt()
            caller.join(5_000)
        }
    }

    @Test fun callerCapabilitySurvivesRetirementAndOnlyANewLaunchResetsIt() {
        sessions.beginCallerLaunch()
        assertEquals(mapOf("launch" to 1L, "modernSeen" to false), sessions.callerCapability())
        assertFalse(invoke(null).isError)
        assertEquals(false, sessions.callerCapability()["modernSeen"])
        assertFalse(invoke("A").isError)
        sessions.retire()
        assertEquals(mapOf("launch" to 1L, "modernSeen" to true), sessions.callerCapability())
        sessions.beginCallerLaunch()
        assertEquals(mapOf("launch" to 2L, "modernSeen" to false), sessions.callerCapability())
    }

    @Test fun evenARejectedModernAdmissionProvesThisLaunchIsNotLegacyOnly() {
        sessions.beginCallerLaunch()
        val lease = checkNotNull(sessions.tryReserveSelfCheck())
        try {
            assertTrue(sessions.run(admit("A"), PhoneToolCatalog.APPS, emptyMap()).isError)
            assertEquals(true, sessions.callerCapability()["modernSeen"])
        } finally { sessions.releaseSelfCheck(lease) }
    }

    @Test fun coldStopAllInvalidatesOldAdmissionAndPromptWithoutAStoppedEdgeOrHold() {
        val prompt = checkNotNull(legacy.beforeTaskOwner())
        val queued = admit(null)
        val notices = mutableListOf<PhoneTasks.Snapshot>()
        legacy.addListener { notices += it }
        sessions.stopAll("screen off")
        assertFalse(legacy.isCurrent(prompt))
        assertFalse(legacy.isStopped())
        assertTrue(notices.isNotEmpty())
        assertTrue(notices.none { it.stopped })
        assertTrue(sessions.snapshot().none { it["stopped"] == true })
        assertTrue(sessions.run(queued, PhoneToolCatalog.APPS, emptyMap()).isError)
        assertEquals(0L, legacy.snapshot().id)
        assertFalse(invoke(null).isError) // No 30-second delay for a genuinely new admission.
    }

    @Test fun stopAllFencesAnUnstartedModernCallWithoutPoisoningItsSession() {
        val queued = admit("A")
        val record = task("A")
        val before = record.tasks.snapshot()
        sessions.stopAll("screen off")
        assertTrue(record.tasks.snapshot().lifecycle > before.lifecycle)
        assertFalse(record.tasks.isStopped())
        assertFalse(record.stopped)
        assertTrue(sessions.run(queued, PhoneToolCatalog.APPS, emptyMap()).isError)
        assertEquals(0L, record.tasks.snapshot().id)
        assertFalse(invoke("A").isError)
        assertFalse(invoke("A", "2").isError)
    }

    @Test fun stopAllDoesNotFenceAFinishedSessionsNextRunOrReopenItsEndedRun() {
        assertFalse(invoke("A").isError)
        end("A")
        val finished = task("A")
        assertFalse(finished.tasks.snapshot().active)
        sessions.stopAll("screen off")
        assertFalse(finished.tasks.isStopped())
        assertFalse(finished.stopped)
        assertTrue(invoke("A").isError) // The exact host run-end fence is still permanent.
        assertFalse(invoke("A", "2").isError)
    }

    @Test fun stopDuringRunEndCleanupDoesNotFenceTheNextRun() {
        assertFalse(invoke("A").isError)
        val owner = checkNotNull(task("A").tasks.activeOwner())
        val end = checkNotNull(sessions.admitEnd("A", "1"))
        assertTrue(end.tasks.isActive) // Interrupt after the end is accepted, before cleanup.
        sessions.stopAll("service disconnected")
        sessions.settleEnd(end)
        assertFalse(end.tasks.isCurrent(owner))
        assertTrue(invoke("A").isError)
        assertFalse(invoke("A", "2").isError)
    }

    @Test fun stopAllEndsAnIdleProjectedLegacyScopeWithoutHoldingOrKeepingItsApprovals() {
        assertFalse(invoke(null).isError)
        val oldOwner = checkNotNull(legacy.activeOwner())
        legacy.approve("example.app"); legacy.waive()
        time.addAndGet(legacy.idleMs + 1)
        assertFalse(legacy.snapshot().active)
        assertTrue(legacy.isActive)
        sessions.stopAll("screen off")
        assertFalse(legacy.isActive)
        assertFalse(legacy.isStopped())
        assertFalse(legacy.isCurrent(oldOwner))
        assertFalse(legacy.isApproved("example.app"))
        assertFalse(legacy.isWaived)
        assertEquals(0, journalCount())
        assertFalse(invoke(null).isError)
        assertNotEquals(oldOwner.taskId, legacy.snapshot().id)
    }

    @Test fun pauseWaitExpiresWithoutStoppingTheSameRunOrDroppingItsAppApproval() {
        checkPausedAppsCall(interrupt = false)
    }

    @Test fun interruptedPauseWaitDoesNotReportThatTheUserStoppedOrResumeTheTask() {
        checkPausedAppsCall(interrupt = true)
    }

    private fun checkPausedAppsCall(interrupt: Boolean) {
        // Start the legacy task without any prior worker, lease or queued admission.
        val tasks = legacy
        val owner = (tasks.begin() as PhoneTasks.Begin.Go).owner
        assertTrue(tasks.confirmIfCurrent(owner, "example.app"))
        assertTrue(tasks.setPausedIfCurrent(owner, true))
        var appLists = 0
        lookup = { appLists++ }
        val result = java.util.concurrent.FutureTask { invoke(null) }
        val caller = Thread(result)
        try {
            caller.start()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            // This sole APPS call has no journal or running predecessor. Its first timed wait
            // is the pause, before preparation or the screen worker can run.
            var waiting = caller.state == Thread.State.TIMED_WAITING
            while (!waiting && !result.isDone && System.nanoTime() < until) {
                caller.join(10)
                waiting = caller.state == Thread.State.TIMED_WAITING
            }
            assertTrue("the paused call did not enter its wait", waiting)
            if (interrupt) caller.interrupt() else time.addAndGet(PhoneCore.PAUSE_WAIT_MS)
            val out = result.get(5, TimeUnit.SECONDS)
            assertTrue(out.isError)
            if (interrupt) assertEquals("原任务或本次调用已失效，本次操作没有继续执行。", out.text)
            else assertEquals(PhoneTasks.PAUSE_TIMEOUT_MESSAGE, out.text)
            assertEquals(0, appLists)
            assertTrue(tasks.isCurrent(owner))
            assertTrue(tasks.isPaused)
            assertFalse(tasks.isStopped())
            assertTrue(tasks.isApproved("example.app"))
            assertTrue(tasks.setPausedIfCurrent(owner, false))
            assertFalse(invoke(null).isError)
            assertEquals(1, appLists)
        } finally {
            caller.interrupt()
            caller.join(5_000)
        }
    }

    @Test fun stopAllStillStopsAPausedTaskEvenBeyondItsIdleTimeout() {
        assertFalse(invoke(null).isError)
        legacy.setPaused(true)
        time.addAndGet(legacy.idleMs + 1)
        sessions.stopAll("screen off")
        assertFalse(legacy.isPaused)
        assertTrue(legacy.isStopped())
        assertTrue(invoke(null).isError)
    }

    @Test fun repeatedAmbientStopDoesNotRenewAnInactiveTasksExistingHold() {
        assertFalse(invoke(null).isError)
        sessions.stopAll("first stop")
        val stoppedEpoch = legacy.admissionEpoch()
        time.addAndGet(legacy.stopHoldMs / 2)
        sessions.stopAll("second screen-off receiver")
        assertTrue(legacy.admissionEpoch() > stoppedEpoch)
        assertTrue(legacy.isStopped())
        assertEquals("first stop", legacy.snapshot().stopReason)
        time.addAndGet(legacy.stopHoldMs - legacy.stopHoldMs / 2)
        assertFalse(legacy.isStopped())
        assertFalse(invoke(null).isError)
    }

    @Test fun legacyRetryDoesNotExtendAnEnvironmentStop() {
        assertFalse(invoke(null).isError)
        val owner = checkNotNull(legacy.activeOwner())
        sessions.stopAll("service disconnected")
        time.addAndGet(legacy.stopHoldMs - 1)
        assertTrue(invoke(null).isError)
        time.incrementAndGet()
        assertFalse(invoke(null).isError)
        assertFalse(legacy.isCurrent(owner))
    }

    @Test fun environmentStopAllowsOnlyANewRunAfterReadinessReturnsEvenWithoutHostEnd() {
        assertFalse(invoke("A", tool = PhoneToolCatalog.SCREEN).isError)
        val owner = checkNotNull(task("A").tasks.activeOwner())
        enabled = false
        sessions.stopAll("service disconnected")
        assertTrue(invoke("A", "2").isError)
        enabled = true
        assertFalse(invoke("A", "2", tool = PhoneToolCatalog.SCREEN).isError)
        assertTrue(invoke("A").isError)
        assertFalse(task("A").tasks.isCurrent(owner))
    }

    @Test fun unlockedScreenStopAdmitsOnlyANewRunAndNeverRevivesOldAdmissionsOrGrants() {
        assertFalse(invoke("A").isError)
        val old = task("A")
        val owner = checkNotNull(old.tasks.activeOwner())
        old.tasks.approve("example.app"); old.tasks.waive()
        val queued = admit("A")
        val cold = admit("A", "cold")
        sessions.stopAll("screen off", PhoneTasks.StopSource.SCREEN_OFF)
        assertTrue(invoke("A", "2").isError) // Old admitted calls have not drained.
        assertTrue(sessions.run(queued, PhoneToolCatalog.APPS, emptyMap()).isError)
        assertTrue(sessions.run(cold, PhoneToolCatalog.APPS, emptyMap()).isError)
        assertFalse(invoke("A", "2").isError)
        assertTrue(old.stopped); assertTrue(task("A", "cold").stopped)
        assertTrue(invoke("A").isError); assertTrue(invoke("A", "cold").isError)
        assertFalse(old.tasks.isCurrent(owner))
        assertFalse(old.tasks.confirmIfCurrent(owner, pkg = "late.app", waiveTask = true))
        assertFalse(old.tasks.systemDispatch(owner).commitStart())
        assertFalse(old.tasks.isApproved("late.app"))
        assertFalse(old.tasks.isApproved("example.app")); assertFalse(old.tasks.isWaived)
        val fresh = task("A", "2")
        assertFalse(fresh.tasks.isApproved("example.app")); assertFalse(fresh.tasks.isWaived)
        end("A") // A late old host end cannot finish or stop the successor.
        assertTrue(fresh.tasks.snapshot().active)
        assertFalse(invoke("A", "2").isError)
    }

    @Test fun screenRecoveryRequiresActualEnabledUnlockedAndAnUnseenNonEndedRun() {
        assertFalse(invoke("A").isError)
        sessions.stopAll("screen off", PhoneTasks.StopSource.SCREEN_OFF)
        locked = true
        assertTrue(invoke("A", "2").isError)
        locked = false; enabled = false
        assertTrue(invoke("A", "2").isError)
        enabled = true
        end("A", "already-ended")
        assertTrue(invoke("A", "already-ended").isError)
        end("A") // Host end: the next run starts fresh.
        assertFalse(invoke("A", "2").isError)
        assertTrue(invoke("A").isError)
    }

    @Test fun normalAdmissionsReadRecoveryStateOnlyWhenTryingToClearAnAmbientStop() {
        var readinessReads = 0
        beforeRecoveryRead = { readinessReads++ }
        assertFalse(invoke("A").isError)
        assertFalse(invoke("A").isError)
        assertEquals(0, readinessReads)

        sessions.stopAll("screen off", PhoneTasks.StopSource.SCREEN_OFF)
        locked = true
        assertTrue(invoke("A", "2").isError)
        assertEquals(1, readinessReads)
        locked = false
        assertFalse(invoke("A", "2").isError)
        assertEquals(2, readinessReads)
        assertFalse(invoke("A", "2").isError)
        assertEquals(2, readinessReads)
    }

    @Test fun aReadySampleFromBeforeScreenOffCannotClearTheNewStopFence() {
        assertFalse(invoke("A").isError)
        sessions.stopAll("service disconnected")
        val sampled = CountDownLatch(1)
        val release = CountDownLatch(1)
        beforeRecoveryRead = {
            beforeRecoveryRead = {}
            sampled.countDown()
            check(release.await(2, TimeUnit.SECONDS))
        }
        val raced = pool.submit<PhoneTaskSessions.Admission> { admit("A", "2") }
        try {
            check(sampled.await(2, TimeUnit.SECONDS))
            locked = true
            sessions.stopAll("screen off", PhoneTasks.StopSource.SCREEN_OFF)
        } finally {
            release.countDown()
        }
        val refused = raced.get(2, TimeUnit.SECONDS)
        assertNull(refused.task)
        assertTrue(sessions.run(refused, PhoneToolCatalog.APPS, emptyMap()).isError)
        assertTrue(invoke("A", "2").isError)
        locked = false
        assertFalse(invoke("A", "2").isError)
        assertTrue(invoke("A").isError)
    }

    @Test fun explicitStopRevokesRecoveryEvenAcrossLaterAmbientEventsAndHoldExpiry() {
        assertFalse(invoke("A").isError)
        val old = task("A")
        sessions.stopAll("screen off", PhoneTasks.StopSource.SCREEN_OFF)
        assertTrue(sessions.stop(old, "user stop"))
        sessions.stopAll("service left")
        assertTrue(invoke("A", "2").isError)
        time.addAndGet(old.tasks.stopHoldMs + 1)
        sessions.stopAll("screen off again", PhoneTasks.StopSource.SCREEN_OFF)
        assertTrue(invoke("A", "2").isError)
        end("A")
        assertFalse(invoke("A", "2").isError)
    }

    @Test fun screenRecoveryWaitsForTheActualRunningPreparationToReturn() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        lookup = { entered.countDown(); release.await() }
        val running = pool.submit<ToolOutput> {
            sessions.run(admit("A"), PhoneToolCatalog.OPEN, mapOf("app" to "example.app"))
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertNull(task("A").activeWorker) // OPEN resolves its app before selecting a worker.
            sessions.stopAll("screen off", PhoneTasks.StopSource.SCREEN_OFF)
            assertEquals(PhoneTasks.STOPPED_MESSAGE, admit("A", "2").refusal)
        } finally { release.countDown() }
        assertTrue(running.get(5, TimeUnit.SECONDS).isError)
        lookup = {}
        assertFalse(invoke("A", "2").isError)
    }

    @Test fun screenRecoveryWaitsForAnInterruptedWorkerBodyToExit() {
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        lookup = {
            entered.countDown()
            try {
                release.await()
            } catch (stop: InterruptedException) {
                interrupted.countDown()
                release.await()
                throw stop
            }
        }
        val running = pool.submit<ToolOutput> { invoke("A") }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertSame(worker, task("A").activeWorker)
            sessions.stopAll("screen off", PhoneTasks.StopSource.SCREEN_OFF)
            assertTrue(interrupted.await(5, TimeUnit.SECONDS))
            assertEquals(PhoneTasks.STOPPED_MESSAGE, admit("A", "2").refusal)
        } finally { release.countDown() }
        assertTrue(running.get(5, TimeUnit.SECONDS).isError)
        lookup = {}
        assertFalse(invoke("A", "2").isError)
    }

    @Test fun screenRecoveryWaitsForCancellationSideEffectsToFinish() {
        assertFalse(invoke("A").isError)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        cancelScope = { record, _ ->
            if (record.sessionId == "A") { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        }
        val stopping = pool.submit { sessions.stopAll("screen off", PhoneTasks.StopSource.SCREEN_OFF) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(task("A").cancelling)
            assertTrue(invoke("A", "2").isError)
            release.countDown(); stopping.get(5, TimeUnit.SECONDS)
            assertFalse(invoke("A", "2").isError)
        } finally { release.countDown() }
    }


    @Test fun screenRecoveryWaitsForClosingPhysicalCleanupAndExplicitFailureRetry() {
        assertFalse(invoke("A", tool = PhoneToolCatalog.SCREEN).isError)
        val old = task("A")
        val cleanups = mutableListOf<() -> Unit>()
        cleanupDispatch = { cleanups += it }
        sessions.stopAll("screen off", PhoneTasks.StopSource.SCREEN_OFF)
        assertTrue(old.closing)
        assertTrue(invoke("A", "2").isError)
        cleanup = { error("unconfirmed physical release") }
        cleanups.removeAt(0).invoke()
        assertTrue(old.cleanupFailed); assertFalse(old.resourcesReleased)
        assertTrue(invoke("A", "2").isError)
        cleanupDispatch = { it() }; cleanup = {}
        assertTrue(sessions.retryCleanup(old.tasks.snapshot().id))
        assertFalse(invoke("A", "2").isError)
        assertTrue(invoke("A").isError)
    }

    @Test fun screenRecoveryWaitsForJournalSettlementAndRetireDropsEligibility() {
        assertFalse(invoke("A", tool = PhoneToolCatalog.SCREEN).isError)
        journalCommit = { false }
        sessions.stopAll("screen off", PhoneTasks.StopSource.SCREEN_OFF)
        assertTrue(task("A").journalFailed)
        assertTrue(invoke("A", "2").isError)
        journalCommit = { journalBytes = it; true }
        assertTrue(sessions.retryJournalStorage())
        assertFalse(invoke("A", "2").isError)
        sessions.stopAll("screen off again", PhoneTasks.StopSource.SCREEN_OFF)
        sessions.retire()
        assertFalse(invoke("A").isError) // A new launch, not recovery of an old Task.
        assertFalse(task("A").stopped)
    }

    @Test fun stopAllExportsTheStopTimeFactWithoutAnEarlierActiveDelivery() {
        val delivered = legacy.snapshot().toMap()
        assertFalse(invoke(null).isError)
        sessions.stopAll("screen off")
        assertEquals(false, delivered["active"])
        assertEquals(true, legacy.snapshot().toMap()["interrupted"])
        val wire = sessions.snapshot().single { it["sessionId"] == null }
        assertEquals(true, wire["stopped"])
        assertEquals(true, wire["interrupted"])
    }

    @Test fun normalFinishImmediatelyBeforeStopAllDoesNotInterruptTheOldDeliveredActiveTask() {
        assertFalse(invoke(null).isError)
        val delivered = legacy.snapshot()
        val record = sessions.all().single { it.sessionId == null }
        assertNotNull(sessions.finish(record))
        sessions.stopAll("screen off")
        assertTrue(delivered.active)
        assertEquals(false, legacy.snapshot().toMap()["interrupted"])
        assertFalse(legacy.snapshot().stopped)
        assertEquals(false, sessions.snapshot().single { it["sessionId"] == null }["interrupted"])
    }

    @Test fun idleStopAllIsNotInterruptedEvenThoughTheInternalLifetimeStillExists() {
        assertFalse(invoke(null).isError)
        time.addAndGet(legacy.idleMs + 1)
        assertTrue(legacy.isActive)
        sessions.stopAll("screen off")
        assertFalse(legacy.snapshot().stopped)
        assertFalse(legacy.snapshot().interrupted)
        assertFalse(invoke(null).isError)
        assertFalse(legacy.snapshot().interrupted)
    }

    @Test fun environmentInterruptionExpiryDoesNotReviveTheOldRun() {
        assertFalse(invoke("A").isError)
        val record = task("A")
        sessions.stopAll("first receiver")
        assertTrue(record.tasks.snapshot().interrupted)
        time.addAndGet(record.tasks.stopHoldMs / 2)
        sessions.stopAll("second receiver")
        assertTrue(record.tasks.snapshot().interrupted)
        time.addAndGet(record.tasks.stopHoldMs - record.tasks.stopHoldMs / 2)
        val heldSession = sessions.snapshot().single { it["sessionId"] == "A" }
        assertEquals(true, heldSession["stopped"])
        assertEquals(false, heldSession["interrupted"])
        assertTrue(invoke("A").isError)
        assertFalse(invoke("A", "2").isError)
        assertTrue(invoke("A").isError)
        assertFalse(task("A", "2").tasks.snapshot().interrupted)
    }

    @Test fun stopAllCommitsEveryExistingOwnerBeforeAnyExternalCancellation() {
        assertFalse(invoke("A").isError); assertFalse(invoke("B").isError)
        val a = task("A"); val b = task("B")
        val aOwner = checkNotNull(a.tasks.activeOwner())
        val bOwner = checkNotNull(b.tasks.activeOwner())
        val queuedB = admit("B")
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        cancelScope = { record, _ ->
            if (record === a) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        }
        val stopping = pool.submit { sessions.stopAll("screen off") }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(a.tasks.isCurrent(aOwner))
            assertFalse(b.tasks.isCurrent(bOwner))
            assertTrue(b.tasks.isStopped())
            assertTrue(sessions.run(queuedB, PhoneToolCatalog.APPS, emptyMap()).isError)
            // This is not a permanent global stop switch, and callbacks hold no registry lock.
            assertFalse(invoke("after-batch").isError)
            release.countDown()
            stopping.get(5, TimeUnit.SECONDS)
        } finally { release.countDown() }
    }

    @Test fun stopAllDuringAnExistingCancellationCommitsStopWithoutASecondCancellation() {
        assertFalse(invoke("A").isError); assertFalse(invoke("B").isError)
        val a = task("A"); val b = task("B")
        val bOwner = checkNotNull(b.tasks.activeOwner())
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val aCancels = AtomicLong()
        cancelScope = { record, _ ->
            if (record === a) {
                aCancels.incrementAndGet()
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val first = pool.submit<Boolean> { sessions.stop(a, "first stop") }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val oldEpoch = a.tasks.admissionEpoch()
            sessions.stopAll("screen off")
            assertEquals(1L, aCancels.get())
            assertTrue(a.tasks.admissionEpoch() > oldEpoch)
            assertTrue(a.tasks.isStopped())
            assertFalse(b.tasks.isCurrent(bOwner))
            assertFalse(sessions.resume(a))
            release.countDown()
            assertTrue(first.get(5, TimeUnit.SECONDS))
            assertEquals(1L, aCancels.get())
            assertTrue(invoke("A", run = "after-stop").isError)
        } finally { release.countDown() }
    }

    @Test fun stopAllFinishesOtherClaimedCancellationsWhenOneCallbackFails() {
        assertFalse(invoke("A").isError); assertFalse(invoke("B").isError)
        val a = task("A"); val b = task("B")
        val bOwner = checkNotNull(b.tasks.activeOwner())
        val failure = IllegalStateException("cancel failure")
        val bCancels = AtomicLong()
        cancelScope = { record, _ ->
            if (record === a) throw failure
            if (record === b) bCancels.incrementAndGet()
        }
        assertSame(failure, runCatching { sessions.stopAll("screen off") }.exceptionOrNull())
        assertEquals(1L, bCancels.get())
        assertFalse(b.tasks.isCurrent(bOwner))
        assertFalse(sessions.isBusy(a))
        assertFalse(sessions.isBusy(b))
    }

    @Test fun durableMarkMustFinishBeforeAnyPreparationAndStopDuringItCannotAct() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val lookups = AtomicLong()
        lookup = { lookups.incrementAndGet() }
        journalCommit = { bytes -> entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); journalBytes = bytes; true }
        val result = pool.submit<ToolOutput> { sessions.run(admit("A"), PhoneToolCatalog.OPEN, mapOf("app" to "example.app")) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS)); assertEquals(0, lookups.get())
            sessions.stopAll("stop")
            release.countDown(); assertTrue(result.get(5, TimeUnit.SECONDS).isError)
            assertEquals(0, lookups.get()); assertEquals(0, actions.get()); assertEquals(0, journalCount())
        } finally { release.countDown() }
    }

    @Test fun launchRetirementDuringDurableMarkCannotExecuteOnTheNextLaunch() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val lookups = AtomicLong()
        lookup = { lookups.incrementAndGet() }
        journalCommit = { bytes -> entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); journalBytes = bytes; true }
        val result = pool.submit<ToolOutput> { sessions.run(admit("A"), PhoneToolCatalog.OPEN, mapOf("app" to "example.app")) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS)); sessions.retire()
            release.countDown(); assertTrue(result.get(5, TimeUnit.SECONDS).isError)
            assertEquals(0, lookups.get()); assertEquals(0, journalCount())
            assertFalse(invoke("B", tool = PhoneToolCatalog.SCREEN).isError); assertEquals(1, journalCount())
        } finally { release.countDown() }
    }

    @Test fun earlierProcessInterruptionNeverBlocksAndStaysAHintUntilAcknowledged() {
        val old = PhoneTaskJournal({ journalBytes }, { journalBytes = it; true }, "00000000-0000-4000-8000-000000000001")
        assertTrue(old.mark(old.record((PhoneTasks().begin() as PhoneTasks.Begin.Go).owner), PhoneToolCatalog.ANDROID_SHELL, "sleep"))
        assertFalse(invoke(null, tool = PhoneToolCatalog.SCREEN).isError) // The App restarted mid-call (#3621).
        assertEquals(1, journal.status()["count"]); assertEquals(2, journalCount())
        assertEquals("android_shell", (journal.status()["last"] as Map<*, *>)["tool"])
        assertTrue(journal.acknowledge(journal.status()["batchToken"] as String))
        assertEquals(0, journal.status()["count"]); assertEquals(1, journalCount()) // The live scope keeps its own record.
        assertFalse(invoke(null, tool = PhoneToolCatalog.SCREEN).isError)
    }


}
