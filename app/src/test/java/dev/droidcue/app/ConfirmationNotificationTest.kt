package dev.droidcue.app

import dev.droidcue.app.service.NotificationHelper
import dev.droidcue.app.task.ConfirmationRequest
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ConfirmationNotificationTest {
    @Test
    fun confirmationNotificationNeverLaunchesTheApp() {
        val context = RuntimeEnvironment.getApplication()
        val request = ConfirmationRequest(
            title = "DroidCue 需要确认",
            targetApp = "com.example.game",
            action = "点击「立即更新」",
            objectText = "立即更新",
            riskLabel = "需确认",
            riskNote = "测试",
        )
        val notification = NotificationHelper.confirmationNotification(context, request)
        assertNull(notification.contentIntent)
        assertNull(notification.fullScreenIntent)
        assertNull(notification.deleteIntent)
        assertNull(notification.actions)
    }
}
