package com.quickmsg.app.service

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
 * Lets Android's installer read the one verified update file, read-only, and nothing else.
 * Not exported: the installer gets access only through the URI grant [AppUpdates.install] attaches.
 */
class UpdateFileProvider : ContentProvider() {
    companion object {
        fun uri(context: Context): Uri = Uri.parse("content://${context.packageName}.updates/ready.apk")
    }

    override fun onCreate() = true

    private fun file(uri: Uri): File {
        val app = context ?: throw FileNotFoundException()
        if (uri.authority != "${app.packageName}.updates" || uri.path != "/ready.apk" || uri.query != null || uri.fragment != null) throw FileNotFoundException("Unknown update file")
        return File(app.filesDir, "updates/ready.apk").takeIf { it.isFile } ?: throw FileNotFoundException("No verified update")
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read only")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String { file(uri); return "application/vnd.android.package-archive" }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val file = file(uri)
        val allowed = listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val columns = (projection?.toList() ?: allowed).filter { it in allowed }
        return MatrixCursor(columns.toTypedArray()).apply {
            addRow(columns.map<String, Any> { if (it == OpenableColumns.DISPLAY_NAME) "QuickMsg-update.apk" else file.length() }.toTypedArray())
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Read only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read only")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read only")
}
