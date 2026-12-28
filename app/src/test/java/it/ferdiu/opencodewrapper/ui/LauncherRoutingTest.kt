package it.ferdiu.opencodewrapper.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LauncherRoutingTest {

    @Test
    fun `main activity is not exported and owns no launcher entry`() {
        val main = activity(".ui.MainActivity")

        assertFalse(main.exported())
        assertFalse(main.hasLauncherFilter())
        assertEquals("singleTop", main.getAttributeNS(ANDROID_NS, "launchMode"))
    }

    @Test
    fun `launcher activity is exported and owns the main launcher entry`() {
        val launcher = activity(".ui.LauncherActivity")

        assertTrue(launcher.exported())
        assertTrue(launcher.hasLauncherFilter())
    }

    @Test
    fun `only the launcher entry activity is exported with a launcher filter`() {
        val launcherActivities = activities()
            .values
            .filter { it.exported() && it.hasLauncherFilter() }
            .map { it.getAttributeNS(ANDROID_NS, "name") }

        assertEquals(listOf(".ui.LauncherActivity"), launcherActivities)
    }

    private fun activity(name: String): Element {
        val activity = activities()[name]
        assertNotNull("Missing activity $name in AndroidManifest.xml", activity)
        return activity!!
    }

    private fun activities(): Map<String, Element> {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val document = factory.newDocumentBuilder().parse(manifestFile())
        val nodes = document.getElementsByTagName("activity")
        return buildMap {
            for (index in 0 until nodes.length) {
                val activity = nodes.item(index) as Element
                put(activity.getAttributeNS(ANDROID_NS, "name"), activity)
            }
        }
    }

    private fun manifestFile(): File =
        listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        ).firstOrNull { it.isFile }
            ?: error("AndroidManifest.xml not found from working directory ${File(".").absolutePath}")

    private fun Element.exported(): Boolean =
        getAttributeNS(ANDROID_NS, "exported").toBooleanStrictOrNull() ?: false

    private fun Element.hasLauncherFilter(): Boolean {
        val filters = getElementsByTagName("intent-filter")
        for (index in 0 until filters.length) {
            val filter = filters.item(index) as Element
            val hasMain = filter.childElements("action")
                .any { it.getAttributeNS(ANDROID_NS, "name") == "android.intent.action.MAIN" }
            val hasLauncher = filter.childElements("category")
                .any { it.getAttributeNS(ANDROID_NS, "name") == "android.intent.category.LAUNCHER" }
            if (hasMain && hasLauncher) return true
        }
        return false
    }

    private fun Element.childElements(tagName: String): List<Element> {
        val nodes = getElementsByTagName(tagName)
        return buildList {
            for (index in 0 until nodes.length) {
                add(nodes.item(index) as Element)
            }
        }
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
