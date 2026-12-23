package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class OperatorFailoverPoolTest {
    @Test
    fun manyRequestsAtOnceLoseNoFailure() = runTest {
        repeat(200) {
            val servers = List(8) { "https://$it.example" }
            val pool = OperatorFailoverPool(servers)
            coroutineScope {
                for (server in servers) for (capability in OperatorCapability.entries) {
                    launch(Dispatchers.Default) { pool.recordFailure(server, capability, nowMs = 1_000) }
                }
            }
            for (capability in OperatorCapability.entries) assertEquals(emptyList(), pool.healthyFor(capability, nowMs = 2_000))
        }
    }
}
