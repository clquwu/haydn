package chat.haydn.app

import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File

/**
 * Only in test builds: makes the app fail on purpose, with things in the error that no report may hold.
 *
 *     am broadcast -n chat.haydn.app/.CrashTest --es kind code
 */
class CrashTest : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getStringExtra("kind")) {
            "code" -> Handler(Looper.getMainLooper()).post { error(SECRETS) }
            "background" -> Thread { throw java.io.IOException(SECRETS, IllegalArgumentException(SECRETS)) }.start()
            "memory" -> Thread { val all = ArrayList<ByteArray>(); while (true) all += ByteArray(8 * 1024 * 1024) }.start()
            "native" -> android.system.Os.kill(android.os.Process.myPid(), android.system.OsConstants.SIGSEGV)
            "freeze" -> Handler(Looper.getMainLooper()).post { SystemClock.sleep(40_000) }
            "every-start" -> flag(context).createNewFile()
            "no-more" -> flag(context).delete()
        }
    }

    companion object {
        const val SECRETS = "Alice, 4f1c2ab39d4c5e6f7a8b9c0d1e2f3a4b, relay.example.org, abandon ability able about"
        internal fun flag(context: Context) = File(context.noBackupFilesDir, "crash-at-every-start")
    }
}

/** Android starts this with the app. A moment later, so that it fails like a broken screen would. */
class CrashAtStart : ContentProvider() {
    override fun onCreate(): Boolean {
        if (CrashTest.flag(context!!).exists()) Handler(Looper.getMainLooper()).postDelayed({ error(CrashTest.SECRETS) }, 1_500)
        return true
    }
    override fun query(uri: Uri, what: Array<String>?, where: String?, args: Array<String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, where: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<String>?) = 0
}
