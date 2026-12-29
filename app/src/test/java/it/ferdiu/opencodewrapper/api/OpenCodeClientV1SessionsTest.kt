package it.ferdiu.opencodewrapper.api

import it.ferdiu.opencodewrapper.data.ServerConfig
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpenCodeClientV1SessionsTest {

    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() = server.shutdown()

    private fun client(): OpenCodeClientV1 =
        OpenCodeClientV1(
            ServerConfig(baseUrl = server.url("/").toString().trimEnd('/'), authHeaderValue = null),
            rest = OkHttpClient(),
            sse = OkHttpClient(),
        )

    @Test
    fun `list projects maps id worktree and basename label`() = runTest {
        server.enqueue(MockResponse().setBody(
            """
            [
              { "id": "abc", "worktree": "/home/dev/shop-api", "vcs": "git", "icon": { "color": "mint" } },
              { "id": "global", "worktree": "/" }
            ]
            """.trimIndent()
        ))
        val projects = client().listProjects()
        assertEquals(
            listOf(OcProject("abc", "/home/dev/shop-api", "shop-api", iconColor = "mint"), OcProject("global", "/", "Global", iconColor = null)),
            projects
        )
    }

    @Test
    fun `list sessions maps id title directory and project basename`() = runTest {
        server.enqueue(MockResponse().setBody(
            """
            [
              { "id": "ses_1", "title": "Fix login bug", "directory": "/home/dev/shop-api", "time": { "updated": 200 } },
              { "id": "ses_2", "title": null, "directory": "/home/dev/blog" }
            ]
            """.trimIndent()
        ))
        val sessions = client().listSessions(directory = "/home/dev/shop-api")
        assertEquals(2, sessions.size)
        assertEquals(OcSession("ses_1", "Fix login bug", "shop-api", "/home/dev/shop-api", 200L), sessions[0])
        assertEquals(OcSession("ses_2", null, "blog", "/home/dev/blog", 0L), sessions[1])
        val recorded = server.takeRequest()
        assertEquals("/session", recorded.requestUrl!!.encodedPath)
        assertEquals("/home/dev/shop-api", recorded.requestUrl!!.queryParameter("directory"))
    }

    @Test
    fun `list sessions filters out sub-agent and archived sessions`() = runTest {
        server.enqueue(MockResponse().setBody(
            """
            [
              { "id": "ses_sub", "title": "Sub task", "directory": "/home/dev/shop-api", "parentID": "ses_parent" },
              { "id": "ses_arch", "title": "Old work", "directory": "/home/dev/shop-api", "time": { "updated": 1, "archived": 2 } },
              { "id": "ses_clean", "title": "Fix login bug", "directory": "/home/dev/shop-api", "parentID": null, "time": { "updated": 3 } }
            ]
            """.trimIndent()
        ))
        val sessions = client().listSessions(directory = "/home/dev/shop-api")
        assertEquals(listOf("ses_clean"), sessions.map { it.id })
    }

    @Test
    fun `list session statuses maps ids to type scoped by directory`() = runTest {
        server.enqueue(MockResponse().setBody(
            """
            { "ses_1": { "type": "busy" }, "ses_2": { "type": "idle" } }
            """.trimIndent()
        ))
        val statuses = client().listSessionStatuses("/home/dev/shop-api")
        assertEquals(mapOf("ses_1" to "busy", "ses_2" to "idle"), statuses)
        val recorded = server.takeRequest()
        assertEquals("/session/status", recorded.requestUrl!!.encodedPath)
        assertEquals("/home/dev/shop-api", recorded.requestUrl!!.queryParameter("directory"))
    }

    @Test
    fun `list session statuses empty on http error`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        assertEquals(emptyMap<String, String>(), client().listSessionStatuses("/home/dev/shop-api"))
    }

    @Test
    fun `list session statuses empty on malformed body`() = runTest {
        server.enqueue(MockResponse().setBody("not json"))
        assertEquals(emptyMap<String, String>(), client().listSessionStatuses(null))
    }

    @Test
    fun `last message comes from final array element with text`() = runTest {
        server.enqueue(MockResponse().setBody(
            """
            [
              { "info": { "role": "user" }, "parts": [ { "type": "text", "text": "hi" } ] },
              { "info": { "role": "assistant" }, "parts": [ { "type": "text", "text": "all done" } ] }
            ]
            """.trimIndent()
        ))
        assertEquals(SessionMessage(false, "all done"), client().getLastMessage("ses_1", "/home/dev/shop-api"))
        val recorded = server.takeRequest()
        assertEquals("/session/ses_1/message", recorded.requestUrl!!.encodedPath)
        assertEquals("/home/dev/shop-api", recorded.requestUrl!!.queryParameter("directory"))
    }

    @Test
    fun `last message null when nothing readable`() = runTest {
        server.enqueue(MockResponse().setBody("[]"))
        assertNull(client().getLastMessage("ses_1", null))
    }

    @Test
    fun `send prompt posts text parts and reports success`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        assertTrue(client().sendPrompt("ses_1", "hello from the car", "/home/dev/shop-api"))
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/session/ses_1/message", recorded.requestUrl!!.encodedPath)
        assertEquals("/home/dev/shop-api", recorded.requestUrl!!.queryParameter("directory"))
        assertTrue(recorded.body.readUtf8().contains("hello from the car"))
    }

    @Test
    fun `send prompt false on server error`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        assertFalse(client().sendPrompt("ses_1", "x", null))
    }

    @Test
    fun `pending permissions map id and label filtered by session id`() = runTest {
        server.enqueue(MockResponse().setBody(
            """
            [
              { "id": "per_1", "sessionID": "ses_1", "permission": "bash", "patterns": ["rm -rf build/"] },
              { "id": "per_9", "sessionID": "ses_other", "permission": "bash", "patterns": ["other"] },
              { "id": "per_2", "sessionID": "ses_1", "permission": "edit", "patterns": [] }
            ]
            """.trimIndent()
        ))
        val pending = client().listPendingPermissions("ses_1", "/home/dev/shop-api")
        assertEquals(listOf(PendingPermission("per_1", "bash: rm -rf build/"), PendingPermission("per_2", "edit")), pending)
        val recorded = server.takeRequest()
        assertEquals("/permission", recorded.requestUrl!!.encodedPath)
        assertEquals("/home/dev/shop-api", recorded.requestUrl!!.queryParameter("directory"))
    }

    @Test
    fun `pending permission label joins all patterns`() = runTest {
        server.enqueue(MockResponse().setBody(
            """
            [
              { "id": "per_1", "sessionID": "ses_1", "permission": "bash", "patterns": ["rm -rf build/", "echo hi"] }
            ]
            """.trimIndent()
        ))
        val pending = client().listPendingPermissions("ses_1", null)
        assertEquals(listOf(PendingPermission("per_1", "bash: rm -rf build/, echo hi")), pending)
    }

    @Test
    fun `pending permissions empty when none`() = runTest {
        server.enqueue(MockResponse().setBody("[]"))
        assertEquals(emptyList<PendingPermission>(), client().listPendingPermissions("ses_1", null))
    }

    @Test
    fun `pending permissions empty on http error`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        assertEquals(emptyList<PendingPermission>(), client().listPendingPermissions("ses_1", null))
    }

    @Test
    fun `pending questions map request id and first question text filtered by session id`() = runTest {
        server.enqueue(MockResponse().setBody(
            """
            [
              { "id": "req_1", "sessionID": "ses_1", "questions": [ { "question": "Which database?", "header": "DB" } ] },
              { "id": "req_9", "sessionID": "ses_other", "questions": [ { "question": "Other?", "header": "Other" } ] },
              { "id": "req_2", "sessionID": "ses_1", "questions": [ { "question": "Deploy now?", "header": "Deploy" } ] }
            ]
            """.trimIndent()
        ))
        val pending = client().listPendingQuestions("ses_1", "/home/dev/shop-api")
        assertEquals(
            listOf(PendingQuestion("req_1", "Which database?"), PendingQuestion("req_2", "Deploy now?")),
            pending,
        )
        val recorded = server.takeRequest()
        assertEquals("/question", recorded.requestUrl!!.encodedPath)
        assertEquals("/home/dev/shop-api", recorded.requestUrl!!.queryParameter("directory"))
    }

    @Test
    fun `pending question prompt prefers request id and falls back to header then message`() = runTest {
        server.enqueue(MockResponse().setBody(
            """
            [
              { "requestID": "req_1", "sessionID": "ses_1", "questions": [ { "header": "Only a header" } ] },
              { "id": "req_2", "sessionID": "ses_1", "prompt": "Explicit prompt", "questions": [ { "question": "Ignored?" } ] },
              { "id": "req_3", "sessionID": "ses_1", "message": "Legacy message", "questions": [] }
            ]
            """.trimIndent()
        ))
        assertEquals(
            listOf(
                PendingQuestion("req_1", "Only a header"),
                PendingQuestion("req_2", "Explicit prompt"),
                PendingQuestion("req_3", "Legacy message"),
            ),
            client().listPendingQuestions("ses_1", null),
        )
    }

    @Test
    fun `pending questions empty on http error`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        assertEquals(emptyList<PendingQuestion>(), client().listPendingQuestions("ses_1", null))
    }

    @Test
    fun `pending questions empty on malformed body`() = runTest {
        server.enqueue(MockResponse().setBody("not json"))
        assertEquals(emptyList<PendingQuestion>(), client().listPendingQuestions("ses_1", null))
    }

    @Test
    fun `session snapshot maps parent id and tolerates json nulls`() = runTest {
        server.enqueue(MockResponse().setBody(
            """
            { "id": "ses_child", "title": "Sub task", "parentID": "ses_parent",
              "status": { "type": "busy" } }
            """.trimIndent()
        ))
        assertEquals(
            SessionSnapshot("ses_child", "Sub task", "busy", "ses_parent"),
            client().getSessionSnapshot("ses_child"),
        )

        server.enqueue(MockResponse().setBody(
            """
            { "id": "ses_root", "title": null, "parentID": null,
              "status": { "type": "idle" } }
            """.trimIndent()
        ))
        assertEquals(
            SessionSnapshot("ses_root", null, "idle", null),
            client().getSessionSnapshot("ses_root"),
        )

        server.enqueue(MockResponse().setBody(
            """
            { "id": "ses_legacy", "title": "No parent field",
              "status": { "type": "retry" } }
            """.trimIndent()
        ))
        assertEquals(
            SessionSnapshot("ses_legacy", "No parent field", "retry", null),
            client().getSessionSnapshot("ses_legacy"),
        )
    }
}
