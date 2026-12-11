package party.morino.fukurou.engine.velocity

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import party.morino.fukurou.engine.paper.PaperApi
import party.morino.fukurou.error.SetupException
import party.morino.fukurou.server.paper.Paper
import party.morino.fukurou.server.paper.PaperChannel
import party.morino.fukurou.server.velocity.Velocity
import java.net.InetSocketAddress

class VelocityBuildsTest {
    private lateinit var server: HttpServer

    /** 2026-12 の fill の応答を短くしたもの。最新の版は SNAPSHOT で BETA のビルドしか無い。 */
    private val responses = mapOf(
        "/v" to """{"project":{"id":"velocity"},"versions":{"4.0.0":["4.3.2-SNAPSHOT","4.3.1","4.3.0"],"3.0.0":["3.5.1"]}}""",
        "/v/versions/4.3.2-SNAPSHOT/builds?channel=STABLE" to "[]",
        "/v/versions/4.3.2-SNAPSHOT/builds?channel=STABLE&channel=BETA" to """[{"id":56,"channel":"BETA"}]""",
        "/v/versions/4.3.1/builds?channel=STABLE" to """[{"id":45,"channel":"STABLE"}]""",
        "/v/versions/4.3.1" to """{"version":{"id":"4.3.1","java":{"version":{"minimum":25}}},"builds":[45]}""",
        "/v/versions/3.5.1/builds?channel=STABLE" to "[]",
        "/v/versions/3.5.1/builds/615" to """{"id":615,"channel":"RECOMMENDED"}""",
    )

    @BeforeEach
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v") { exchange ->
            val body = responses[exchange.requestURI.toString()]
            val bytes = (body ?: "{}").toByteArray()
            exchange.sendResponseHeaders(if (body == null) 404 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    private fun api() = PaperApi(projectUrl = "http://127.0.0.1:${server.address.port}/v")

    /** 選んだ版とビルド番号。 */
    private suspend fun select(type: Velocity): Pair<String, Int> = VelocityBuilds(api()).resolve(type).let { it.version to it.build.id }

    @Test
    @DisplayName("takes the newest version with a build in the accepted channel")
    fun newest() = runTest {
        val paper = Paper("26.3")
        assertEquals("4.3.1" to 45, select(Velocity(paper)))
        assertEquals("4.3.2-SNAPSHOT" to 56, select(Velocity(paper, channel = PaperChannel.Beta)))
        assertEquals(25, api().minimumJava("4.3.1"))
    }

    @Test
    @DisplayName("keeps a pinned version, and a pinned build in any channel")
    fun pinned() = runTest {
        val paper = Paper("26.3")
        assertEquals("4.3.1" to 45, select(Velocity(paper, version = "4.3.1")))
        assertEquals("3.5.1" to 615, select(Velocity(paper, version = "3.5.1", build = 615)))
        assertTrue("Velocity 3.5.1 has no build" in assertThrows<SetupException> { select(Velocity(paper, version = "3.5.1")) }.message.orEmpty())
        assertTrue("version 9.9" in assertThrows<SetupException> { select(Velocity(paper, version = "9.9")) }.message.orEmpty())
    }
}
