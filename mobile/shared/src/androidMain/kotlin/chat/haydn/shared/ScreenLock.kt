package chat.haydn.shared

import android.app.KeyguardManager
import android.content.Context
import android.os.Build

/**
 * Android 12 to 14 can't make a key that only works while the phone is unlocked if the phone has no screen lock, and erase
 * such keys when the lock is removed. Other versions can, and keep them.
 */
internal fun keysNeedScreenLock(sdk: Int) = sdk in Build.VERSION_CODES.S..Build.VERSION_CODES.UPSIDE_DOWN_CAKE

/** No account can be made or restored before the phone has one. */
fun screenLockMissing(context: Context): Boolean =
    keysNeedScreenLock(Build.VERSION.SDK_INT) && context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == false
