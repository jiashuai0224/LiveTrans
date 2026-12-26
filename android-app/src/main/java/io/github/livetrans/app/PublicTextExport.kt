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
    fun write(context: Context, folder: String, displayName: String, writer: (OutputStream) -> Unit): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "LiveTrans/$folder/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Files.getContentUri("external"), values)
                ?: throw IllegalStateException("无法创建导出文件")
            try {
                resolver.openOutputStream(uri)?.use(writer)
                    ?: throw IllegalStateException("无法写入导出文件")
                resolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null)
            } catch (error: Throwable) {
                resolver.delete(uri, null, null)
                throw error
            }
        } else {
            val directory = File(Environment.getExternalStorageDirectory(), "LiveTrans/$folder")
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("无法创建导出目录：${directory.absolutePath}")
            }
            File(directory, displayName).outputStream().use(writer)
        }
        return displayName
    }
}
