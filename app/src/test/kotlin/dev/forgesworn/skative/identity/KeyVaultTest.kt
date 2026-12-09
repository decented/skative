package dev.forgesworn.skative.identity

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The vault now only wraps the NIP-46 transport key (§45), which the
 * background paths -- a guardian's status read, a reconnect at boot -- still
 * need with the screen off. Kept from the old local-key survival tests for
 * that reason.
 */
class KeyVaultTest {

    @Test
    fun `the keystore key is generated without authentication or unlock requirements`() {
        val source = java.io.File("src/main/kotlin/dev/forgesworn/skative/identity/KeyVault.kt")
        assertTrue(source.isFile, "cannot find KeyVault.kt at ${source.absolutePath}")
        val code = source.readLines()
            .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
            .joinToString("\n")
        listOf(
            // Each of these makes unwrap fail while the screen is off, which is
            // exactly the state an unattended adb test run leaves the phone in.
            "setUserAuthenticationRequired",
            "setUnlockedDeviceRequired",
            "setInvalidatedByBiometricEnrollment",
            // StrongBox falls back inconsistently across devices; a key that
            // moves provider between launches cannot open yesterday's blob.
            "setIsStrongBoxBacked",
        ).forEach {
            assertFalse(code.contains(it), "KeyVault must not call $it on the vault key")
        }
    }
}
