package com.dafeiyu.photodirector.ar

import android.app.Activity
import android.content.Context
import com.google.ar.core.ArCoreApk
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException

/**
 * ARCore 可选性检查（对应复审 F12）。
 *
 * 区分：检查中 / 可安装 / 已安装 / 用户拒绝 / 设备不支持 / 安装检查失败。
 * 产品口径是 AR Optional：任何不可用都只降级到 CAMERA2_ONLY，不阻断基础相机。
 */
object ArAvailability {

    sealed class Result {
        data class Installed(val availability: String) : Result()
        data class InstallRequested(val reason: String) : Result()
        data class Checking(val reason: String) : Result()
        data class Unsupported(val reason: String, val availability: String) : Result()
    }

    /**
     * @param userRequestedInstall true 时允许弹安装/更新界面；自动检查传 false。
     */
    fun check(activity: Activity, userRequestedInstall: Boolean): Result {
        val availability = try {
            ArCoreApk.getInstance().checkAvailability(activity)
        } catch (e: Exception) {
            return Result.Unsupported("checkAvailability 失败: ${e.message}", "ERROR")
        }
        return when (availability) {
            ArCoreApk.Availability.SUPPORTED_INSTALLED -> Result.Installed(availability.name)

            ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD,
            ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED -> {
                try {
                    val status = ArCoreApk.getInstance().requestInstall(activity, userRequestedInstall)
                    if (status == ArCoreApk.InstallStatus.INSTALLED) {
                        Result.Installed(availability.name)
                    } else {
                        Result.InstallRequested("ARCore 需要安装/更新（$availability）")
                    }
                } catch (e: UnavailableDeviceNotCompatibleException) {
                    Result.Unsupported("设备不兼容 ARCore: ${e.message}", availability.name)
                } catch (e: UnavailableUserDeclinedInstallationException) {
                    Result.Unsupported("用户拒绝安装 ARCore", availability.name)
                } catch (e: Exception) {
                    Result.Unsupported("ARCore 安装检查失败: ${e.message}", availability.name)
                }
            }

            ArCoreApk.Availability.UNKNOWN_CHECKING ->
                Result.Checking("ARCore 可用性检查中")

            ArCoreApk.Availability.UNKNOWN_TIMED_OUT ->
                Result.Unsupported("ARCore 可用性检查超时", availability.name)

            else ->
                Result.Unsupported("设备不支持 ARCore（$availability）", availability.name)
        }
    }

    fun describe(context: Context): String = try {
        ArCoreApk.getInstance().checkAvailability(context).toString()
    } catch (e: Exception) {
        "checkAvailability failed: ${e.message}"
    }
}
