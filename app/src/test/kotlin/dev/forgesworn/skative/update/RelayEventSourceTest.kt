package dev.forgesworn.skative.update

import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlin.test.Test
import kotlin.test.assertEquals

class RelayEventSourceTest {

    @Test
    fun `a relay that sends without end is cut off at the cap`() {
        val signer = KeyGen.randomSigner()
        val collected = OkHttpReleaseEventSource.Collected()
        repeat(OkHttpReleaseEventSource.MAX_EVENTS_PER_RELAY + 25) { i ->
            collected.add(signer.signBlocking(UnsignedEvent(kind = 1, createdAt = i.toLong(), tags = emptyList(), content = "$i")))
        }
        assertEquals(OkHttpReleaseEventSource.MAX_EVENTS_PER_RELAY, collected.snapshot().size)
    }
}
