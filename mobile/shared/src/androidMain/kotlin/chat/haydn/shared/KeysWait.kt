package chat.haydn.shared

import android.security.keystore.UserNotAuthenticatedException
import java.io.IOException

/**
 * True if the keys are all still on the phone, but Android doesn't open them now. None of Haydn's keys asks for a fingerprint, so
 * Android says "not authenticated" for one reason only: the phone wasn't unlocked in a way that opens keys. On Android 12 to 14 this
 * happens on an unlocked phone too. Many phones unlock with a face that Android doesn't count as safe, and then the keys stay closed
 * until the next PIN or fingerprint.
 */
internal fun Throwable.saysKeysWait(notAuthenticated: (Throwable) -> Boolean = { it is UserNotAuthenticatedException }): Boolean =
    causes().any { notAuthenticated(it) || it.message == PHONE_LOCKED }

/** A full disk, for example. The account is as it was, and opening it works again once that is over. */
internal fun Throwable.leavesAccountWhole(notAuthenticated: (Throwable) -> Boolean = { it is UserNotAuthenticatedException }): Boolean =
    saysKeysWait(notAuthenticated) || causes().any { it is IOException || it is OutOfMemoryError }

internal fun Throwable.losesAccount(isFull: Boolean, notAuthenticated: (Throwable) -> Boolean = { it is UserNotAuthenticatedException }): Boolean =
    !isFull && !leavesAccountWhole(notAuthenticated)

internal fun Throwable.causes(): Sequence<Throwable> = generateSequence(this) { it.cause }.take(16)

/** What the SDK's key store says on a locked phone. */
private const val PHONE_LOCKED = "Device is locked"
