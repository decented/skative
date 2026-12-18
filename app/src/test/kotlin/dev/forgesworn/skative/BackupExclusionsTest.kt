package dev.forgesworn.skative

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What Auto Backup is allowed to take off this phone (decisions-v0.2 §7).
 *
 * The zip the rider writes is the backup story; Android's own is off. This
 * reads the shipped manifest and both rules files rather than trusting a
 * comment, because the failure mode is invisible: a `true` here does not break
 * a build or a screen, it just uploads a rider's Private clips to Google Drive
 * and carries them onto the next phone they sign into.
 */
class BackupExclusionsTest {

    private val manifest = File("src/main/AndroidManifest.xml")
    private val rulesDir = File("src/main/res/xml")

    private fun parse(file: File): Element {
        assertTrue(file.exists(), "${file.absolutePath} is not there")
        return DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(file)
            .documentElement
    }

    /** Every `<exclude>` in [file], as "domain:path" pairs. */
    private fun exclusions(file: File): Set<String> {
        val nodes = parse(file).getElementsByTagName("exclude")
        return (0 until nodes.length)
            .map { nodes.item(it) as Element }
            .map { it.getAttribute("domain") + ":" + it.getAttribute("path") }
            .toSet()
    }

    @Test
    fun `the manifest turns Android's own backup off`() {
        val application = parse(manifest).getElementsByTagName("application").item(0) as Element
        assertEquals("@xml/backup_rules", application.getAttribute("android:fullBackupContent"))
        assertEquals("@xml/data_extraction_rules", application.getAttribute("android:dataExtractionRules"))
        assertEquals(
            "false",
            application.getAttribute("android:allowBackup"),
            "Auto Backup would upload getExternalFilesDir, which is where every clip lives",
        )
    }

    @Test
    fun `the identity prefs, every database and both media directories are excluded in both rules files`() {
        val required = setOf(
            // All SharedPreferences, including skative_identity.xml and skative_login.xml.
            "sharedpref:.",
            // The whole database directory: every rider's skative-<pubkey>.db
            // as well as the older shared skative.db.
            "database:.",
            // Every rider's preferences and private media under riders/<pubkey>/.
            "file:.",
            "external:.",
        )
        for (name in listOf("data_extraction_rules.xml", "backup_rules.xml")) {
            val found = exclusions(File(rulesDir, name))
            val missing = required - found
            assertTrue(missing.isEmpty(), "$name does not exclude $missing")
        }
    }

    @Test
    fun `the API 31 rules exclude the same things from a cloud backup and from a device transfer`() {
        val root = parse(File(rulesDir, "data_extraction_rules.xml"))
        val sections = listOf("cloud-backup", "device-transfer").map { tag ->
            val section = root.getElementsByTagName(tag).item(0) as Element
            val nodes = section.getElementsByTagName("exclude")
            (0 until nodes.length)
                .map { nodes.item(it) as Element }
                .map { it.getAttribute("domain") + ":" + it.getAttribute("path") }
                .toSet()
        }
        assertEquals(
            sections[0],
            sections[1],
            "a device-to-device transfer carries whatever a cloud backup does; the two lists must agree",
        )
    }

    @Test
    fun `the manifest can find My Signet`() {
        val queries = parse(manifest).getElementsByTagName("queries")
        assertTrue(queries.length == 1, "\"Open My Signet\" needs a <queries> block or package visibility hides it")
        val packages = (queries.item(0) as Element).getElementsByTagName("package")
        val names = (0 until packages.length).map { (packages.item(it) as Element).getAttribute("android:name") }
        assertTrue("app.mysignet" in names, "My Signet is not declared: $names")
    }
}
