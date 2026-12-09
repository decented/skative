package dev.forgesworn.skative.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RelayReqLogTest {
    @Test
    fun `a REQ line has the sub id, kinds and g values only`() {
        val frame = """["REQ","sub1",{"kinds":[30078,1],"#g":["gcpv","gcpu"],"#p":["PPPP"],"authors":["AAAA"],"#d":["DDDD"],"since":123,"limit":5}]"""
        val line = RelayReqLog.describe(frame)!!
        assertEquals("sub=sub1 kinds=[30078, 1] #g=[gcpv, gcpu]", line)
        for (secret in listOf("PPPP", "AAAA", "DDDD", "authors", "#p", "#d", "123")) {
            assertFalse(line.contains(secret), "leaked $secret")
        }
    }

    @Test
    fun `each filter is described and a missing g is empty`() {
        val line = RelayReqLog.describe("""["REQ","s",{"kinds":[1]},{"kinds":[2],"#g":["u1"]}]""")!!
        assertEquals("sub=s kinds=[1] #g=[] | kinds=[2] #g=[u1]", line)
    }

    @Test
    fun `frames that are not a REQ give nothing`() {
        assertNull(RelayReqLog.describe("""["EVENT",{"content":"secret"}]"""))
        assertNull(RelayReqLog.describe("""["CLOSE","s"]"""))
        assertNull(RelayReqLog.describe("not json"))
        assertTrue(RelayReqLog.describe("""["REQ","s"]""")!!.startsWith("sub=s"))
    }
}
