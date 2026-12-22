package io.github.warleysr.dechainer.data

import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.IBinder
import android.os.IInterface
import com.rosan.dhizuku.api.Dhizuku
import io.github.warleysr.dechainer.DechainerApplication
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import timber.log.Timber

/** Shared admin component + [DevicePolicyManager] handle, supporting native Device Owner and Dhizuku. */
object DeviceAdmin {
    private val appContext: Context
        get() = DechainerApplication.getInstance()

    val nativeComponent: ComponentName = ComponentName(
        DechainerApplication.getInstance(), DechainerDeviceAdminReceiver::class.java
    )

    @Volatile
    private var originalService: IInterface? = null

    @Volatile
    private var isServiceWrapped: Boolean = false

    private val rawPolicyManager: DevicePolicyManager
        get() = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    val isNativeDeviceOwner: Boolean
        get() = runCatching { rawPolicyManager.isDeviceOwnerApp(appContext.packageName) }
            .getOrDefault(false)

    fun isDhizukuAvailable(): Boolean =
        runCatching { Dhizuku.init(appContext) }.getOrDefault(false)

    fun isDhizukuGranted(): Boolean =
        isDhizukuAvailable() && runCatching { Dhizuku.isPermissionGranted() }.getOrDefault(false)

    fun isUsingDhizuku(): Boolean = !isNativeDeviceOwner && isDhizukuGranted()

    fun hasDeviceOwnerPrivileges(): Boolean = isNativeDeviceOwner || isDhizukuGranted()

    val component: ComponentName
        get() = if (isUsingDhizuku()) {
            runCatching { Dhizuku.getOwnerComponent() }.getOrNull() ?: nativeComponent
        } else {
            nativeComponent
        }

    val policyManager: DevicePolicyManager
        get() {
            val dpm = rawPolicyManager
            if (isUsingDhizuku()) {
                ensureDhizukuWrapped(dpm)
            } else {
                ensureNativeRestored(dpm)
            }
            return dpm
        }

    @Synchronized
    @SuppressLint("PrivateApi")
    private fun ensureDhizukuWrapped(dpm: DevicePolicyManager) {
        if (isServiceWrapped) return
        try {
            val field = dpm.javaClass.getDeclaredField("mService").apply { isAccessible = true }
            val current = field.get(dpm) as IInterface
            if (originalService == null) {
                originalService = current
            }
            val wrappedBinder = Dhizuku.binderWrapper(originalService!!.asBinder())
            val stubClass = Class.forName("android.app.admin.IDevicePolicyManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val proxiedService = asInterface.invoke(null, wrappedBinder)
            field.set(dpm, proxiedService)
            isServiceWrapped = true
        } catch (e: Throwable) {
            Timber.e(e, "Failed to wrap DevicePolicyManager with Dhizuku")
        }
    }

    @Synchronized
    @SuppressLint("PrivateApi")
    private fun ensureNativeRestored(dpm: DevicePolicyManager) {
        if (!isServiceWrapped) return
        val orig = originalService ?: return
        try {
            val field = dpm.javaClass.getDeclaredField("mService").apply { isAccessible = true }
            field.set(dpm, orig)
            isServiceWrapped = false
        } catch (e: Throwable) {
            Timber.e(e, "Failed to restore native DevicePolicyManager")
        }
    }

    /** Whether Android has [pkg] suspended; [ifUnreadable] when it can't be read. */
    fun isPackageSuspended(pkg: String, ifUnreadable: Boolean = false): Boolean = try {
        policyManager.isPackageSuspended(component, pkg)
    } catch (_: Exception) {
        ifUnreadable
    }
}
