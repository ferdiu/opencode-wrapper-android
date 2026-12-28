package it.ferdiu.opencodewrapper.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parser regression tests using payloads shaped like the real OpenCode v2
 * event schema (packages/sdk/js/src/v2/gen/types.gen.ts):
 *  - permission.asked: properties = { id, sessionID, permission, patterns, ... }
 *  - question.asked:   properties = { id, sessionID, questions: [{ question, header, ... }] }
 */
class OcEventParserTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun parse(payload: String): OcEvent =
        OcEventParser.parse(json.parseToJsonElement(payload).jsonObject)

    @Test
    fun `permission asked with v2 schema parses with permission label`() {
        val event = parse(
            """
            {
              "id": "evt-1",
              "type": "permission.asked",
              "properties": {
                "id": "per_123",
                "sessionID": "ses_456",
                "permission": "bash",
                "patterns": ["rm -rf *"],
                "metadata": {},
                "always": []
              }
            }
            """.trimIndent()
        )
        assertTrue(event is OcEvent.PermissionAsked)
        event as OcEvent.PermissionAsked
        assertEquals("per_123", event.permissionId)
        assertEquals("ses_456", event.sessionId)
        assertEquals("bash: rm -rf *", event.title)
    }

    @Test
    fun `permission asked without patterns falls back to permission name`() {
        val event = parse(
            """
            {
              "type": "permission.asked",
              "properties": {
                "id": "per_1",
                "sessionID": "ses_1",
                "permission": "edit",
                "patterns": [],
                "metadata": {},
                "always": []
              }
            }
            """.trimIndent()
        )
        assertTrue(event is OcEvent.PermissionAsked)
        assertEquals("edit", (event as OcEvent.PermissionAsked).title)
    }

    @Test
    fun `question asked with v2 schema parses id and question text`() {
        val event = parse(
            """
            {
              "type": "question.asked",
              "properties": {
                "id": "q_1",
                "sessionID": "ses_9",
                "questions": [
                  {
                    "question": "Which database should I use?",
                    "header": "Database",
                    "options": []
                  }
                ]
              }
            }
            """.trimIndent()
        )
        assertTrue(event is OcEvent.QuestionAsked)
        event as OcEvent.QuestionAsked
        assertEquals("q_1", event.requestId)
        assertEquals("ses_9", event.sessionId)
        assertEquals("Which database should I use?", event.prompt)
    }

    @Test
    fun `question asked with legacy requestID and prompt still parses`() {
        val event = parse(
            """
            {
              "type": "question.asked",
              "properties": {
                "requestID": "q_old",
                "sessionID": "ses_2",
                "prompt": "Proceed?"
              }
            }
            """.trimIndent()
        )
        assertTrue(event is OcEvent.QuestionAsked)
        event as OcEvent.QuestionAsked
        assertEquals("q_old", event.requestId)
        assertEquals("Proceed?", event.prompt)
    }

    @Test
    fun `session status busy and idle parse`() {
        val busy = parse(
            """{"type":"session.status","properties":{"sessionID":"ses_1","status":{"type":"busy"}}}"""
        )
        assertEquals(OcEvent.SessionBusy("ses_1"), busy)

        val idle = parse(
            """{"type":"session.status","properties":{"sessionID":"ses_1","status":{"type":"idle"}}}"""
        )
        assertEquals(OcEvent.SessionIdle("ses_1"), idle)
    }

    @Test
    fun `global event envelope is unwrapped`() {
        val event = parse(
            """
            {
              "directory": "/home/user/project",
              "payload": {
                "id": "evt_1",
                "type": "question.asked",
                "properties": {
                  "id": "q_1",
                  "sessionID": "ses_9",
                  "questions": [{"question": "Proceed?", "header": "Confirm", "options": []}]
                }
              }
            }
            """.trimIndent()
        )
        assertTrue(event is OcEvent.QuestionAsked)
        event as OcEvent.QuestionAsked
        assertEquals("ses_9", event.sessionId)
        assertEquals("Proceed?", event.prompt)
    }

    @Test
    fun `unrecognized event type becomes Unknown`() {
        val event = parse("""{"type":"pty.created","properties":{"info":{}}}""")
        assertTrue(event is OcEvent.Unknown)
    }

    @Test
    fun `permission replied parses id and session`() {
        val event = parse(
            """
            { "type": "permission.replied",
              "properties": { "sessionID": "ses_9", "requestID": "per_9" } }
            """.trimIndent()
        )
        assertTrue(event is OcEvent.PermissionReplied)
        event as OcEvent.PermissionReplied
        assertEquals("per_9", event.permissionId)
        assertEquals("ses_9", event.sessionId)
    }

    @Test
    fun `question replied parses as settled`() {
        val event = parse(
            """
            { "type": "question.replied",
              "properties": { "sessionID": "ses_9", "requestID": "req_9" } }
            """.trimIndent()
        )
        assertTrue(event is OcEvent.QuestionSettled)
        event as OcEvent.QuestionSettled
        assertEquals("req_9", event.requestId)
        assertEquals("ses_9", event.sessionId)
    }

    @Test
    fun `question rejected also parses as settled`() {
        val event = parse(
            """
            { "type": "question.rejected",
              "properties": { "sessionID": "ses_9", "requestID": "req_10" } }
            """.trimIndent()
        )
        assertTrue(event is OcEvent.QuestionSettled)
        assertEquals("req_10", (event as OcEvent.QuestionSettled).requestId)
    }

    @Test
    fun `session deleted parses session id`() {
        val event = parse(
            """
            { "type": "session.deleted",
              "properties": { "sessionID": "ses_7" } }
            """.trimIndent()
        )
        assertTrue(event is OcEvent.SessionDeleted)
        assertEquals("ses_7", (event as OcEvent.SessionDeleted).sessionId)
    }

    @Test
    fun `session deleted with info wrapper parses session id`() {
        val event = parse(
            """
            { "type": "session.deleted",
              "properties": { "info": { "id": "ses_8" } } }
            """.trimIndent()
        )
        assertTrue(event is OcEvent.SessionDeleted)
        assertEquals("ses_8", (event as OcEvent.SessionDeleted).sessionId)
    }

    @Test
    fun `session created and updated parse optional parent id from info`() {
        for (type in listOf("session.created", "session.updated")) {
            val event = parse(
                """
                { "type": "$type",
                  "properties": {
                    "sessionID": "ses_child",
                    "info": { "id": "ses_child", "title": "Sub task", "parentID": "ses_parent" }
                  } }
                """.trimIndent()
            )
            assertTrue(event is OcEvent.SessionUpdated)
            event as OcEvent.SessionUpdated
            assertEquals("ses_child", event.sessionId)
            assertEquals("Sub task", event.title)
            assertEquals("ses_parent", event.parentId)
        }
    }

    @Test
    fun `session created and updated tolerate missing or null parent id`() {
        val missing = parse(
            """
            { "type": "session.created",
              "properties": { "info": { "id": "ses_root", "title": "Root" } } }
            """.trimIndent()
        ) as OcEvent.SessionUpdated
        assertEquals("ses_root", missing.sessionId)
        assertEquals("Root", missing.title)
        assertNull(missing.parentId)

        val explicitNull = parse(
            """
            { "type": "session.updated",
              "properties": { "info": { "id": "ses_root", "title": "Renamed", "parentID": null } } }
            """.trimIndent()
        ) as OcEvent.SessionUpdated
        assertEquals("ses_root", explicitNull.sessionId)
        assertEquals("Renamed", explicitNull.title)
        assertNull(explicitNull.parentId)
    }
}
