package dev.droidcue.app

import dev.droidcue.app.data.Trigger
import dev.droidcue.app.data.WorkflowDefinition
import dev.droidcue.app.workflow.ScheduledMaintenance
import dev.droidcue.app.workflow.ScheduledRetryCredential
import dev.droidcue.app.workflow.ScheduledRetryPersistence
import dev.droidcue.app.workflow.ScheduledRetryPolicy
import dev.droidcue.app.workflow.ScheduledRetryStore
import dev.droidcue.app.workflow.ScheduledRunCoordinator
import dev.droidcue.app.workflow.ScheduledTriggerInstance
import dev.droidcue.app.workflow.ScheduledTriggerPersistence
import dev.droidcue.app.workflow.ScheduledTriggerReadResult
import dev.droidcue.app.workflow.ScheduledTriggerStore
import dev.droidcue.app.workflow.WorkflowMissedRunPolicy
import dev.droidcue.app.workflow.WorkflowMissedRunPolicy.Action
import dev.droidcue.app.workflow.WorkflowMissedRunPolicy.ScheduleRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class WorkflowMissedRunTest {
    private class InMemoryTriggerPersistence : ScheduledTriggerPersistence {
        val data = mutableMapOf<String, ScheduledTriggerInstance>()
        val corruptIds = mutableSetOf<String>()
        override fun read(workflowId: String): ScheduledTriggerReadResult =
            if (workflowId in corruptIds) ScheduledTriggerReadResult.Corrupt
            else data[workflowId]?.let { ScheduledTriggerReadResult.Found(it) }
                ?: ScheduledTriggerReadResult.Missing
        override fun write(instance: ScheduledTriggerInstance) {
            corruptIds.remove(instance.workflowId)
            data[instance.workflowId] = instance
        }
        override fun remove(workflowId: String) {
            corruptIds.remove(workflowId)
            data.remove(workflowId)
        }
        override fun snapshot(): Map<String, ScheduledTriggerInstance> = data.toMap()
    }

    private fun localTime(year: Int, month0: Int, day: Int, hour: Int, minute: Int = 0): Long =
        Calendar.getInstance().apply {
            clear()
            set(year, month0, day, hour, minute, 0)
        }.timeInMillis

    private fun workflow(
        id: String = "wf_1",
        name: String = "每日签到",
        trigger: Trigger = Trigger(type = "schedule", kind = "daily", time = "08:00"),
        version: Int = 1,
        updatedAt: Long = 1_000L,
        enabled: Boolean = true,
    ): WorkflowDefinition = WorkflowDefinition(
        id = id,
        name = name,
        version = version,
        enabled = enabled,
        trigger = trigger,
        updatedAt = updatedAt,
    )

    private class DeterministicTokens {
        var counter = 0
        fun next(): String = "trg_${++counter}"
    }

    private fun storeWithTokens(
        tokens: DeterministicTokens,
        persistence: ScheduledTriggerPersistence = InMemoryTriggerPersistence(),
    ): ScheduledTriggerStore = ScheduledTriggerStore(persistence) { tokens.next() }

    private fun instanceOf(store: ScheduledTriggerStore, workflowId: String): ScheduledTriggerInstance? =
        (store.read(workflowId) as? ScheduledTriggerReadResult.Found)?.instance

    private val grace = WorkflowMissedRunPolicy.GRACE_MS
    private val daily = Trigger(type = "schedule", kind = "daily", time = "08:00")
    private val workdays = Trigger(type = "schedule", kind = "workdays", time = "08:00")

    @Test
    fun withinGraceIsNotMissed() {
        val scheduledAt = localTime(2026, 0, 15, 8)
        val now = scheduledAt + grace - 1
        assertFalse(WorkflowMissedRunPolicy.isMissed(daily, scheduledAt, now))
        val decision = WorkflowMissedRunPolicy.decide(daily, scheduledAt, now)
        assertFalse(decision.missed)
        assertEquals(Action.NONE, decision.action)
        assertNull(decision.nextTriggerAt)
        assertEquals(scheduledAt, decision.scheduledAt)
    }

    @Test
    fun graceBoundaryIsNotMissed() {
        val scheduledAt = localTime(2026, 0, 15, 8)
        assertFalse(WorkflowMissedRunPolicy.isMissed(daily, scheduledAt, scheduledAt + grace))
    }

    @Test
    fun beyondGraceIsMissed() {
        val scheduledAt = localTime(2026, 0, 15, 8)
        val now = scheduledAt + grace + 1
        assertTrue(WorkflowMissedRunPolicy.isMissed(daily, scheduledAt, now))
        val decision = WorkflowMissedRunPolicy.decide(daily, scheduledAt, now)
        assertTrue(decision.missed)
        assertEquals(Action.RESCHEDULE, decision.action)
    }

    @Test
    fun missingScheduledAtIsNeverMissed() {
        val now = localTime(2026, 0, 15, 12)
        assertFalse(WorkflowMissedRunPolicy.isMissed(daily, null, now))
        val decision = WorkflowMissedRunPolicy.decide(daily, null, now)
        assertFalse(decision.missed)
        assertEquals(Action.NONE, decision.action)
        assertNull(decision.scheduledAt)
    }

    @Test
    fun nonScheduleTriggerIsNeverMissed() {
        val now = localTime(2026, 0, 15, 12)
        val none = Trigger(type = "none", kind = "once", atMillis = now - 60 * 60_000L)
        assertFalse(WorkflowMissedRunPolicy.isMissed(none, now - 60 * 60_000L, now))
        assertFalse(WorkflowMissedRunPolicy.decide(none, now - 60 * 60_000L, now).missed)
    }

    @Test
    fun onceMissedExpiresAndClearsPlan() {
        val original = localTime(2026, 0, 15, 8)
        val trigger = Trigger(type = "schedule", kind = "once", atMillis = original)
        val now = original + grace + 1
        val decision = WorkflowMissedRunPolicy.decide(trigger, original, now)
        assertTrue(decision.missed)
        assertEquals(Action.EXPIRE_ONCE, decision.action)
        assertNull(decision.nextTriggerAt)
        assertEquals(original, decision.scheduledAt)
    }

    @Test
    fun dailyMissedReschedulesNextFutureAndKeepsOriginalTime() {
        val original = localTime(2026, 0, 15, 8)
        val now = localTime(2026, 0, 15, 9)
        val decision = WorkflowMissedRunPolicy.decide(daily, original, now)
        assertTrue(decision.missed)
        assertEquals(Action.RESCHEDULE, decision.action)
        assertEquals(original, decision.scheduledAt)
        assertEquals(localTime(2026, 0, 16, 8), decision.nextTriggerAt)

        val content = WorkflowMissedRunPolicy.notificationContent("wf_daily", "每日签到", decision.scheduledAt!!)
        assertTrue(content.text.contains("每日签到"))
        assertTrue(content.text.contains(WorkflowMissedRunPolicy.formatScheduledAt(original)))
        assertTrue(content.text.contains("01-15 08:00"))
    }

    @Test
    fun workdaysMissedReschedulesToNextWorkday() {
        val fridayMorning = localTime(2026, 0, 16, 8)
        val fridayNine = localTime(2026, 0, 16, 9)
        assertEquals(Calendar.FRIDAY, Calendar.getInstance().apply { timeInMillis = fridayNine }.get(Calendar.DAY_OF_WEEK))
        val decision = WorkflowMissedRunPolicy.decide(workdays, fridayMorning, fridayNine)
        assertTrue(decision.missed)
        assertEquals(Action.RESCHEDULE, decision.action)
        assertEquals(fridayMorning, decision.scheduledAt)
        assertEquals(localTime(2026, 0, 19, 8), decision.nextTriggerAt)
    }

    @Test
    fun intervalMissedReschedulesFromNow() {
        val original = localTime(2026, 0, 15, 8)
        val now = localTime(2026, 0, 15, 8, 30)
        val trigger = Trigger(type = "schedule", kind = "interval", intervalMinutes = 30)
        val decision = WorkflowMissedRunPolicy.decide(trigger, original, now)
        assertTrue(decision.missed)
        assertEquals(Action.RESCHEDULE, decision.action)
        assertEquals(original, decision.scheduledAt)
        assertEquals(now + 30 * 60_000L, decision.nextTriggerAt)
    }

    @Test
    fun claimedMissedRunIsNotNotifiedTwice() {
        val tokens = DeterministicTokens()
        val store = storeWithTokens(tokens)
        val wf = workflow()
        val original = localTime(2026, 0, 15, 8)
        val instance = store.newInstance(wf, original)
        store.record(instance)

        // 宽限内不认领、不改写实例。
        assertNull(store.claimMissed(wf, original + grace))
        assertEquals(original, instanceOf(store, wf.id)?.scheduledAt)

        val now = original + grace + 1
        val first = store.claimMissed(wf, now)
        assertNotNull(first)
        assertTrue(first!!.decision.missed)
        assertNotNull("recurring missed run must advance to the next instance", first.next)
        assertEquals(instance.token, first.instance.token)
        assertNotEquals(instance.token, first.next!!.token)
        assertEquals(localTime(2026, 0, 16, 8), instanceOf(store, wf.id)?.scheduledAt)
        assertNull("same missed run must not be claimed twice", store.claimMissed(wf, now))
    }

    @Test
    fun missedOnceIsClaimedAndCleared() {
        val tokens = DeterministicTokens()
        val store = storeWithTokens(tokens)
        val original = localTime(2026, 0, 15, 8)
        val trigger = Trigger(type = "schedule", kind = "once", atMillis = original)
        val wf = workflow(id = "wf_once", trigger = trigger)
        store.record(store.newInstance(wf, original))
        val now = original + grace + 1
        val decision = store.claimMissed(wf, now)
        assertNotNull(decision)
        assertEquals(Action.EXPIRE_ONCE, decision!!.decision.action)
        assertNull(decision.next)
        assertNull(instanceOf(store, wf.id))
        assertNull(store.claimMissed(wf, now))
    }

    @Test
    fun missingMarkerIsNotClaimed() {
        val store = storeWithTokens(DeterministicTokens())
        assertNull(store.claimMissed(workflow(), localTime(2026, 0, 15, 12)))
    }

    @Test
    fun recordOverwritesAndClearRemovesMarker() {
        val store = storeWithTokens(DeterministicTokens())
        val wf = workflow()
        val first = store.newInstance(wf, localTime(2026, 0, 15, 8))
        val second = store.newInstance(wf, localTime(2026, 0, 16, 8))
        store.record(first)
        store.record(second)
        assertEquals(second, instanceOf(store, wf.id))
        store.clear(wf.id)
        assertNull(instanceOf(store, wf.id))
    }

    @Test
    fun clearAllMissingDropsDeletedWorkflows() {
        val store = storeWithTokens(DeterministicTokens())
        val wfKeep = workflow(id = "wf_keep")
        val wfDeleted = workflow(id = "wf_deleted")
        store.record(store.newInstance(wfKeep, 100L))
        store.record(store.newInstance(wfDeleted, 200L))
        store.clearAllMissing(setOf("wf_keep"))
        assertEquals(setOf("wf_keep"), store.snapshot().keys)
    }

    @Test
    fun retryRouteNeverEntersMissedBranch() {
        assertEquals(
            ScheduleRoute.SCHEDULED,
            WorkflowMissedRunPolicy.resolveRoute(WorkflowMissedRunPolicy.ACTION_RUN_WORKFLOW, false),
        )
        assertEquals(
            ScheduleRoute.MISSED_RETRY,
            WorkflowMissedRunPolicy.resolveRoute(WorkflowMissedRunPolicy.ACTION_MISSED_RETRY, false),
        )
        assertEquals(
            ScheduleRoute.MISSED_RETRY,
            WorkflowMissedRunPolicy.resolveRoute(WorkflowMissedRunPolicy.ACTION_MISSED_RETRY, true),
        )
        assertEquals(
            ScheduleRoute.MISSED_RETRY,
            WorkflowMissedRunPolicy.resolveRoute(WorkflowMissedRunPolicy.ACTION_RUN_WORKFLOW, true),
        )
        assertEquals(
            ScheduleRoute.IGNORE,
            WorkflowMissedRunPolicy.resolveRoute("android.intent.action.BOOT_COMPLETED", false),
        )
    }

    @Test
    fun missedNotificationContentAndIds() {
        val scheduledAt = localTime(2026, 0, 15, 8)
        val content = WorkflowMissedRunPolicy.notificationContent("wf_a", "每日签到", scheduledAt)
        assertEquals("DroidCue · 定时流程未执行", content.title)
        assertTrue(content.text.contains("每日签到"))
        assertTrue(content.text.contains("01-15 08:00"))
        assertTrue(content.text.contains("漏跑"))
        assertTrue(content.text.contains("未自动执行"))
        assertTrue(content.text.contains("立即执行"))
        assertEquals(WorkflowMissedRunPolicy.notificationId("wf_a"), content.id)
        assertTrue(content.id >= WorkflowMissedRunPolicy.NOTIFICATION_ID_BASE)

        val ids = (1..20).map { WorkflowMissedRunPolicy.notificationId("wf_$it") }
        assertEquals(ids.size, ids.toSet().size)
        assertNotEquals(WorkflowMissedRunPolicy.notificationId("wf_a"), WorkflowMissedRunPolicy.notificationId("wf_b"))
        assertEquals(WorkflowMissedRunPolicy.notificationId("wf_a"), WorkflowMissedRunPolicy.notificationId("wf_a"))
    }

    @Test
    fun unifiedNotExecutedNotificationCarriesExplicitReason() {
        val scheduledAt = localTime(2026, 0, 15, 8)
        val missed = WorkflowMissedRunPolicy.notificationContent("wf_a", "每日签到", scheduledAt)
        val busy = WorkflowMissedRunPolicy.notificationContent(
            "wf_a", "每日签到", scheduledAt, WorkflowMissedRunPolicy.REASON_BUSY,
        )
        val locked = WorkflowMissedRunPolicy.notificationContent(
            "wf_a", "每日签到", scheduledAt, WorkflowMissedRunPolicy.REASON_LOCKED,
        )
        assertEquals("DroidCue · 定时流程未执行", busy.title)
        assertEquals("DroidCue · 定时流程未执行", locked.title)
        assertEquals(missed.id, busy.id)
        assertEquals(missed.id, locked.id)
        assertTrue(busy.text.contains("当前有其他任务正在执行"))
        assertTrue(locked.text.contains("锁屏时自动解锁"))
        assertTrue(busy.text.contains("每日签到"))
        assertTrue(busy.text.contains("01-15 08:00"))
        assertTrue(busy.text.contains("立即执行"))
    }

    // ---- B1/B2: trigger instances, periodic inspection idempotency, atomic consumption ----

    @Test
    fun intervalPeriodicInspectionNeverPushesBackScheduledTime() {
        val tokens = DeterministicTokens()
        val store = storeWithTokens(tokens)
        val coordinator = ScheduledRunCoordinator(store)
        val trigger = Trigger(type = "schedule", kind = "interval", intervalMinutes = 60)
        val wf = workflow(trigger = trigger)
        val ten = localTime(2026, 0, 15, 10)
        val first = coordinator.planReschedule(wf, ten, full = true) as ScheduledMaintenance.Replanned
        val original = first.instance
        assertEquals(ten + 60 * 60_000L, original.scheduledAt)

        // 15/30/45/59 分钟巡检均保留原实例与原定时间（不会推迟到 11:15/11:30…）。
        for (minutes in listOf(15, 30, 45, 59)) {
            val action = coordinator.planReschedule(wf, ten + minutes * 60_000L, full = false)
            assertTrue(action is ScheduledMaintenance.Keep)
            val keep = action as ScheduledMaintenance.Keep
            assertFalse(keep.rearm)
            assertEquals(original.scheduledAt, keep.instance.scheduledAt)
            assertEquals(original.token, keep.instance.token)
        }
        // 到点后仍在宽限内也保留原实例，由正常广播消费。
        val withinGrace = coordinator.planReschedule(wf, original.scheduledAt + 60_000L, full = false)
        assertTrue(withinGrace is ScheduledMaintenance.Keep)
        assertEquals(original.token, (withinGrace as ScheduledMaintenance.Keep).instance.token)

        // 超过宽限才认领漏跑并生成新代次。
        val lateNow = original.scheduledAt + grace + 1
        val missed = coordinator.planReschedule(wf, lateNow, full = false) as ScheduledMaintenance.Missed
        assertTrue(missed.consumption.decision.missed)
        assertNotNull(missed.consumption.next)
        assertNotEquals(original.token, missed.consumption.next!!.token)
        assertEquals(lateNow + 60 * 60_000L, missed.consumption.next!!.scheduledAt)
    }

    @Test
    fun onceWithinGraceIsNotClearedByPeriodicOrFullReschedule() {
        val tokens = DeterministicTokens()
        val store = storeWithTokens(tokens)
        val coordinator = ScheduledRunCoordinator(store)
        val at = localTime(2026, 0, 15, 10)
        val wf = workflow(trigger = Trigger(type = "schedule", kind = "once", atMillis = at))
        val planned = coordinator.planReschedule(wf, at - 60 * 60_000L, full = true) as ScheduledMaintenance.Replanned

        val periodic = coordinator.planReschedule(wf, at + 3 * 60_000L, full = false)
        assertTrue(periodic is ScheduledMaintenance.Keep)
        assertEquals(planned.instance.token, (periodic as ScheduledMaintenance.Keep).instance.token)
        val full = coordinator.planReschedule(wf, at + 3 * 60_000L, full = true)
        assertTrue(full is ScheduledMaintenance.Keep)
        assertTrue((full as ScheduledMaintenance.Keep).rearm)
        assertEquals(planned.instance.token, full.instance.token)
        assertEquals(at, instanceOf(store, wf.id)?.scheduledAt)

        val missed = coordinator.planReschedule(wf, at + grace + 1, full = false) as ScheduledMaintenance.Missed
        assertEquals(Action.EXPIRE_ONCE, missed.consumption.decision.action)
        assertNull(missed.consumption.next)
        assertNull(instanceOf(store, wf.id))
    }

    @Test
    fun lateBroadcastAfterWorkerClaimedMissedRunIsIgnored() {
        val tokens = DeterministicTokens()
        val store = storeWithTokens(tokens)
        val coordinator = ScheduledRunCoordinator(store)
        val wf = workflow(trigger = Trigger(type = "schedule", kind = "daily", time = "08:00"))
        val original = localTime(2026, 0, 15, 8)
        val planned = coordinator.planReschedule(wf, original - 60 * 60_000L, full = true) as ScheduledMaintenance.Replanned

        // Worker/Boot claims missed first and advances to next day's new token.
        val lateNow = original + 10 * 60_000L
        val missed = coordinator.planReschedule(wf, lateNow, full = false) as ScheduledMaintenance.Missed
        val next = missed.consumption.next!!
        assertEquals(localTime(2026, 0, 16, 8), next.scheduledAt)

        // Delivered old alarm broadcast arrives afterwards: old token/scheduledAt no longer matches.
        assertNull(coordinator.consumeFire(wf, original, planned.instance.token, lateNow))
        assertNull(store.claimMissed(wf, lateNow))
    }

    @Test
    fun broadcastConsumptionIsAtomicAndSingleUse() {
        val tokens = DeterministicTokens()
        val store = storeWithTokens(tokens)
        val coordinator = ScheduledRunCoordinator(store)
        val wf = workflow(trigger = Trigger(type = "schedule", kind = "daily", time = "08:00"))
        val original = localTime(2026, 0, 15, 8)
        val planned = coordinator.planReschedule(wf, original - 60 * 60_000L, full = true) as ScheduledMaintenance.Replanned
        val dueNow = original + 30_000L

        // Broadcast without matching token is ignored (legacy/old format).
        assertNull(coordinator.consumeFire(wf, original, null, dueNow))
        assertNull(coordinator.consumeFire(wf, original, "wrong_token", dueNow))
        assertEquals(planned.instance.token, instanceOf(store, wf.id)?.token)

        val first = coordinator.consumeFire(wf, original, planned.instance.token, dueNow)
        assertNotNull(first)
        assertFalse(first!!.decision.missed)
        assertNotNull(first.next)
        assertNotEquals(planned.instance.token, first.next!!.token)

        // Re-delivered broadcast for the consumed instance is ignored.
        assertNull(coordinator.consumeFire(wf, original, planned.instance.token, dueNow))
        assertEquals(first.next!!.token, instanceOf(store, wf.id)?.token)
    }

    @Test
    fun rescheduleAndCancelInvalidateOldBroadcast() {
        val tokens = DeterministicTokens()
        val store = storeWithTokens(tokens)
        val coordinator = ScheduledRunCoordinator(store)
        val original = localTime(2026, 0, 15, 8)
        val wf = workflow(trigger = Trigger(type = "schedule", kind = "daily", time = "08:00"))
        val planned = coordinator.planReschedule(wf, original - 60 * 60_000L, full = true) as ScheduledMaintenance.Replanned

        // Config change -> new instance/new token; old broadcast ignored.
        val edited = wf.copy(version = 2, updatedAt = 2_000L)
        store.clear(wf.id)
        val replanned = coordinator.planReschedule(edited, original - 30 * 60_000L, full = true) as ScheduledMaintenance.Replanned
        assertNotEquals(planned.instance.token, replanned.instance.token)
        assertNull(coordinator.consumeFire(edited, original, planned.instance.token, original + 1000L))

        // Cancel removes the instance; broadcast ignored.
        store.clear(edited.id)
        assertNull(coordinator.consumeFire(edited, original, replanned.instance.token, original + 1000L))
    }

    @Test
    fun periodicInspectionDoesNotOverwriteNewerWorkflowDefinition() {
        val tokens = DeterministicTokens()
        val store = storeWithTokens(tokens)
        val coordinator = ScheduledRunCoordinator(store)
        val original = localTime(2026, 0, 15, 8)
        val wf = workflow(trigger = Trigger(type = "schedule", kind = "once", atMillis = original))
        val planned = coordinator.planReschedule(wf, original - 60 * 60_000L, full = true) as ScheduledMaintenance.Replanned

        // User edits the same workflow (new version/updatedAt) after the plan was loaded.
        val edited = wf.copy(version = 2, updatedAt = 2_000L)
        val periodic = coordinator.planReschedule(edited, original + grace + 1, full = false)
        assertTrue(periodic is ScheduledMaintenance.Keep)
        assertFalse((periodic as ScheduledMaintenance.Keep).rearm)
        // Worker must not overwrite/claim the stale instance against the newer definition.
        assertEquals(planned.instance.token, instanceOf(store, wf.id)?.token)
        assertNull(store.claimMissed(edited, original + grace + 1))
        assertNull(coordinator.consumeFire(edited, planned.instance.scheduledAt, planned.instance.token, original + 1000L))
        // Full reschedule replaces the stale instance with one bound to the newer definition.
        val fresh = coordinator.planReschedule(edited, original - 60 * 60_000L, full = true) as ScheduledMaintenance.Replanned
        assertNotEquals(planned.instance.token, fresh.instance.token)
        assertEquals(edited.version, instanceOf(store, wf.id)?.workflowVersion)
        assertNotNull(coordinator.consumeFire(edited, fresh.instance.scheduledAt, fresh.instance.token, original + 1000L))
        assertNull(coordinator.consumeFire(edited, planned.instance.scheduledAt, planned.instance.token, original + 1000L))
    }

    // M-2: corrupt recurring trigger payload follows the same missed/grace decision as Found.
    @Test
    fun corruptDailyPlanWithinGraceRepairsOriginalScheduledTime() {
        val tokens = DeterministicTokens()
        val persistence = InMemoryTriggerPersistence()
        val store = storeWithTokens(tokens, persistence)
        val coordinator = ScheduledRunCoordinator(store)
        val wf = workflow(trigger = daily)
        val scheduledAt = localTime(2026, 0, 15, 8)
        persistence.corruptIds += wf.id
        val now = scheduledAt + 2 * 60_000L
        val action = coordinator.planReschedule(wf, now, full = false)
        assertTrue("within grace must repair original time: $action", action is ScheduledMaintenance.Replanned)
        val repaired = (action as ScheduledMaintenance.Replanned).instance
        assertEquals("daily grace must keep today's original scheduled time", scheduledAt, repaired.scheduledAt)
        val stored = instanceOf(store, wf.id) ?: error("repaired instance must be persisted")
        assertEquals(scheduledAt, stored.scheduledAt)
        assertEquals(repaired.token, stored.token)
        assertTrue(stored.matchesWorkflow(wf))
        val keep = coordinator.planReschedule(wf, now + 60_000L, full = false)
        assertTrue("patrol inside grace must keep repaired instance: $keep", keep is ScheduledMaintenance.Keep)
        assertEquals(repaired.token, (keep as ScheduledMaintenance.Keep).instance.token)
    }

    @Test
    fun corruptDailyPlanBeyondGraceClaimsMissedAndAdvanceNext() {
        val tokens = DeterministicTokens()
        val persistence = InMemoryTriggerPersistence()
        val store = storeWithTokens(tokens, persistence)
        val coordinator = ScheduledRunCoordinator(store)
        val wf = workflow(trigger = daily)
        val scheduledAt = localTime(2026, 0, 15, 8)
        persistence.corruptIds += wf.id
        val now = scheduledAt + grace + 60_000L
        val action = coordinator.planReschedule(wf, now, full = false)
        assertTrue("beyond grace must claim missed: $action", action is ScheduledMaintenance.Missed)
        val missed = (action as ScheduledMaintenance.Missed).consumption
        assertTrue(missed.decision.missed)
        assertEquals(scheduledAt, missed.decision.scheduledAt)
        assertEquals(scheduledAt, missed.instance.scheduledAt)
        assertEquals(Action.RESCHEDULE, missed.decision.action)
        val next = missed.next ?: error("recurring missed must persist next instance")
        assertEquals(localTime(2026, 0, 16, 8), next.scheduledAt)
        assertEquals(next, instanceOf(store, wf.id))
        assertTrue(missed.instance.token.isNotBlank())
        assertNotEquals(next.token, missed.instance.token)
        val after = coordinator.planReschedule(wf, now, full = false)
        assertTrue("after missed claim next instance is kept: $after", after is ScheduledMaintenance.Keep)
    }

    @Test
    fun corruptWorkdaysPlanHandlesWeekdayGraceMissedAndWeekendFresh() {
        val tokens = DeterministicTokens()
        val wf = workflow(trigger = workdays)
        // 2026-01-15 is a Thursday; 2026-01-17 is a Saturday.
        val thursdayAt = localTime(2026, 0, 15, 8)
        val weekDay = Calendar.getInstance().apply { timeInMillis = thursdayAt }.get(Calendar.DAY_OF_WEEK)
        assertEquals("test date must be a weekday", Calendar.THURSDAY, weekDay)
        run {
            val persistence = InMemoryTriggerPersistence().apply { corruptIds += wf.id }
            val store = storeWithTokens(tokens, persistence)
            val coordinator = ScheduledRunCoordinator(store)
            val action = coordinator.planReschedule(wf, thursdayAt + 2 * 60_000L, full = false)
            assertTrue("workday within grace must repair original time: $action", action is ScheduledMaintenance.Replanned)
            assertEquals(thursdayAt, (action as ScheduledMaintenance.Replanned).instance.scheduledAt)
            assertEquals(thursdayAt, instanceOf(store, wf.id)?.scheduledAt)
        }
        run {
            val persistence = InMemoryTriggerPersistence().apply { corruptIds += wf.id }
            val store = storeWithTokens(tokens, persistence)
            val coordinator = ScheduledRunCoordinator(store)
            val action = coordinator.planReschedule(wf, thursdayAt + grace + 60_000L, full = false)
            assertTrue("workday beyond grace must claim missed: $action", action is ScheduledMaintenance.Missed)
            val missed = (action as ScheduledMaintenance.Missed).consumption
            assertEquals(thursdayAt, missed.decision.scheduledAt)
            val next = missed.next ?: error("workdays missed must advance")
            assertEquals(localTime(2026, 0, 16, 8), next.scheduledAt)
            assertEquals(next, instanceOf(store, wf.id))
        }
        run {
            val persistence = InMemoryTriggerPersistence().apply { corruptIds += wf.id }
            val store = storeWithTokens(tokens, persistence)
            val coordinator = ScheduledRunCoordinator(store)
            val saturdayNow = localTime(2026, 0, 17, 9)
            val action = coordinator.planReschedule(wf, saturdayNow, full = true)
            assertTrue("weekend corrupt plan must not fabricate a missed workday: $action",
                action is ScheduledMaintenance.Replanned)
            assertEquals(localTime(2026, 0, 19, 8), (action as ScheduledMaintenance.Replanned).instance.scheduledAt)
            assertEquals(localTime(2026, 0, 19, 8), instanceOf(store, wf.id)?.scheduledAt)
        }
    }

    @Test
    fun corruptDailyPlanUpdatedAfterTodaySlotSchedulesFreshWithoutFalseMissed() {
        val scheduledAt = localTime(2026, 0, 15, 8)
        // Workflow saved/enabled at 08:01, after today's 08:00 slot: the persisted plan would
        // have been tomorrow 08:00, so today's slot cannot be claimed as grace or missed.
        val wf = workflow(trigger = daily, updatedAt = scheduledAt + 60_000L)
        run {
            val persistence = InMemoryTriggerPersistence().apply { corruptIds += wf.id }
            val store = storeWithTokens(DeterministicTokens(), persistence)
            val coordinator = ScheduledRunCoordinator(store)
            val nowInsideGrace = scheduledAt + 2 * 60_000L
            val action = coordinator.planReschedule(wf, nowInsideGrace, full = false)
            assertTrue("saved-after-slot within grace must schedule fresh: $action",
                action is ScheduledMaintenance.Replanned)
            val fresh = (action as ScheduledMaintenance.Replanned).instance
            assertEquals(localTime(2026, 0, 16, 8), fresh.scheduledAt)
            assertTrue(fresh.matchesWorkflow(wf))
            assertEquals(fresh, instanceOf(store, wf.id))
        }
        run {
            val persistence = InMemoryTriggerPersistence().apply { corruptIds += wf.id }
            val store = storeWithTokens(DeterministicTokens(), persistence)
            val coordinator = ScheduledRunCoordinator(store)
            val nowBeyondGrace = scheduledAt + grace + 60_000L
            val action = coordinator.planReschedule(wf, nowBeyondGrace, full = false)
            assertTrue("saved-after-slot beyond grace must not fabricate missed: $action",
                action is ScheduledMaintenance.Replanned)
            val fresh = (action as ScheduledMaintenance.Replanned).instance
            assertEquals(localTime(2026, 0, 16, 8), fresh.scheduledAt)
            assertEquals(fresh, instanceOf(store, wf.id))
        }
    }

    @Test
    fun corruptDailyAndWorkdaysPlanUpdatedAtSlotSchedulesFreshWithoutFalseMissed() {
        val scheduledAt = localTime(2026, 0, 15, 8)
        val wfDaily = workflow(id = "wf_daily_at_slot", trigger = daily, updatedAt = scheduledAt)
        for (now in listOf(scheduledAt + 2 * 60_000L, scheduledAt + grace + 60_000L)) {
            val persistence = InMemoryTriggerPersistence().apply { corruptIds += wfDaily.id }
            val store = storeWithTokens(DeterministicTokens(), persistence)
            val coordinator = ScheduledRunCoordinator(store)
            val action = coordinator.planReschedule(wfDaily, now, full = false)
            assertTrue("daily updatedAt == slot must schedule fresh at $now: $action",
                action is ScheduledMaintenance.Replanned)
            val fresh = (action as ScheduledMaintenance.Replanned).instance
            assertEquals(localTime(2026, 0, 16, 8), fresh.scheduledAt)
            assertTrue(fresh.matchesWorkflow(wfDaily))
            assertEquals(fresh, instanceOf(store, wfDaily.id))
        }
        val wfWorkdays = workflow(id = "wf_workdays_at_slot", trigger = workdays, updatedAt = scheduledAt)
        for (now in listOf(scheduledAt + 2 * 60_000L, scheduledAt + grace + 60_000L)) {
            val persistence = InMemoryTriggerPersistence().apply { corruptIds += wfWorkdays.id }
            val store = storeWithTokens(DeterministicTokens(), persistence)
            val coordinator = ScheduledRunCoordinator(store)
            val action = coordinator.planReschedule(wfWorkdays, now, full = false)
            assertTrue("workdays updatedAt == slot must schedule fresh at $now: $action",
                action is ScheduledMaintenance.Replanned)
            val fresh = (action as ScheduledMaintenance.Replanned).instance
            assertEquals(localTime(2026, 0, 16, 8), fresh.scheduledAt)
            assertTrue(fresh.matchesWorkflow(wfWorkdays))
            assertEquals(fresh, instanceOf(store, wfWorkdays.id))
        }
    }

    @Test
    fun corruptWorkdaysPlanAcrossWeekendDoesNotFabricateMissedRun() {
        val sundayAt = localTime(2026, 0, 18, 10)
        val mondaySlot = localTime(2026, 0, 19, 8)
        assertEquals(Calendar.SUNDAY, Calendar.getInstance().apply { timeInMillis = sundayAt }
            .get(Calendar.DAY_OF_WEEK))
        assertEquals(Calendar.MONDAY, Calendar.getInstance().apply { timeInMillis = mondaySlot }
            .get(Calendar.DAY_OF_WEEK))
        // Saved Sunday 10:00: Friday's workday slot is older than the definition, and the next
        // real schedule is Monday 08:00.
        val wf = workflow(trigger = workdays, updatedAt = sundayAt)
        run {
            val persistence = InMemoryTriggerPersistence().apply { corruptIds += wf.id }
            val store = storeWithTokens(DeterministicTokens(), persistence)
            val coordinator = ScheduledRunCoordinator(store)
            val action = coordinator.planReschedule(wf, sundayAt + 2 * 60_000L, full = false)
            assertTrue("weekend corrupt workdays must schedule fresh, not missed: $action",
                action is ScheduledMaintenance.Replanned)
            assertEquals(mondaySlot, (action as ScheduledMaintenance.Replanned).instance.scheduledAt)
            assertEquals(mondaySlot, instanceOf(store, wf.id)?.scheduledAt)
        }
        run {
            val persistence = InMemoryTriggerPersistence().apply { corruptIds += wf.id }
            val store = storeWithTokens(DeterministicTokens(), persistence)
            val coordinator = ScheduledRunCoordinator(store)
            val action = coordinator.planReschedule(wf, mondaySlot - 10 * 60_000L, full = false)
            assertTrue("Monday before slot must schedule fresh without missed: $action",
                action is ScheduledMaintenance.Replanned)
            assertEquals(mondaySlot, (action as ScheduledMaintenance.Replanned).instance.scheduledAt)
        }
        run {
            val persistence = InMemoryTriggerPersistence().apply { corruptIds += wf.id }
            val store = storeWithTokens(DeterministicTokens(), persistence)
            val coordinator = ScheduledRunCoordinator(store)
            val action = coordinator.planReschedule(wf, mondaySlot + 2 * 60_000L, full = false)
            assertTrue("Monday grace after Sunday save keeps Monday slot: $action",
                action is ScheduledMaintenance.Replanned)
            assertEquals(mondaySlot, (action as ScheduledMaintenance.Replanned).instance.scheduledAt)
        }
        run {
            val persistence = InMemoryTriggerPersistence().apply { corruptIds += wf.id }
            val store = storeWithTokens(DeterministicTokens(), persistence)
            val coordinator = ScheduledRunCoordinator(store)
            val action = coordinator.planReschedule(wf, mondaySlot + grace + 60_000L, full = false)
            assertTrue("Monday missed after Sunday save is real: $action",
                action is ScheduledMaintenance.Missed)
            val missed = (action as ScheduledMaintenance.Missed).consumption
            assertEquals(mondaySlot, missed.instance.scheduledAt)
            assertEquals(localTime(2026, 0, 20, 8), missed.next?.scheduledAt)
        }
        run {
            // Saved Monday 09:00 after Monday's slot: next real schedule is Tuesday 08:00.
            val mondayAfterSlot = workflow(trigger = workdays, updatedAt = mondaySlot + 60 * 60_000L)
            val persistence = InMemoryTriggerPersistence().apply { corruptIds += mondayAfterSlot.id }
            val store = storeWithTokens(DeterministicTokens(), persistence)
            val coordinator = ScheduledRunCoordinator(store)
            val action = coordinator.planReschedule(
                mondayAfterSlot, mondaySlot + grace + 60_000L, full = false,
            )
            assertTrue("Monday saved after slot must schedule fresh: $action",
                action is ScheduledMaintenance.Replanned)
            assertEquals(
                localTime(2026, 0, 20, 8),
                (action as ScheduledMaintenance.Replanned).instance.scheduledAt,
            )
        }
    }

    @Test
    fun corruptIntervalPlanSchedulesFreshIntervalFromNowWithoutFalseMissed() {
        val tokens = DeterministicTokens()
        val persistence = InMemoryTriggerPersistence()
        val store = storeWithTokens(tokens, persistence)
        val coordinator = ScheduledRunCoordinator(store)
        val wf = workflow(trigger = Trigger(type = "schedule", kind = "interval", intervalMinutes = 60))
        val now = localTime(2026, 0, 15, 10, 2)
        persistence.corruptIds += wf.id
        val action = coordinator.planReschedule(wf, now, full = false)
        assertTrue("interval has no config anchor: must schedule fresh: $action",
            action is ScheduledMaintenance.Replanned)
        val fresh = (action as ScheduledMaintenance.Replanned).instance
        assertEquals(now + 60 * 60_000L, fresh.scheduledAt)
        assertEquals(fresh, instanceOf(store, wf.id))
    }

    // ---- H1/L3: one-time retry credential binding and notification tag isolation ----

    @Test
    fun retryCredentialBindsWorkflowVersionTriggerInstanceAndOnceAutoDisable() {
        val original = localTime(2026, 0, 15, 8)
        val dailyOnce = workflow(trigger = Trigger(type = "schedule", kind = "daily", time = "08:00"))
        val cred = ScheduledRetryCredential(
            workflowId = dailyOnce.id,
            workflowName = dailyOnce.name,
            scheduledAt = original,
            triggerToken = "trg_1",
            workflowVersion = dailyOnce.version,
            workflowUpdatedAt = dailyOnce.updatedAt,
            kind = ScheduledRetryPolicy.KIND_MISSED,
            autoDisabledOnce = false,
        )
        assertTrue(ScheduledRetryPolicy.matchesIntent(cred, original, "trg_1", dailyOnce.version, ScheduledRetryPolicy.KIND_MISSED))
        assertFalse(ScheduledRetryPolicy.matchesIntent(cred, original, "trg_other", dailyOnce.version, ScheduledRetryPolicy.KIND_MISSED))
        assertFalse(ScheduledRetryPolicy.matchesIntent(cred, original, "trg_1", dailyOnce.version + 1, ScheduledRetryPolicy.KIND_MISSED))
        assertFalse(ScheduledRetryPolicy.matchesIntent(cred, original, "trg_1", dailyOnce.version, ScheduledRetryPolicy.KIND_CONSTRAINT))
        assertTrue(ScheduledRetryPolicy.matchesWorkflow(cred, dailyOnce))
        // Edit / manual disable updates version or updatedAt -> invalid.
        assertFalse(ScheduledRetryPolicy.matchesWorkflow(cred, dailyOnce.copy(version = 2)))
        assertFalse(ScheduledRetryPolicy.matchesWorkflow(cred, dailyOnce.copy(updatedAt = 2_000L)))
        assertFalse(ScheduledRetryPolicy.matchesWorkflow(cred, dailyOnce.copy(enabled = false)))
        assertFalse(ScheduledRetryPolicy.matchesWorkflow(cred, null))

        // Once auto-disabled (same version/updatedAt, enabled=false) remains retryable only with the
        // autoDisabledOnce flag and matching one-shot trigger time.
        val onceTrigger = Trigger(type = "schedule", kind = "once", atMillis = original)
        val onceCred = cred.copy(workflowId = "wf_once", autoDisabledOnce = true)
        val autoDisabled = workflow(id = "wf_once", trigger = onceTrigger, enabled = false)
        assertTrue(ScheduledRetryPolicy.matchesWorkflow(onceCred, autoDisabled))
        assertFalse(ScheduledRetryPolicy.matchesWorkflow(onceCred.copy(autoDisabledOnce = false), autoDisabled))
        assertFalse(ScheduledRetryPolicy.matchesWorkflow(onceCred, autoDisabled.copy(trigger = dailyOnce.trigger)))
        assertFalse(ScheduledRetryPolicy.matchesWorkflow(onceCred, autoDisabled.copy(trigger = onceTrigger.copy(atMillis = original + 60_000L))))
    }

    @Test
    fun retryStoreConsumesOnceAndBusyCanRestoreWithoutOverwritingNewerCredential() {
        val data = mutableMapOf<String, ScheduledRetryCredential>()
        val persistence = object : ScheduledRetryPersistence {
            override fun read(workflowId: String): ScheduledRetryCredential? = data[workflowId]
            override fun write(credential: ScheduledRetryCredential) {
                data[credential.workflowId] = credential
            }
            override fun remove(workflowId: String) {
                data.remove(workflowId)
            }
            override fun snapshot(): Map<String, ScheduledRetryCredential> = data.toMap()
        }
        val store = ScheduledRetryStore(persistence)
        val cred = ScheduledRetryCredential(
            workflowId = "wf_retry",
            workflowName = "流程",
            scheduledAt = 1_000L,
            triggerToken = "token_1",
            workflowVersion = 1,
            workflowUpdatedAt = 100L,
            kind = ScheduledRetryPolicy.KIND_CONSTRAINT,
        )
        store.record(cred)
        // One-time consume: second click/claim cannot consume again.
        assertEquals(cred, store.consume("wf_retry", "token_1"))
        assertNull(store.consume("wf_retry", "token_1"))
        assertNull(store.get("wf_retry"))
        // Busy restore works while no newer credential exists.
        assertTrue(store.restore(cred))
        assertEquals(cred, store.get("wf_retry"))
        // A newer notification credential must never be overwritten by an old Busy restore.
        val newer = cred.copy(triggerToken = "token_2", scheduledAt = 2_000L)
        store.record(newer)
        assertFalse(store.restore(cred))
        assertEquals(newer, store.get("wf_retry"))
    }

    @Test
    fun notificationTagIsolatesWorkflowIdsEvenWhenHashedIdCollides() {
        val first = "wf_000000ec97fa"
        val second = "wf_000001160a33"
        // L3 regression example: these two valid ids hash to the same notification id, so isolation
        // relies on the per-workflow string tag.
        assertEquals(WorkflowMissedRunPolicy.notificationId(first), WorkflowMissedRunPolicy.notificationId(second))
        assertNotEquals(WorkflowMissedRunPolicy.notificationTag(first), WorkflowMissedRunPolicy.notificationTag(second))
        assertEquals(first, WorkflowMissedRunPolicy.notificationTag(first))
    }
}
