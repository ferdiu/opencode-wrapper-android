package it.ferdiu.opencodewrapper.notifications

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.json.Json

/**
 * Persists the session parent/child relationships learned by the event
 * service, and uses them to dismiss completion notifications for a session
 * the user visits in the WebView - including its known subagent descendants.
 *
 * Relationships are partitioned by the immutable `ServerProfile.id` of the
 * active server so sessions learned for one profile can never dismiss
 * notifications for another profile.
 *
 * Only session IDs are stored, in a private SharedPreferences file; no
 * titles, messages, tokens, or directories are kept here.
 */
class SessionNotificationRegistry internal constructor(
    private val read: (profileId: String) -> String?,
    private val write: (profileId: String, encoded: String) -> Unit,
    private val cancelNotification: (Int) -> Unit,
) {

    constructor(context: Context) : this(
        read = { profileId -> prefs(context).getString(parentsKey(profileId), null) },
        write = { profileId, encoded ->
            prefs(context).edit().putString(parentsKey(profileId), encoded).apply()
        },
        cancelNotification = { notificationId ->
            NotificationHelper.cancelNotification(context.applicationContext, notificationId)
        },
    )

    fun link(profileId: String, sessionId: String, parentId: String?) {
        if (profileId.isBlank()) return
        val index = currentIndex(profileId)
        index.link(sessionId, parentId)
        persist(profileId, index)
    }

    fun remove(profileId: String, sessionId: String) {
        if (profileId.isBlank()) return
        val index = currentIndex(profileId)
        index.remove(sessionId)
        persist(profileId, index)
    }

    /** Cancels ONLY the completion (status) notifications for [sessionId] and
     *  each known descendant within [profileId]. Error and prompt notifications
     *  stay untouched. */
    fun dismissCompletionsFor(profileId: String, sessionId: String) {
        if (profileId.isBlank() || sessionId.isBlank()) return
        val index = currentIndex(profileId)
        val sessions = buildSet {
            add(sessionId)
            addAll(index.descendantsOf(sessionId))
        }
        sessions.forEach { id ->
            cancelNotification(NotificationHelper.statusNotificationId(id))
        }
    }

    private fun currentIndex(profileId: String): SessionFamilyIndex =
        SessionFamilyIndex(SessionRelationshipCodec.decode(read(profileId)))

    private fun persist(profileId: String, index: SessionFamilyIndex) {
        write(profileId, SessionRelationshipCodec.encode(index.snapshot()))
    }

    companion object {
        private const val PREFS_NAME = "session_notification_registry"
        // Relationships are keyed by immutable ServerProfile.id. The old
        // unscoped "session_parents" key is intentionally neither read nor
        // migrated: pre-fix relationships must not poison any profile.
        private const val KEY_PARENTS_PREFIX = "session_parents:"

        internal fun parentsKey(profileId: String): String = "$KEY_PARENTS_PREFIX$profileId"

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
