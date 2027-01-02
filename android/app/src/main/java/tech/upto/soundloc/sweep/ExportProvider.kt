package tech.upto.soundloc.sweep

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/** Shares exported zips (cacheDir/exports) read-only with the app the user picks.  No library needed. */
class ExportProvider : ContentProvider() {
    companion object {
        fun uri(ctx: android.content.Context, f: File): Uri = Uri.parse("content://${ctx.packageName}.exports/${Uri.encode(f.name)}")
    }
    private fun file(uri: Uri): File {
        val dir = File(context!!.cacheDir, "exports")
        val f = File(dir, uri.lastPathSegment ?: "")
        require(f.canonicalPath.startsWith(dir.canonicalPath + File.separator)) { "outside exports" }
        return f
    }
    override fun onCreate() = true
    override fun getType(uri: Uri) = "application/zip"
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r") { "read only" }
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val f = file(uri); val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(cols, 1).apply { addRow(cols.map { if (it == OpenableColumns.SIZE) f.length() else f.name }.toTypedArray()) }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}
