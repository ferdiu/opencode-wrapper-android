package it.ferdiu.opencodewrapper.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionFamilyIndexTest {

    @Test
    fun `descendants include direct and nested children`() {
        val index = SessionFamilyIndex()
        index.link("ses_child_1", "ses_parent")
        index.link("ses_grandchild", "ses_child_1")
        index.link("ses_child_2", "ses_parent")

        assertEquals(
            setOf("ses_child_1", "ses_grandchild", "ses_child_2"),
            index.descendantsOf("ses_parent"),
        )
        assertEquals(setOf("ses_grandchild"), index.descendantsOf("ses_child_1"))
        assertEquals(emptySet<String>(), index.descendantsOf("ses_grandchild"))
    }

    @Test
    fun `unknown parent still resolves its known children`() {
        val index = SessionFamilyIndex()
        index.link("ses_orphan", "ses_unknown_parent")

        assertEquals(setOf("ses_orphan"), index.descendantsOf("ses_unknown_parent"))
        assertEquals(mapOf("ses_orphan" to "ses_unknown_parent"), index.snapshot())
    }

    @Test
    fun `self parent and cycles terminate safely without including root`() {
        val selfParent = SessionFamilyIndex()
        selfParent.link("ses_self", "ses_self")
        assertEquals(emptySet<String>(), selfParent.descendantsOf("ses_self"))
        assertTrue(selfParent.snapshot().isEmpty())

        val cycle = SessionFamilyIndex()
        cycle.link("ses_a", "ses_b")
        cycle.link("ses_b", "ses_a")
        cycle.link("ses_c", "ses_b")

        assertEquals(setOf("ses_b", "ses_c"), cycle.descendantsOf("ses_a"))
        assertEquals(setOf("ses_a", "ses_c"), cycle.descendantsOf("ses_b"))
    }

    @Test
    fun `removing a child drops its mapping and links pointing at it`() {
        val index = SessionFamilyIndex()
        index.link("ses_child", "ses_parent")
        index.link("ses_grandchild", "ses_child")
        index.link("ses_sibling", "ses_parent")

        index.remove("ses_child")

        assertEquals(mapOf("ses_sibling" to "ses_parent"), index.snapshot())
        assertEquals(setOf("ses_sibling"), index.descendantsOf("ses_parent"))
        assertEquals(emptySet<String>(), index.descendantsOf("ses_grandchild"))
    }

    @Test
    fun `unrelated sessions are not included in descendants`() {
        val index = SessionFamilyIndex()
        index.link("ses_child", "ses_parent")
        index.link("ses_unrelated_child", "ses_other_parent")

        assertEquals(setOf("ses_child"), index.descendantsOf("ses_parent"))
        assertEquals(setOf("ses_unrelated_child"), index.descendantsOf("ses_other_parent"))
    }

    @Test
    fun `link with null parent removes an existing relationship`() {
        val index = SessionFamilyIndex(mapOf("ses_child" to "ses_parent"))

        index.link("ses_child", null)

        assertTrue(index.snapshot().isEmpty())
        assertEquals(emptySet<String>(), index.descendantsOf("ses_parent"))
    }

    @Test
    fun `snapshot is a defensive copy`() {
        val index = SessionFamilyIndex(mapOf("ses_child" to "ses_parent"))
        val snapshot = index.snapshot()
        snapshot.toMutableMap()["ses_other"] = "ses_parent"

        assertEquals(mapOf("ses_child" to "ses_parent"), index.snapshot())
    }
}
