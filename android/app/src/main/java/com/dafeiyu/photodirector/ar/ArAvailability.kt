package com.dafeiyu.photodirector.ar

import android.app.Activity
import com.google.ar.core.ArCoreApk
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException

/**
 * ARCore 可选性检查。产品口径是 AR Optional：
 * 不支持的设备不能阻塞 CAMERA2_ONLY，只把原因写进 status。
 */
object ArAvailability {

    sealed class Result {
        object Installed : Result()
        object InstallRequested : Result()
        data class Unsupported(val reason: String) : Result()
    }

    fun check(activity: Activity, userRequestedInstall: Boolean): Result {
        val availability = ArCoreApk.getInstance().checkAvailability(activity)
        return when (availability) {
            ArCoreApk.Availability.SUPPORTED_INSTALLED -> Result.Installed

            ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD,
            ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED -> {
                try {
                    val status = ArCoreApk.getInstance().requestInstall(activity, userRequestedInstall)
                    if (status == ArCoreApk.InstallStatus.INSTALLED) {
                        Result.Installed
                    } else {
                        Result.InstallRequested
                    }
                } catch (e: UnavailableDeviceNotCompatibleException) {
                    Result.Unsupported("设备不兼容 ARCore: ${e.message}")
                } catch (e: UnavailableUserDeclinedInstallationException) {
                    Result.Unsupported("用户拒绝安装 ARCore")
                } catch (e: Exception) {
                    Result.Unsupported("ARCore 安装检查失败: ${e.message}")
                }
            }

            ArCoreApk.Availability.UNKNOWN_CHECKING -> Result.Unsupported("ARCore 可用性检查中")
            ArCoreApk.Availability.UNKNOWN_TIMED_OUT -> Result.Unsupported("ARCore 可用性检查超时")
            else -> Result.Unsupported("设备不支持 ARCore（$availability）")
        }
    }

    fun describe(activity: Activity): String {
        return try {
            ArCoreApk.getInstance().checkAvailability(activity).toString()
        } catch (e: Exception) {
            "checkAvailability failed: ${e.message}"
        }
    }
}
