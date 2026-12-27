package chat.haydn.shared

import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

/** As many connections as the phone keeps open to one server, so that none has to be made anew. */
internal const val SERVER_REQUESTS_AT_ONCE = 5

/**
 * Several requests of a chat's endpoint in one call, see `kind 2` in the SDK's `coppice_mobile.h`. Setting up a chat takes more
 * than a hundred, and one after the other they would each wait for the server. After a failure no other one starts, because
 * the endpoint sends what failed again later.
 */
internal fun exchangeTogether(framed: ByteArray, atOnce: Int, exchange: (ByteArray) -> ByteArray): ByteArray {
    val failed = java.util.concurrent.atomic.AtomicReference<Throwable>()
    val requests = ByteBuffer.wrap(framed).let { rest -> buildList { while (rest.hasRemaining()) add(ByteArray(rest.getInt()).also(rest::get)) } }
    val answers = runBlocking {
        val room = Dispatchers.IO.limitedParallelism(atOnce)
        requests.map { request ->
            async(room) {
                if (failed.get() != null) return@async null
                try {
                    exchange(request)
                } catch (e: Exception) {
                    failed.compareAndSet(null, e)
                    null
                }
            }
        }.awaitAll()
    }
    failed.get()?.let { if (it is CancellationException || answers.all { answer -> answer == null }) throw it }
    return ByteBuffer.allocate(answers.sumOf { 4 + (it?.size ?: 0) }).apply {
        for (answer in answers) if (answer == null) putInt(-1) else putInt(answer.size).put(answer)
    }.array()
}
