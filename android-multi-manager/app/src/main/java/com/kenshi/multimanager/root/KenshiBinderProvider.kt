package com.kenshi.multimanager.root

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

/**
 * Receives the live Display IBinder directly from UID-1000 RootDisplayDaemon via ContentResolver.call(),
 * unlocking zero-copy GPU Surface handoff for 30-60 FPS hardware TextureView rendering.
 */
class KenshiBinderProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val out = Bundle()
        val callingUid = Binder.getCallingUid()
        if (callingUid != 0 && callingUid != 1000 && callingUid != Process.myUid()) {
            out.putBoolean("ok", false)
            return out
        }
        if (method == "register_daemon") {
            val binder = extras?.getBinder("binder")
            if (binder != null && binder.isBinderAlive) {
                DisplaySurfaceBridge.setDaemonBinder(binder)
                out.putBoolean("ok", true)
                return out
            }
        }
        out.putBoolean("ok", false)
        return out
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
