package dev.forgesworn.skative.identity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/** When the remembered pairing is tried again, and how often at most. */
class SignetReconnectorTest {

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test
    fun `nudges inside the quiet window are one attempt at its end, not none and not several`() = runBlocking {
        val scope = scope()
        val attempts = AtomicInteger()
        val reconnector = SignetReconnector(scope, reconnect = { attempts.incrementAndGet() }, minIntervalMillis = 300)

        reconnector.nudge()
        repeat(5) { reconnector.nudge() }
        assertEquals(1, attempts.get(), "a flapping network does not restart the attempt in flight")

        withTimeout(2_000) { while (attempts.get() < 2) delay(10) }
        delay(400)
        assertEquals(2, attempts.get())
        scope.cancel()
    }

    @Test
    fun `the rider's own tap is never held back`() = runBlocking {
        val scope = scope()
        val attempts = AtomicInteger()
        val reconnector = SignetReconnector(scope, reconnect = { attempts.incrementAndGet() }, minIntervalMillis = 60_000)

        reconnector.nudge()
        reconnector.nudge(force = true)

        assertEquals(2, attempts.get())
        scope.cancel()
    }

    @Test
    fun `the network coming back nudges, and going away does not`() = runBlocking {
        val scope = scope()
        val attempts = AtomicInteger()
        val online = MutableStateFlow(false)
        val reconnector = SignetReconnector(scope, reconnect = { attempts.incrementAndGet() }, minIntervalMillis = 0)
        reconnector.watch(online)
        delay(100)
        assertEquals(0, attempts.get())

        online.value = true
        withTimeout(2_000) { while (attempts.get() < 1) delay(10) }
        online.value = false
        delay(100)

        assertEquals(1, attempts.get())
        scope.cancel()
    }
}
