package io.github.livetrans.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.OutputStream

/** Writes exports into the public /storage/emulated/0/LiveTrans folders. */
object PublicTextExport {
    fun hasAccess(): Boolean =
        Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()

    fun write(context: Context, folder: String, displayName: String, writer: (OutputStream) -> Unit): String {
        require(folder == "Documents" || folder == "Logs") { "不支持的导出目录" }
        if (Build.VERSION.SDK_INT >= 30) {
            if (!Environment.isExternalStorageManager()) {
                throw IllegalStateException("请先授予 LiveTrans「所有文件访问权限」")
            }
            val directory = File(Environment.getExternalStorageDirectory(), "LiveTrans/$folder")
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("无法创建公共导出目录：" + directory.absolutePath)
            }
            if (!directory.isDirectory) {
                throw IllegalStateException("导出路径不是文件夹：" + directory.absolutePath)
            }
            File(directory, displayName).outputStream().use(writer)
        } else if (Build.VERSION.SDK_INT == 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/LiveTrans/$folder/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IllegalStateException("无法在公共存储目录创建导出文件")
            try {
                resolver.openOutputStream(uri)?.use(writer)
                    ?: throw IllegalStateException("无法写入导出文件")
                val published = resolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null)
                if (published <= 0) throw IllegalStateException("导出文件写入完成，但发布失败")
            } catch (error: Throwable) {
                resolver.delete(uri, null, null)
                throw error
            }
        } else {
            val directory = File(Environment.getExternalStorageDirectory(), "LiveTrans/$folder")
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("无法创建导出目录：" + directory.absolutePath)
            }
            File(directory, displayName).outputStream().use(writer)
        }
        return displayName
    }
}
