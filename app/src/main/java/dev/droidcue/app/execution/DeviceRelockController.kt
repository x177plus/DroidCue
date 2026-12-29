package dev.droidcue.app.execution

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import dev.droidcue.app.service.DeviceLockAdminReceiver

/** Thin seam so [WorkflowRelockPolicy] and WorkflowRunner relock logic stay JVM-testable. */
interface RelockController {
    fun isAdminActive(): Boolean
    fun lockNow(): Boolean
}

/** Device Admin backed relock controller; only the local scheduled workflow path may use it. */
class DeviceRelockController(context: Context) : RelockController {
    private val appContext = context.applicationContext
    private val admin = adminComponent(appContext)

    override fun isAdminActive(): Boolean = runCatching {
        val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        dpm.isAdminActive(admin)
    }.getOrDefault(false)

    override fun lockNow(): Boolean = runCatching {
        val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isAdminActive(admin)) return@runCatching false
        dpm.lockNow()
        true
    }.getOrDefault(false)

    companion object {
        fun adminComponent(context: Context): ComponentName =
            ComponentName(context.applicationContext, DeviceLockAdminReceiver::class.java)
    }
}
