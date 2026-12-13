package io.github.livetrans.app

import android.content.Context
import android.provider.Settings
import android.app.AppOpsManager
import android.os.Build
import android.os.Process
import android.util.Log

/**
 * Single source of truth for overlay permission checks.
 * This version records both Android permission APIs in the app-exportable diagnostic log.
 */
object OverlayPermissionCompat {
    private const val TAG = "LiveTransOverlay"

    fun hasPermission(context: Context): Boolean {
        val packageName = context.packageName
        val uid = Process.myUid()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            val message = "Overlay check package=$packageName uid=$uid sdk=${Build.VERSION.SDK_INT} preM=true result=true"
            Log.i(TAG, message)
            DiagnosticLogger.info(context, "OverlayPermission", message)
            return true
        }

        val settingsAllowed = runCatching { Settings.canDrawOverlays(context) }
            .onFailure {
                Log.w(TAG, "Settings.canDrawOverlays threw", it)
                DiagnosticLogger.warn(
                    context,
                    "OverlayPermission",
                    "Settings.canDrawOverlays threw package=$packageName uid=$uid",
                    it,
                )
            }
            .getOrDefault(false)

        if (settingsAllowed) {
            val message = "Overlay check package=$packageName uid=$uid sdk=${Build.VERSION.SDK_INT} settingsCanDrawOverlays=true appOp=not_queried result=true"
            Log.i(TAG, message)
            DiagnosticLogger.info(context, "OverlayPermission", message)
            return true
        }

        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                uid,
                packageName,
            )
            val modeName = when (mode) {
                AppOpsManager.MODE_ALLOWED -> "allowed"
                AppOpsManager.MODE_IGNORED -> "ignored"
                AppOpsManager.MODE_ERRORED -> "errored"
                AppOpsManager.MODE_DEFAULT -> "default"
                else -> "unknown"
            }
            val allowed = mode == AppOpsManager.MODE_ALLOWED
            val message = "Overlay check package=$packageName uid=$uid sdk=${Build.VERSION.SDK_INT} settingsCanDrawOverlays=false appOpMode=$mode($modeName) appOpAllowed=$allowed result=$allowed"
            Log.i(TAG, message)
            DiagnosticLogger.info(context, "OverlayPermission", message)
            allowed
        } catch (error: Throwable) {
            Log.w(TAG, "Unable to verify overlay AppOp", error)
            DiagnosticLogger.error(
                context,
                "OverlayPermission",
                "AppOps check failed package=$packageName uid=$uid sdk=${Build.VERSION.SDK_INT}",
                error,
            )
            false
        }
    }
}
