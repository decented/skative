package dev.forgesworn.skative.ui

import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.NotLoggedIn
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.ui.nav.LoginNavigation
import dev.forgesworn.skative.ui.nav.SkativeDestinations
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class LoginNavigationTest {
    @Test
    fun `route data keeps its owner and consuming an older request preserves the newer tap`() {
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        val navigation = LoginNavigation(signers)
        assertFailsWith<NotLoggedIn> { navigation.request(SkativeDestinations.FRIENDS) }
        val first = KeyGen.randomSigner()
        signers.useSignet(first, "bunker://test")
        navigation.request(SkativeDestinations.FRIENDS, tab = true)
        val request = navigation.pending.value!!
        signers.useSignet(KeyGen.randomSigner(), "bunker://other")
        assertEquals(first.pubkeyHex, navigation.pending.value!!.owner)
        navigation.request(SkativeDestinations.TIMELINE)
        navigation.consume(request)
        assertEquals(SkativeDestinations.TIMELINE, navigation.pending.value!!.route)
        navigation.consume(navigation.pending.value!!)
        assertNull(navigation.pending.value)
    }

    @Test
    fun `a tap meant for another rider is ignored, one for this rider goes through`() {
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        val navigation = LoginNavigation(signers)
        val ada = KeyGen.randomSigner()
        val bo = KeyGen.randomSigner()
        signers.useSignet(ada, "bunker://ada")
        signers.useSignet(bo, "bunker://bo")

        // A notification posted for Ada, tapped now that Bo is the rider.
        navigation.request(SkativeDestinations.TIMELINE, tab = false, owner = ada.pubkeyHex)
        assertNull(navigation.pending.value, "Bo must not be taken to Ada's game")

        navigation.request(SkativeDestinations.TIMELINE, tab = false, owner = bo.pubkeyHex.uppercase())
        assertEquals(bo.pubkeyHex, navigation.pending.value!!.owner)

        // An older notification carries no owner and behaves as it always did.
        navigation.consume(navigation.pending.value!!)
        navigation.request(SkativeDestinations.FRIENDS, tab = true)
        assertEquals(SkativeDestinations.FRIENDS, navigation.pending.value!!.route)
    }
}
