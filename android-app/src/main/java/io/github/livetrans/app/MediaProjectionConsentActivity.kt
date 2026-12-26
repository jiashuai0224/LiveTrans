package io.github.livetrans.app

import android.Manifest
import android.media.projection.MediaProjectionManager
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/**
 * A transparent, short-lived activity that launches only Android's MediaProjection
 * consent dialog. The app currently underneath (for example TikTok) stays visible.
 */
internal class MediaProjectionConsentActivity : ComponentActivity() {
    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val key = intent.getStringExtra(EXTRA_API_KEY)
        if (result.resultCode == RESULT_OK && result.data != null && !key.isNullOrBlank()) {
            val service = Intent(this, SubtitleForegroundService::class.java)
                .setAction(SubtitleForegroundService.ACTION_START)
                .putExtra(SubtitleForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(SubtitleForegroundService.EXTRA_PROJECTION_DATA, result.data)
                .putExtra(SubtitleForegroundService.EXTRA_API_KEY, key)
            runCatching { ContextCompat.startForegroundService(this, service) }
                .onFailure {
                    Toast.makeText(this, "翻译服务启动失败：" + (it.message ?: "未知错误"), Toast.LENGTH_LONG).show()
                }
        } else if (result.resultCode != RESULT_OK) {
            Toast.makeText(this, "未授予系统音频采集权限", Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = intent.getStringExtra(EXTRA_API_KEY)
        if (key.isNullOrBlank()) {
            finish()
            return
        }

        // If the current app session already owns a live projection, no consent UI is needed.
        if (SubtitleForegroundService.projectionReady) {
            val service = Intent(this, SubtitleForegroundService::class.java)
                .setAction(SubtitleForegroundService.ACTION_START)
                .putExtra(SubtitleForegroundService.EXTRA_API_KEY, key)
            runCatching { ContextCompat.startForegroundService(this, service) }
                .onFailure {
                    Toast.makeText(this, "翻译服务启动失败：" + (it.message ?: "未知错误"), Toast.LENGTH_LONG).show()
                }
            finish()
            return
        }

        val audioAllowed = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val overlayAllowed = OverlayPermissionCompat.hasPermission(this)
        val listenerEnabled = Settings.Secure.getString(
            contentResolver,
            "enabled_notification_listeners"
        ).orEmpty().contains(packageName)
        if (!audioAllowed || !overlayAllowed || !listenerEnabled) {
            Toast.makeText(this, "请先在 LiveTrans 主页完成音频、悬浮窗和媒体通知权限设置", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    companion object {
        const val EXTRA_API_KEY = "livetrans_projection_api_key"
    }
}
