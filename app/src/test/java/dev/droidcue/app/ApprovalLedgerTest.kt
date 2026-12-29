package dev.droidcue.app

import dev.droidcue.app.agent.ApprovalLedger
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalLedgerTest {
    @Test
    fun failedApprovedActionCanBeRetriedWithoutSecondApproval() {
        val ledger = ApprovalLedger()
        assertFalse(ledger.isApproved("tap|com.app|点击「发送消息」|"))
        ledger.approve("tap|com.app|点击「发送消息」|")
        assertTrue(ledger.isApproved("tap|com.app|点击「发送消息」|"))
        // Failure leaves the grant in place for an immediate retry.
        assertTrue(ledger.isApproved("tap|com.app|点击「发送消息」|"))
    }

    @Test
    fun successfulActionConsumesGrantAndOtherActionDoesNotMatch() {
        val ledger = ApprovalLedger()
        ledger.approve("tap|com.app|点击「发送消息」|")
        assertFalse(ledger.isApproved("tap|com.app|点击「删除」|"))
        ledger.markSucceeded("tap|com.app|点击「发送消息」|")
        assertFalse(ledger.isApproved("tap|com.app|点击「发送消息」|"))
    }
}
