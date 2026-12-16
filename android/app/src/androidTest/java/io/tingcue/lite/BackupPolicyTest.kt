// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.pm.ApplicationInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xmlpull.v1.XmlPullParser

class BackupPolicyTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val ns = "http://schemas.android.com/apk/res/android"

    private fun application() =
        context.assets.openXmlResourceParser("AndroidManifest.xml").apply {
            while (next() != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG && name == "application") return@apply
            }
            error("Missing application")
        }

    @Test
    fun backupIsDisabledForTheInstalledPackage() {
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        application().use {
            assertFalse(it.getAttributeBooleanValue(ns, "allowBackup", true))
            assertFalse(it.getAttributeBooleanValue(ns, "fullBackupContent", true))
        }
    }

    @Test
    fun cloudAndDeviceTransferExcludeEveryPrivateDomain() {
        val id = application().use { it.getAttributeResourceValue(ns, "dataExtractionRules", 0) }
        assertTrue("Missing extraction rules", id != 0)
        val domains =
            setOf(
                "root",
                "file",
                "database",
                "sharedpref",
                "external",
                "device_root",
                "device_file",
                "device_database",
                "device_sharedpref",
            )
        val sections = mutableMapOf<String, MutableSet<String>>()
        context.resources.getXml(id).use { xml ->
            var section = ""
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != XmlPullParser.START_TAG) continue
                when (xml.depth) {
                    1 -> assertEquals("data-extraction-rules", xml.name)
                    2 -> {
                        section = xml.name
                        check(sections.put(section, mutableSetOf()) == null)
                    }
                    3 -> {
                        assertEquals("exclude", xml.name)
                        assertEquals(".", xml.getAttributeValue(null, "path"))
                        sections.getValue(section).add(xml.getAttributeValue(null, "domain"))
                    }
                    else -> error("Unexpected nested rule")
                }
            }
        }
        assertEquals(mapOf("cloud-backup" to domains, "device-transfer" to domains), sections)
    }
}
