package it.ferdiu.opencodewrapper.notifications

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionNotificationRegistryTest {

    private class FakeStorage {
        var raw: String? = null
        var writes: Int = 0
    }

    private fun registry(
        storage: FakeStorage,
        cancelled: MutableList<Int> = mutableListOf(),
    ): SessionNotificationRegistry = SessionNotificationRegistry(
        read = { storage.raw },
        write = {
            storage.raw = it
            storage.writes += 1
        },
        cancelNotification = { cancelled += it },
    )

    @Test
    fun `relationships persist across registry instances`() {
        val storage = FakeStorage()
        val cancelled = mutableListOf<Int>()

        registry(storage).link("ses_child", "ses_parent")
        registry(storage).link("ses_nested", "ses_child")

        registry(storage, cancelled).dismissCompletionsFor("ses_parent")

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
    fun `dismiss cancels status notifications only for root and descendants`() {
        val storage = FakeStorage()
        val cancelled = mutableListOf<Int>()
        val registry = registry(storage, cancelled)

        registry.link("ses_child", "ses_parent")
        registry.link("ses_unrelated_child", "ses_other_parent")
        cancelled.clear()

        registry.dismissCompletionsFor("ses_parent")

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

        registry.link("ses_a", "ses_b")
        registry.link("ses_b", "ses_a")
        registry.link("ses_c", "ses_b")
        cancelled.clear()

        registry.dismissCompletionsFor("ses_a")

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

        registry(storage).link("ses_child", "ses_parent")
        registry(storage).link("ses_grandchild", "ses_child")
        registry(storage).remove("ses_child")
        registry(storage, cancelled).dismissCompletionsFor("ses_parent")

        assertEquals(
            listOf(NotificationHelper.statusNotificationId("ses_parent")),
            cancelled,
        )
    }

    @Test
    fun `malformed persisted data is ignored instead of crashing`() {
        val storage = FakeStorage().apply { raw = "not json" }
        val cancelled = mutableListOf<Int>()
        val registry = registry(storage, cancelled)

        registry.link("ses_child", "ses_parent")
        registry.dismissCompletionsFor("ses_parent")

        assertEquals(
            setOf(
                NotificationHelper.statusNotificationId("ses_parent"),
                NotificationHelper.statusNotificationId("ses_child"),
            ),
            cancelled.toSet(),
        )
        assertEquals(1, storage.writes)
    }
}
