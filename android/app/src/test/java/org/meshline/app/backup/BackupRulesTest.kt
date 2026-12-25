package org.meshline.app.backup

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Guards backup and device-transfer exclusions so neither identity keys nor
 * sealed session state can be rolled back by a restore (REVIEW C1, A-RFC-001).
 */
class BackupRulesTest {

    private val expectedExcludes = setOf(
        "sharedpref" to "meshline_identity.xml",
        "sharedpref" to "meshline_state.xml",
        "file" to "mesh_secure_state.bin",
        "file" to "mesh_secure_state.bin.tmp"
    )

    private fun readExcludes(element: Element): Set<Pair<String, String>> {
        val nodes = element.getElementsByTagName("exclude")
        return buildSet {
            for (i in 0 until nodes.length) {
                val node = nodes.item(i) as Element
                add(node.getAttribute("domain") to node.getAttribute("path"))
            }
        }
    }

    private fun parseXml(path: String): Element {
        val file = File(path)
        assertTrue("Expected XML rule file at ${file.absolutePath}", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        return doc.documentElement
    }

    @Test
    fun `legacy backup rules exclude identity and sealed secure state`() {
        val excludes = readExcludes(parseXml("src/main/res/xml/backup_rules.xml"))
        assertTrue("Missing excludes in backup_rules.xml: ${expectedExcludes - excludes}", excludes.containsAll(expectedExcludes))
    }

    @Test
    fun `data extraction rules exclude identity and sealed secure state from cloud backup and device transfer`() {
        val root = parseXml("src/main/res/xml/data_extraction_rules.xml")

        val cloudBackup = root.getElementsByTagName("cloud-backup").item(0) as Element
        val cloudExcludes = readExcludes(cloudBackup)
        assertTrue(
            "Missing excludes in cloud-backup: ${expectedExcludes - cloudExcludes}",
            cloudExcludes.containsAll(expectedExcludes)
        )

        val deviceTransfer = root.getElementsByTagName("device-transfer").item(0) as Element
        val transferExcludes = readExcludes(deviceTransfer)
        assertTrue(
            "Missing excludes in device-transfer: ${expectedExcludes - transferExcludes}",
            transferExcludes.containsAll(expectedExcludes)
        )
    }
}
