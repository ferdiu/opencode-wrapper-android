package it.ferdiu.opencodewrapper.notifications

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.json.Json

/**
 * Persists the session parent/child relationships learned by the event
 * service, and uses them to dismiss completion notifications for a session
 * the user visits in the WebView - including its known subagent descendants.
 *
 * Only session IDs are stored, in a private SharedPreferences file; no
 * titles, messages, tokens, or directories are kept here.
 */
class SessionNotificationRegistry internal constructor(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val cancelNotification: (Int) -> Unit,
) {

    constructor(context: Context) : this(
        read = { prefs(context).getString(KEY_PARENTS, null) },
        write = { encoded ->
            prefs(context).edit().putString(KEY_PARENTS, encoded).apply()
        },
        cancelNotification = { notificationId ->
            NotificationHelper.cancelNotification(context.applicationContext, notificationId)
        },
    )

    fun link(sessionId: String, parentId: String?) {
        val index = currentIndex()
        index.link(sessionId, parentId)
        persist(index)
    }

    fun remove(sessionId: String) {
        val index = currentIndex()
        index.remove(sessionId)
        persist(index)
    }

    /** Cancels ONLY the completion (status) notifications for [sessionId] and
     *  each known descendant. Error and prompt notifications stay untouched. */
    fun dismissCompletionsFor(sessionId: String) {
        if (sessionId.isBlank()) return
        val index = currentIndex()
        val sessions = buildSet {
            add(sessionId)
            addAll(index.descendantsOf(sessionId))
        }
        sessions.forEach { id ->
            cancelNotification(NotificationHelper.statusNotificationId(id))
        }
    }

    private fun currentIndex(): SessionFamilyIndex =
        SessionFamilyIndex(SessionRelationshipCodec.decode(read()))

    private fun persist(index: SessionFamilyIndex) {
        write(SessionRelationshipCodec.encode(index.snapshot()))
    }

    companion object {
        private const val PREFS_NAME = "session_notification_registry"
        private const val KEY_PARENTS = "session_parents"

        private fun prefs(context: Context): SharedPreferences =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}

/** JSON persistence for the child->parent ID map. Defensive against corrupt
 *  prefs so a bad value can never break notification dismissal. */
internal object SessionRelationshipCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(parents: Map<String, String>): String = json.encodeToString(parents)

    fun decode(raw: String?): Map<String, String> =
        runCatching {
            raw?.let { json.decodeFromString<Map<String, String>>(it) }
        }.getOrNull()
            ?.filter { (child, parent) -> child.isNotBlank() && parent.isNotBlank() }
            ?: emptyMap()
}
