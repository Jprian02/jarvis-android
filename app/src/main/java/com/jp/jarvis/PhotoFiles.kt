package com.jp.jarvis

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/** Lets the camera app save its photo into Jarvis's private cache. Not exported: each photo is granted one at a time. */
class PhotoFiles : ContentProvider() {
    companion object {
        fun uri(ctx: Context, f: File): Uri = Uri.parse("content://${ctx.packageName}.files/${f.relativeTo(ctx.cacheDir).path}")
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val cache = context!!.cacheDir.canonicalFile
        val f = File(cache, uri.path.orEmpty()).canonicalFile
        if (!f.path.startsWith(cache.path + File.separator)) throw FileNotFoundException(uri.toString())
        f.parentFile?.mkdirs()
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
    }

    override fun onCreate() = true
    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): android.database.Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
