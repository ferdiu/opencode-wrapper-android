package it.ferdiu.opencodewrapper.notifications

/**
 * In-memory child-to-parent index for OpenCode sessions (child id -> parent
 * id). Used to find a session's subagent descendants so visiting the parent
 * can dismiss their completion notifications.
 *
 * Only relationships learned from the server are tracked - historical links
 * that never appeared in an event or snapshot remain unknown. Traversal is
 * cycle-safe, and a session is never returned as its own descendant.
 */
class SessionFamilyIndex(initial: Map<String, String> = emptyMap()) {

    private val parents = LinkedHashMap<String, String>()

    init {
        initial.forEach { (child, parent) -> link(child, parent) }
    }

    /** Records [sessionId] as a child of [parentId]. A null/blank parent
     *  clears any existing link; self-parent links are ignored. */
    @Synchronized
    fun link(sessionId: String, parentId: String?) {
        if (sessionId.isBlank()) return
        if (parentId.isNullOrBlank()) {
            parents.remove(sessionId)
            return
        }
        if (sessionId == parentId) return
        parents[sessionId] = parentId
    }

    /** All direct and nested descendants of [sessionId], excluding
     *  [sessionId] itself. Safe on self-links and cycles. */
    @Synchronized
    fun descendantsOf(sessionId: String): Set<String> {
        val childrenByParent = HashMap<String, MutableList<String>>()
        for ((child, parent) in parents) {
            childrenByParent.getOrPut(parent) { mutableListOf() }.add(child)
        }

        val descendants = linkedSetOf<String>()
        val visited = hashSetOf(sessionId)
        val queue = ArrayDeque<String>()
        childrenByParent[sessionId].orEmpty().forEach { child ->
            if (visited.add(child)) {
                descendants.add(child)
                queue.add(child)
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            childrenByParent[current].orEmpty().forEach { child ->
                if (visited.add(child)) {
                    descendants.add(child)
                    queue.add(child)
                }
            }
        }
        return descendants
    }

    /** Forgets [sessionId] and any links pointing at it, so deleted sessions
     *  cannot leave dangling relationships behind. */
    @Synchronized
    fun remove(sessionId: String) {
        parents.remove(sessionId)
        parents.entries.removeAll { it.value == sessionId }
    }

    /** Defensive copy of the child-to-parent mapping for persistence. */
    @Synchronized
    fun snapshot(): Map<String, String> = LinkedHashMap(parents)
}
