package it.ferdiu.opencodewrapper.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionNotificationRegistryTest {

    private class FakeStorage {
        val rawByProfile = mutableMapOf<String, String>()
        val writesByProfile = mutableMapOf<String, Int>()
    }

    private fun registry(
        storage: FakeStorage,
        cancelled: MutableList<Int> = mutableListOf(),
    ): SessionNotificationRegistry = SessionNotificationRegistry(
        read = { profileId -> storage.rawByProfile[profileId] },
        write = { profileId, encoded ->
            storage.rawByProfile[profileId] = encoded
            storage.writesByProfile[profileId] = (storage.writesByProfile[profileId] ?: 0) + 1
        },
        cancelNotification = { cancelled += it },
    )

    @Test
    fun `relationships persist per profile across registry instances`() {
        val storage = FakeStorage()
        val cancelled = mutableListOf<Int>()

        registry(storage).link(PROFILE_A, "ses_child", "ses_parent")
        registry(storage).link(PROFILE_A, "ses_nested", "ses_child")

        registry(storage, cancelled).dismissCompletionsFor(PROFILE_A, "ses_parent")

        assertEquals(
            setOf(
                NotificationHelper.statusNotificationId("ses_parent"),
                NotificationHelper.statusNotificationId("ses_child"),
                NotificationHelper.statusNotificationId("ses_nested"),
            ),
            cancelled.toSet(),
        )
        assertEquals(3, cancelled.size)
    }

    @Test
    fun `relationships and cancellation are isolated between profiles`() {
        val storage = FakeStorage()
        val cancelled = mutableListOf<Int>()
        val registry = registry(storage, cancelled)

        registry.link(PROFILE_A, "ses_child_a", "ses_parent")
        registry.link(PROFILE_B, "ses_child_b", "ses_parent")
        cancelled.clear()

        registry.dismissCompletionsFor(PROFILE_A, "ses_parent")

        assertEquals(
            setOf(
                NotificationHelper.statusNotificationId("ses_parent"),
                NotificationHelper.statusNotificationId("ses_child_a"),
            ),
            cancelled.toSet(),
        )
        assertEquals(2, cancelled.size)
    }

    @Test
    fun `dismiss cancels status notifications only for root and descendants`() {
        val storage = FakeStorage()
        val cancelled = mutableListOf<Int>()
        val registry = registry(storage, cancelled)

        registry.link(PROFILE_A, "ses_child", "ses_parent")
        registry.link(PROFILE_A, "ses_unrelated_child", "ses_other_parent")
        cancelled.clear()

        registry.dismissCompletionsFor(PROFILE_A, "ses_parent")

        assertEquals(
            listOf(
                NotificationHelper.statusNotificationId("ses_parent"),
                NotificationHelper.statusNotificationId("ses_child"),
            ).toSet(),
            cancelled.toSet(),
        )
        assertEquals(2, cancelled.size)
    }

    @Test
    fun `cycles do not loop and cancel each session once`() {
        val storage = FakeStorage()
        val cancelled = mutableListOf<Int>()
        val registry = registry(storage, cancelled)

        registry.link(PROFILE_A, "ses_a", "ses_b")
        registry.link(PROFILE_A, "ses_b", "ses_a")
        registry.link(PROFILE_A, "ses_c", "ses_b")
        cancelled.clear()

        registry.dismissCompletionsFor(PROFILE_A, "ses_a")

        assertEquals(
            setOf(
                NotificationHelper.statusNotificationId("ses_a"),
                NotificationHelper.statusNotificationId("ses_b"),
                NotificationHelper.statusNotificationId("ses_c"),
            ),
            cancelled.toSet(),
        )
        assertEquals(3, cancelled.size)
    }

    @Test
    fun `remove drops persisted relationship and links pointing at it`() {
        val storage = FakeStorage()
        val cancelled = mutableListOf<Int>()

        registry(storage).link(PROFILE_A, "ses_child", "ses_parent")
        registry(storage).link(PROFILE_A, "ses_grandchild", "ses_child")
        registry(storage).remove(PROFILE_A, "ses_child")
        registry(storage, cancelled).dismissCompletionsFor(PROFILE_A, "ses_parent")

        assertEquals(
            listOf(NotificationHelper.statusNotificationId("ses_parent")),
            cancelled,
        )
    }

    @Test
    fun `remove in one profile leaves other profile relationships intact`() {
        val storage = FakeStorage()
        val cancelled = mutableListOf<Int>()

        registry(storage).link(PROFILE_A, "ses_child", "ses_parent")
        registry(storage).link(PROFILE_B, "ses_child", "ses_parent")
        registry(storage).remove(PROFILE_A, "ses_child")
        registry(storage, cancelled).dismissCompletionsFor(PROFILE_B, "ses_parent")

        assertEquals(
            setOf(
                NotificationHelper.statusNotificationId("ses_parent"),
                NotificationHelper.statusNotificationId("ses_child"),
            ),
            cancelled.toSet(),
        )
        assertEquals(2, cancelled.size)
    }

    @Test
    fun `malformed persisted data is ignored instead of crashing`() {
        val storage = FakeStorage().apply { rawByProfile[PROFILE_A] = "not json" }
        val cancelled = mutableListOf<Int>()
        val registry = registry(storage, cancelled)

        registry.link(PROFILE_A, "ses_child", "ses_parent")
        registry.dismissCompletionsFor(PROFILE_A, "ses_parent")

        assertEquals(
            setOf(
                NotificationHelper.statusNotificationId("ses_parent"),
                NotificationHelper.statusNotificationId("ses_child"),
            ),
            cancelled.toSet(),
        )
        assertEquals(1, storage.writesByProfile[PROFILE_A])
    }

    @Test
    fun `legacy unscoped key is not shared by profile partitions`() {
        assertNotEquals("session_parents", SessionNotificationRegistry.parentsKey(PROFILE_A))
        assertNotEquals(
            SessionNotificationRegistry.parentsKey(PROFILE_A),
            SessionNotificationRegistry.parentsKey(PROFILE_B),
        )
    }

    @Test
    fun `blank profile id is ignored`() {
        val storage = FakeStorage()
        val cancelled = mutableListOf<Int>()
        val registry = registry(storage, cancelled)

        registry.link("  ", "ses_child", "ses_parent")
        registry.remove("", "ses_child")
        registry.dismissCompletionsFor("", "ses_parent")

        assertTrue(storage.rawByProfile.isEmpty())
        assertTrue(cancelled.isEmpty())
    }

    private companion object {
        const val PROFILE_A = "profile-a"
        const val PROFILE_B = "profile-b"
    }
}
