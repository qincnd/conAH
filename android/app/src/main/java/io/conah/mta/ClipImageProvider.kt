package io.conah.mta

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * 零第三方依赖的文件与剪贴板图片 ContentProvider：
 *  - 为同步到本机的剪贴板图片提供 `content://io.conah.mta.clipprovider/img/<name>`，
 *    写入系统 ClipboardManager 后微信/备忘录/浏览器等任意应用均可直接粘贴图片。
 *  - 同时为分享纯文本生成的临时 `.txt` 文件提供安全的 content:// URI。
 */
class ClipImageProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "io.conah.mta.clipprovider"
        private const val CACHE_DIR_NAME = "clip_cache"

        fun cacheDir(context: Context): File =
            File(context.filesDir, CACHE_DIR_NAME).apply { if (!exists()) mkdirs() }

        fun uriForFile(fileName: String): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("img")
                .appendPath(fileName)
                .build()
    }

    override fun onCreate(): Boolean = true

    private fun resolveFile(uri: Uri): File? {
        val ctx = context ?: return null
        val segs = uri.pathSegments
        if (segs.size != 2 || segs[0] != "img") return null
        val name = segs[1]
        if (name.contains("/") || name.contains("..") || name.isBlank()) return null
        val f = File(cacheDir(ctx), name)
        return if (f.exists() && f.isFile) f else null
    }

    override fun getType(uri: Uri): String? {
        val name = uri.lastPathSegment?.lowercase() ?: return null
        return when {
            name.endsWith(".png") -> "image/png"
            name.endsWith(".jpg") || name.endsWith(".jpeg") -> "image/jpeg"
            name.endsWith(".webp") -> "image/webp"
            name.endsWith(".txt") -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only provider")
        val f = resolveFile(uri) ?: throw FileNotFoundException("Not found: $uri")
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val f = resolveFile(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { i ->
            when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> f.name
                OpenableColumns.SIZE -> f.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
