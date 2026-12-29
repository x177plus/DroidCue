package dev.droidcue.app

import dev.droidcue.app.execution.RelockController
import dev.droidcue.app.execution.WorkflowRelockPolicy
import dev.droidcue.app.task.ExecutionGate
import dev.droidcue.app.workflow.finishRunAfterRelease
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowRelockTest {
    private class FakeRelockController(
        private val adminActive: () -> Boolean = { true },
        private val lockNowResult: () -> Boolean = { true },
    ) : RelockController {
        var adminActiveCalls = 0
        var lockNowCalls = 0

        override fun isAdminActive(): Boolean {
            adminActiveCalls++
            return adminActive()
        }

        override fun lockNow(): Boolean {
            lockNowCalls++
            return lockNowResult()
        }
    }

    private fun plan(
        wasLocked: Boolean = true,
        allowLockedRun: Boolean = true,
        restoreLockState: Boolean = true,
        autoUnlocked: Boolean = true,
    ) = WorkflowRelockPolicy.plan(wasLocked, allowLockedRun, restoreLockState, autoUnlocked)

    @Test
    fun relockOnlyWhenAllPolicyConditionsHold() {
        val forward = plan()
        assertTrue(forward.shouldRelock)
        assertEquals("should_relock", forward.action)

        var trueCount = 0
        for (mask in 0 until 16) {
            val wasLocked = mask and 1 != 0
            val allowLockedRun = mask and 2 != 0
            val restoreLockState = mask and 4 != 0
            val autoUnlocked = mask and 8 != 0
            val result = WorkflowRelockPolicy.plan(wasLocked, allowLockedRun, restoreLockState, autoUnlocked)
            val expected = wasLocked && allowLockedRun && restoreLockState && autoUnlocked
            assertEquals("mask=$mask", expected, result.shouldRelock)
            assertEquals(if (expected) "should_relock" else "none", result.action)
            if (expected) trueCount++
        }
        assertEquals(1, trueCount)
    }

    @Test
    fun policyOffCasesNeverCallController() {
        val cases = listOf(
            plan(wasLocked = false),
            plan(allowLockedRun = false),
            plan(restoreLockState = false),
            plan(autoUnlocked = false),
        )
        cases.forEach { approved ->
            val controller = FakeRelockController()
            assertNull(WorkflowRelockPolicy.execute(approved, controller))
            assertEquals(0, controller.adminActiveCalls)
            assertEquals(0, controller.lockNowCalls)
        }
    }

    @Test
    fun adminInactiveSkipsRelockAndDoesNotCallLockNow() {
        val controller = FakeRelockController(adminActive = { false })
        val outcome = WorkflowRelockPolicy.execute(plan(), controller)
        assertNotNull(outcome)
        assertEquals("skipped_no_admin", outcome!!.decision)
        assertEquals(1, controller.adminActiveCalls)
        assertEquals(0, controller.lockNowCalls)
    }

    @Test
    fun adminActiveLocksAndReportsSuccess() {
        val controller = FakeRelockController(adminActive = { true }, lockNowResult = { true })
        val outcome = WorkflowRelockPolicy.execute(plan(), controller)
        assertNotNull(outcome)
        assertEquals("success", outcome!!.decision)
        assertTrue(outcome.summary.isNotBlank())
        assertEquals(1, controller.adminActiveCalls)
        assertEquals(1, controller.lockNowCalls)
    }

    @Test
    fun lockNowReturningFalseReportsFailedWithoutCrash() {
        val controller = FakeRelockController(adminActive = { true }, lockNowResult = { false })
        val outcome = WorkflowRelockPolicy.execute(plan(), controller)
        assertNotNull(outcome)
        assertEquals("failed", outcome!!.decision)
        assertEquals(1, controller.lockNowCalls)
    }

    @Test
    fun lockNowThrowingReportsFailedWithoutCrash() {
        val controller = FakeRelockController(
            adminActive = { true },
            lockNowResult = { throw IllegalStateException("lock rejected") },
        )
        val outcome = WorkflowRelockPolicy.execute(plan(), controller)
        assertNotNull(outcome)
        assertEquals("failed", outcome!!.decision)
        assertEquals(1, controller.lockNowCalls)
    }

    @Test
    fun adminCheckThrowingSkipsAsNoAdminWithoutCallingLockNow() {
        val controller = FakeRelockController(adminActive = { throw SecurityException("denied") })
        val outcome = WorkflowRelockPolicy.execute(plan(), controller)
        assertNotNull(outcome)
        assertEquals("skipped_no_admin", outcome!!.decision)
        assertEquals(0, controller.lockNowCalls)
    }

    @Test
    fun auditDecisionStringsMatchContract() {
        assertEquals("success", WorkflowRelockPolicy.DECISION_SUCCESS)
        assertEquals("skipped_no_admin", WorkflowRelockPolicy.DECISION_SKIPPED_NO_ADMIN)
        assertEquals("failed", WorkflowRelockPolicy.DECISION_FAILED)
        assertEquals("should_relock", WorkflowRelockPolicy.ACTION_RELOCK)
        assertEquals("none", WorkflowRelockPolicy.ACTION_NONE)
        assertFalse(WorkflowRelockPolicy.plan(false, true, true, true).shouldRelock)
    }

    @Test
    fun planRequiresVerifiedUnlockedStateAtCleanup() {
        assertFalse(
            WorkflowRelockPolicy.plan(
                wasLocked = true,
                allowLockedRun = true,
                restoreLockState = true,
                autoUnlocked = true,
                deviceUnlockedNow = false,
            ).shouldRelock
        )
    }

    @Test
    fun acceptedInjectionRelocksAfterBoundedSettleEvenIfCancelledMidWindow() = runBlocking {
        val controller = FakeRelockController(adminActive = { true }, lockNowResult = { true })
        var locked = true
        var elapsed = 0L
        var polls = 0
        val outcome = WorkflowRelockPolicy.cleanupAfterRun(
            wasLocked = true,
            allowLockedRun = true,
            restoreLockState = true,
            autoUnlockInjectionAccepted = true,
            isLocked = {
                polls++
                if (polls >= 3) locked = false
                locked
            },
            controller = controller,
            settleTimeoutMs = 500L,
            pollIntervalMs = 100L,
            elapsed = { elapsed },
            pause = { elapsed += it },
        )
        assertNotNull(outcome)
        assertEquals("success", outcome!!.decision)
        assertEquals(1, controller.lockNowCalls)
        assertTrue("must poll bounded settle before relocking: polls=$polls", polls >= 3)
        assertTrue(elapsed <= 500L)
    }

    @Test
    fun stillLockedAfterInjectionWindowDoesNotCallRelock() = runBlocking {
        val controller = FakeRelockController()
        var elapsed = 0L
        var polls = 0
        val outcome = WorkflowRelockPolicy.cleanupAfterRun(
            wasLocked = true,
            allowLockedRun = true,
            restoreLockState = true,
            autoUnlockInjectionAccepted = true,
            isLocked = {
                polls++
                true
            },
            controller = controller,
            settleTimeoutMs = 300L,
            pollIntervalMs = 100L,
            elapsed = { elapsed },
            pause = { elapsed += it },
        )
        assertNull(outcome)
        assertEquals(0, controller.adminActiveCalls)
        assertEquals(0, controller.lockNowCalls)
        assertTrue("settle loop must stay bounded: elapsed=$elapsed polls=$polls", elapsed <= 300L && polls <= 6)
    }

    @Test
    fun userUnlockedDeviceWithoutOurInjectionIsNeverRelocked() = runBlocking {
        val controller = FakeRelockController()
        // Device is unlocked (e.g. the user unlocked it themselves) but no injection was accepted by
        // this run: the cleanup must not mistake it for our automatic unlock.
        val outcome = WorkflowRelockPolicy.cleanupAfterRun(
            wasLocked = true,
            allowLockedRun = true,
            restoreLockState = true,
            autoUnlockInjectionAccepted = false,
            isLocked = { false },
            controller = controller,
        )
        assertNull(outcome)
        assertEquals(0, controller.adminActiveCalls)
        assertEquals(0, controller.lockNowCalls)
    }

    @Test
    fun restoreLockStateOffStillNeverRelocksAcceptedInjection() = runBlocking {
        val controller = FakeRelockController()
        val outcome = WorkflowRelockPolicy.cleanupAfterRun(
            wasLocked = true,
            allowLockedRun = true,
            restoreLockState = false,
            autoUnlockInjectionAccepted = true,
            isLocked = { false },
            controller = controller,
        )
        assertNull(outcome)
        assertEquals(0, controller.lockNowCalls)
    }

    @Test
    fun finishRunAfterReleaseOrdersRelockThenReleaseThenCallbacksAndGateListener() = runBlocking {
        val gate = ExecutionGate()
        assertTrue(gate.tryAcquire("run:r1"))
        val events = mutableListOf<String>()
        gate.onReleased = {
            assertFalse("gate must already be free when listener runs", gate.isHeld())
            events += "drain-listener"
        }
        finishRunAfterRelease(
            relock = {
                // B4: relock + audit happen while this run still owns the execution gate.
                assertTrue(gate.isHeld())
                events += "relock"
            },
            releaseGate = { afterRelease ->
                events += "release"
                gate.release("run:r1", afterRelease)
            },
            onFinished = {
                assertFalse(gate.isHeld())
                events += "finished"
            },
            onRunFinalized = {
                assertFalse(gate.isHeld())
                events += "drain"
            },
        )
        assertEquals(listOf("relock", "release", "finished", "drain-listener", "drain"), events)
        assertFalse(gate.isHeld())
    }

    @Test
    fun executionGateNotifiesUnifiedListenerOnlyForMatchingOwnerRelease() {
        val gate = ExecutionGate()
        val events = mutableListOf<String>()
        gate.onReleased = { owner -> events += "released:$owner" }
        assertTrue(gate.tryAcquire("owner-a"))
        gate.release("owner-b")
        assertTrue(gate.isHeld())
        assertTrue(events.isEmpty())
        gate.release("owner-a")
        assertFalse(gate.isHeld())
        assertEquals(listOf("released:owner-a"), events)
        // Releasing when already free never re-notifies.
        gate.release("owner-a")
        assertEquals(listOf("released:owner-a"), events)
    }

    @Test
    fun finishRunAfterReleaseSwallowsHookFailuresButStillReleasesAndNotifies() = runBlocking {
        val gate = ExecutionGate()
        assertTrue(gate.tryAcquire("run:r2"))
        var finished = false
        finishRunAfterRelease(
            relock = { throw IllegalStateException("relock failed") },
            releaseGate = { gate.release("run:r2", it) },
            onFinished = null,
            onRunFinalized = null,
        )
        assertFalse(gate.isHeld())

        assertTrue(gate.tryAcquire("run:r3"))
        var drained = false
        gate.onReleased = { drained = true }
        finishRunAfterRelease(
            relock = {},
            releaseGate = { after -> gate.release("run:r3", after) },
            onFinished = {
                finished = true
                throw IllegalStateException("observer failed")
            },
            onRunFinalized = {
                drained = true
                throw IllegalStateException("drain failed")
            },
        )
        assertFalse(gate.isHeld())
        assertTrue(finished)
        assertTrue(drained)
    }
}
