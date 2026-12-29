package dev.droidcue.app.service

import android.app.admin.DeviceAdminReceiver

/**
 * Device Admin receiver exposing only the [android.app.admin.DeviceAdminReceiver] force-lock
 * policy (`res/xml/device_admin.xml`), used by the local scheduled WorkflowRunner to relock the
 * device after a run that auto-unlocked the lock screen.
 */
class DeviceLockAdminReceiver : DeviceAdminReceiver()
