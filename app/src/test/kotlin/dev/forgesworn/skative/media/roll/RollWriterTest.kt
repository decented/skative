package dev.forgesworn.skative.media.roll

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What happens to a Keep the gallery will not finish (decisions-v0.2 §16).
 *
 * A roll is inserted with `IS_PENDING = 1` and un-pended once the muxer has
 * written it, so nothing ever sees half a file. The un-pend used to sit
 * outside the guard that takes a failed row back out -- so a resolver that
 * refused it, or updated nothing, left a complete file in a pending row: not
 * in the rider's gallery, not openable, and still holding its name and its
 * space, while [RollLibrary.stillThere] went on calling it a roll.
 */
class RollWriterTest {

    @Test
    fun `an un-pend the gallery took is the end of it`() {
        var calls = 0

        unpendOrFail { calls++; 1 }

        assertEquals(1, calls)
    }

    @Test
    fun `an un-pend that updated nothing fails the Keep`() {
        // Which puts it on the path that deletes the row: an invisible,
        // unopenable file is worth less to the rider than no file.
        assertFailsWith<IllegalStateException> { unpendOrFail { 0 } }
    }

    @Test
    fun `an un-pend that threw fails the Keep too`() {
        assertFailsWith<IOException> { unpendOrFail { throw IOException("the provider is gone") } }
    }
}
