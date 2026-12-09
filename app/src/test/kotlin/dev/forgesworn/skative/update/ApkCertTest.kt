package dev.forgesworn.skative.update

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `cert` tag on a release event was parsed and never used.
 *
 * Android will not replace a package with an APK signed by a different key, so
 * a mismatch was always going to end in the system saying "App not installed"
 * -- after a download the rider paid for, with no explanation of why. Worse,
 * an update from somewhere other than where Skative came from is exactly the
 * case a rider needs told about rather than shrugged at.
 */
class ApkCertTest {

    private val ours = "a".repeat(64)
    private val theirs = "b".repeat(64)

    @Test
    fun `a release signed by the key that signed this app installs`() {
        assertNull(ApkInstaller.certMismatch(releaseCert = ours, installedCert = ours))
    }

    @Test
    fun `hex case is not a mismatch, because hex is not case sensitive`() {
        assertNull(ApkInstaller.certMismatch(releaseCert = ours.uppercase(), installedCert = ours))
    }

    @Test
    fun `a release signed by another key is refused, and says so in words a rider can act on`() {
        val refusal = ApkInstaller.certMismatch(releaseCert = theirs, installedCert = ours)

        assertNotNull(refusal)
    }

    /**
     * Two absences, and neither is a failure. A release event from before the
     * tag existed says nothing about the signing key; a device that will not
     * report its own certificate has not contradicted anything. Refusing on
     * "cannot check" would strand a rider on an old build, and the event's own
     * signature and the APK's sha256 are verified either way.
     */
    @Test
    fun `nothing to compare is not a mismatch`() {
        assertNull(ApkInstaller.certMismatch(releaseCert = null, installedCert = ours))
        assertNull(ApkInstaller.certMismatch(releaseCert = ours, installedCert = null))
        assertNull(ApkInstaller.certMismatch(releaseCert = "", installedCert = ours))
        assertNull(ApkInstaller.certMismatch(releaseCert = "not a digest", installedCert = ours))
    }

    /**
     * The APK's sha256 is verified once the whole body is on disk, which is a
     * promise kept too late if the body never ends. The release event says how
     * big the file is; anything well past that is a host filling the phone's
     * storage rather than answering the question.
     */
    @Test
    fun `a download that runs past the size it announced is stopped`() {
        val announced = 40L * 1024 * 1024

        assertFalse(ApkInstaller.overSize(read = announced, announced = announced))
        assertFalse(
            ApkInstaller.overSize(read = announced + ApkInstaller.SIZE_SLACK_BYTES, announced = announced),
            "a mebibyte of slack is room for a rounding",
        )
        assertTrue(ApkInstaller.overSize(read = announced * 10, announced = announced))
    }

    @Test
    fun `a release that announces no size is left to the hash`() {
        assertFalse(ApkInstaller.overSize(read = 5_000_000_000, announced = 0))
    }

    @Test
    fun `an APK whose version code is not the announced one is refused`() {
        assertNull(ApkInstaller.versionMismatch(announcedVersionCode = 52, apkVersionCode = 52))
        assertNotNull(ApkInstaller.versionMismatch(announcedVersionCode = 52, apkVersionCode = 51))
        assertNull(ApkInstaller.versionMismatch(announcedVersionCode = 52, apkVersionCode = null))
    }
}
