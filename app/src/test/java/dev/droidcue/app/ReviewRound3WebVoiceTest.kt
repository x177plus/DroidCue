package dev.droidcue.app

import dev.droidcue.app.task.ConfirmationRequest
import dev.droidcue.app.task.LiveEntryPolicy
import dev.droidcue.app.task.LiveSessionAdmission
import dev.droidcue.app.task.LiveSessionReservation
import dev.droidcue.app.voice.VoiceConfirmationBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 3 pure policy tests for web/voice confirmation identity binding and lease ownership.
 */
class ReviewRound3WebVoiceTest {
    @Test
    fun liveReservationLeaseGenerationIgnoresStaleReleaseAndRejectsDictationConflict() {
        val reservation = LiveSessionReservation()
        val first = reservation.tryAcquire(LiveSessionReservation.Kind.DICTATION)
        assertTrue(first is LiveSessionReservation.AcquireResult.Acquired)
        val firstLease = (first as LiveSessionReservation.AcquireResult.Acquired).lease

        // Another executor cannot take the microphone/execution slot while dictation owns it.
        val conflict = reservation.tryAcquire(LiveSessionReservation.Kind.WEB_LIVE)
        assertTrue(conflict is LiveSessionReservation.AcquireResult.Conflict)
        assertEquals(LiveSessionReservation.Kind.DICTATION, (conflict as LiveSessionReservation.AcquireResult.Conflict).owner)

        val admission = LiveSessionAdmission(reservation)
        val rejected = admission.tryAcquire(LiveSessionReservation.Kind.PHONE_LIVE) { null }
        assertTrue(rejected is LiveSessionAdmission.Result.Rejected)
        assertTrue((rejected as LiveSessionAdmission.Result.Rejected).message.contains("听写"))

        // Admission precheck reports realtime ownership for dictation and stays clear otherwise.
        assertNotNull(LiveEntryPolicy.conflictForDictation(realtimeActive = true, webLiveActive = false, phoneLive = false))
        assertNotNull(LiveEntryPolicy.conflictForDictation(realtimeActive = false, webLiveActive = true, phoneLive = false))
        assertNotNull(LiveEntryPolicy.conflictForDictation(realtimeActive = false, webLiveActive = false, phoneLive = true))
        assertNull(LiveEntryPolicy.conflictForDictation(realtimeActive = false, webLiveActive = false, phoneLive = false))

        assertTrue(reservation.release(firstLease))
        val second = reservation.tryAcquire(LiveSessionReservation.Kind.DICTATION)
        assertTrue(second is LiveSessionReservation.AcquireResult.Acquired)
        val secondLease = (second as LiveSessionReservation.AcquireResult.Acquired).lease
        assertTrue(secondLease.generation > firstLease.generation)

        // Cleanup from the old session must not release the newer reservation.
        assertFalse(reservation.release(firstLease))
        assertFalse(reservation.release(firstLease.kind, firstLease.generation))
        assertTrue(reservation.isHeldBy(LiveSessionReservation.Kind.DICTATION))
        assertTrue(reservation.release(secondLease))
        assertFalse(reservation.isHeld())
    }

    @Test
    fun voiceConfirmationBindingKeepsUtteranceStartCaptureForFinalOnlyEngine() {
        val binding = VoiceConfirmationBinding()
        val requestA = VoiceConfirmationBinding.Binding("ci-a", "req-a", "sess-a")
        val requestB = VoiceConfirmationBinding.Binding("ci-b", "req-b", "sess-b")

        // System engine: listening-start binds A even when no partial is emitted; a replacement B
        // that appears before the final must not be adopted.
        binding.beginLiveUtterance(requestA)
        binding.onLivePartial(requestB)
        assertEquals(requestA, binding.consumeLiveFinal())

        // No pending at utterance start: a request that appears mid-utterance is never adopted,
        // and the final resolves to null (approval fails) rather than using B.
        binding.beginLiveUtterance(null)
        binding.onLivePartial(requestB)
        assertNull(binding.consumeLiveFinal())

        // Binding is consumed per utterance: the next utterance captures the pending request anew.
        binding.onLivePartial(requestB)
        assertEquals(requestB, binding.consumeLiveFinal())
        assertNull(binding.consumeLiveFinal())

        // Clearing (stop command / cancellation) lets the next utterance bind a new request.
        binding.beginLiveUtterance(requestA)
        binding.clearLive()
        binding.onLivePartial(requestB)
        assertEquals(requestB, binding.consumeLiveFinal())

        // Offline continuous engine: first partial of an utterance binds the pending request.
        binding.onLivePartial(requestA)
        binding.onLivePartial(requestB)
        assertEquals(requestA, binding.consumeLiveFinal())
    }

    @Test
    fun voiceConfirmationBindingConfirmModeNeverLazyCapturesLaterRequest() {
        val binding = VoiceConfirmationBinding()
        val requestA = VoiceConfirmationBinding.Binding("ci-a", "", "")
        val requestB = VoiceConfirmationBinding.Binding("ci-b", "", "")

        binding.beginConfirm(requestA)
        binding.onConfirmPartial()
        assertEquals(requestA, binding.consumeConfirmFinal())

        // Started with no captured instance: partials must not adopt a later pending request and
        // the final has no binding to approve with.
        binding.beginConfirm(null)
        binding.onConfirmPartial()
        assertNull(binding.consumeConfirmFinal())

        binding.beginConfirm(requestB)
        binding.clearConfirm()
        assertNull(binding.consumeConfirmFinal())
    }

    @Test
    fun voiceConfirmationBindingOfExtractsOnlyNonBlankInstanceIds() {
        assertNull(VoiceConfirmationBinding.of(null))
        val blank = ConfirmationRequest(
            title = "t",
            targetApp = "app",
            action = "点击",
            objectText = "按钮",
            riskLabel = "操作",
            riskNote = "note",
            instanceId = "",
        )
        assertNull(VoiceConfirmationBinding.of(blank))
        val bound = ConfirmationRequest(
            title = "t",
            targetApp = "app",
            action = "点击",
            objectText = "按钮",
            riskLabel = "操作",
            riskNote = "note",
            requestId = "req-1",
            sessionId = "sess-1",
            instanceId = "ci-1",
        )
        assertEquals(
            VoiceConfirmationBinding.Binding("ci-1", "req-1", "sess-1"),
            VoiceConfirmationBinding.of(bound),
        )
    }
}
