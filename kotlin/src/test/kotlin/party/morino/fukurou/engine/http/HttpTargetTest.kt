package party.morino.fukurou.engine.http

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import party.morino.fukurou.http.HttpReply
import party.morino.fukurou.engine.process.FreePort
import party.morino.fukurou.engine.step.StepScope
import party.morino.fukurou.engine.test.StepHost
import party.morino.fukurou.engine.test.TestRun
import party.morino.fukurou.error.ClientDiedException
import party.morino.fukurou.error.HarnessTimeoutException
import party.morino.fukurou.error.ServerUnavailableException
import party.morino.fukurou.eventually
import party.morino.fukurou.http.HttpConnectionError
import party.morino.fukurou.result.ResultWriter
import party.morino.fukurou.result.RunRecorder
import party.morino.fukurou.result.event.PlannedTest
import party.morino.fukurou.result.model.enums.SessionKind
import party.morino.fukurou.result.model.enums.StepStatus
import party.morino.fukurou.result.model.run.FukurouInfo
import party.morino.fukurou.result.model.run.MinecraftInfo
import party.morino.fukurou.result.model.run.ResultV2
import party.morino.fukurou.result.model.step.HttpExchangeInfo
import party.morino.fukurou.result.model.step.StepResult
import party.morino.fukurou.result.model.suite.SelectionInfo
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class HttpTargetTest {
    /** Minecraft を使わないサーバーの代わり（AgentAccessTest と同じ）。 */
    private class FakeHost : StepHost {
        override val resultId: String = "paper-1.21.4-http"
        val recorder = RunRecorder(resultId, "test", MinecraftInfo("1.21.4"), FukurouInfo("dev", "5.0.4"), null, SelectionInfo(), writer = null)
        override val observer: RunRecorder get() = recorder
        override val harnessScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val logs: MutableList<String> = CopyOnWriteArrayList()

        override fun log(message: String) {
            logs += message
        }

        override fun warn(message: String) {
            logs += message
        }

        override fun checkClientsAlive() {}

        override fun deadClient(): ClientDiedException? = null

        override fun serverDied(error: ServerUnavailableException) {}
    }

    private val host = FakeHost()

    /** プラグインの HTTP サーバーの代わり。 */
    private val plugin = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also { it.start() }

    @AfterEach
    fun tearDown() {
        plugin.stop(0)
        host.harnessScope.cancel()
    }

    private fun target(port: Int = plugin.address.port, recordBodies: Boolean = true, checkServer: () -> Unit = {}) =
        HttpAccess(host, "api", port, recordBodies, checkServer)

    /** path への要求に handler で答える。 */
    private fun on(path: String, handler: (HttpExchange) -> Unit) {
        plugin.createContext(path) { exchange -> exchange.use(handler) }
    }

    private fun HttpExchange.reply(status: Int, body: ByteArray, contentType: String? = null) {
        contentType?.let { responseHeaders.add("Content-Type", it) }
        sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        responseBody.write(body)
    }

    private fun HttpExchange.reply(status: Int, body: String) = reply(status, body.toByteArray())

    /** テストの中で block を実行する（ステップを記録する）。 */
    private fun <T> inTest(timeout: Duration = 1.minutes, block: suspend () -> T): T {
        host.recorder.runPlanned(listOf(PlannedTest("A", "t", "t", "t", emptyList(), 0, "junit:A#t", "0")))
        host.recorder.sessionStarted(0, SessionKind.INITIAL)
        host.recorder.testStarted("t", 0, emptyList())
        return runBlocking(StepScope(TestRun(host, "t", 0, timeout))) { block() }
    }

    private fun steps(): List<StepResult> = host.recorder.build().tests.single().steps

    @Test
    @DisplayName("GET returns the status, headers and JSON body and records the exchange")
    fun get() {
        on("/health") {
            it.responseHeaders.add("X-Plugin", "yes")
            it.reply(200, """{"status":"ok"}""")
        }
        val reply = inTest { target().get("/health?token=q") }
        assertEquals(200, reply.status)
        assertEquals("yes", reply.header("x-plugin"))
        assertNull(reply.header("missing"))
        assertEquals("ok", reply.json().jsonObject["status"]!!.jsonPrimitive.content)

        val step = steps().single()
        assertEquals(listOf("server", "http", "GET api /health"), listOf(step.on, step.action, step.label))
        val url = "http://127.0.0.1:${plugin.address.port}/health?token=q"
        assertEquals(HttpExchangeInfo("GET", url, 200, null, """{"status":"ok"}"""), step.http)
        assertTrue(host.logs.none { "token=q" in it }, host.logs.toString())
    }

    @Test
    @DisplayName("POST sends the body as JSON unless a Content-Type is given")
    fun post() {
        val types = CopyOnWriteArrayList<String>()
        on("/echo") {
            types += it.requestHeaders.getFirst("Content-Type")
            it.reply(201, it.requestBody.readBytes())
        }
        val reply = inTest {
            target().post("/echo", "a=1", mapOf("content-type" to "text/plain"))
            target().post("/echo", """{"name":"梟"}""")
        }
        assertEquals(listOf("text/plain", "application/json"), types)
        assertEquals(201, reply.status)
        assertEquals("""{"name":"梟"}""", reply.text)
        assertEquals("""{"name":"梟"}""", steps().last().http?.requestBody)
    }

    @Test
    @DisplayName("Error statuses and redirects are replies, not exceptions")
    fun statuses() {
        on("/missing") { it.reply(404, "no") }
        on("/broken") { it.reply(500, "") }
        on("/moved") {
            it.responseHeaders.add("Location", "/missing")
            it.reply(302, "")
        }
        val statuses = inTest { listOf("/missing", "/broken", "/moved").map { target().get(it).status } }
        assertEquals(listOf(404, 500, 302), statuses)
        assertEquals(listOf(StepStatus.PASSED, StepStatus.PASSED, StepStatus.PASSED), steps().map { it.status })
    }

    @Test
    @DisplayName("The body is decoded with the charset of Content-Type, else UTF-8")
    fun charset() {
        on("/sjis") { it.reply(200, "動物".toByteArray(charset("Shift_JIS")), "text/plain; charset=\"Shift_JIS\"") }
        on("/unknown") { it.reply(200, "動物".toByteArray(), "text/plain; charset=nope") }
        on("/none") { it.reply(200, "動物") }
        val texts = inTest { listOf("/sjis", "/unknown", "/none").map { target().get(it).text } }
        assertEquals(listOf("動物", "動物", "動物"), texts)
    }

    @Test
    @DisplayName("json() on a body that is not JSON is an AssertionError with the body")
    fun notJson() {
        on("/html") { it.reply(502, "<html>bad gateway") }
        val reply = inTest { target().get("/html") }
        val error = assertThrows<AssertionError> { reply.json() }
        assertTrue("502" in error.message!! && "<html>bad gateway" in error.message!!, error.message)
        // 引用符の無い 1 語は kotlinx.serialization が値として読む
        for (body in listOf("OK", "<html>x</html>", "", "01", "[1, OK]", """{"a": OK}""")) {
            assertThrows<AssertionError>(body) { HttpReply(200, emptyMap(), body).json() }
        }
        for (body in listOf("\"OK\"", "true", "null", "-1.5e+3", "{}", """{"a": [0, "x", {"b": false}]}""")) {
            assertEquals(Json.parseToJsonElement(body), HttpReply(200, emptyMap(), body).json())
        }
    }

    @Test
    @DisplayName("A refused connection is a failed step without a status")
    fun refused() {
        val error = assertThrows<HttpConnectionError> { inTest { target(FreePort.next()).post("/x", "in") } }
        assertTrue("POST api /x" in error.message!!, error.message)
        val step = steps().single()
        assertEquals(StepStatus.FAILED, step.status)
        assertEquals("in", step.http?.requestBody)
        assertNull(step.http?.status)
        assertNull(step.http?.responseBody)
    }

    @Test
    @DisplayName("A timeout is HttpConnectionError and closes the connection, also while the body is arriving")
    fun timeout() {
        // ヘッダーと本文の途中まで送って黙るサーバー。相手が閉じたら（EOF）完了する
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
            val closed = CompletableFuture<Boolean>()
            thread(isDaemon = true) {
                silent.accept().use { socket ->
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nhalf".toByteArray())
                    val ended = runCatching { socket.getInputStream().readAllBytes() }
                    closed.complete(ended.isSuccess || ended.exceptionOrNull() is java.io.IOException)
                }
            }
            assertThrows<HttpConnectionError> { inTest { target(silent.localPort).request("GET", "/slow", timeout = 300.milliseconds) } }
            assertTrue(closed.get(5, TimeUnit.SECONDS))
            assertNull(steps().single().http?.status)
        }
    }

    @Test
    @DisplayName("The test's deadline stays a timeout of the test, not a connection error")
    fun testDeadline() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
            assertThrows<HarnessTimeoutException> { inTest(300.milliseconds) { target(silent.localPort).get("/slow") } }
        }
    }

    @Test
    @DisplayName("eventually retries until the plugin listens; its attempts only reach harness.log")
    fun eventuallyRetries() {
        var calls = 0
        on("/health") { it.reply(if (++calls < 3) 503 else 200, "x") }
        val dead = target(FreePort.next())
        var attempts = 0
        inTest {
            eventually(10.seconds, 10.milliseconds) {
                if (attempts++ == 0) dead.get("/health")
                assertEquals(200, target().get("/health").status)
            }
        }
        assertEquals(listOf("eventually"), steps().map { it.action })
        assertNull(steps().single().http)
        assertEquals(2, host.logs.count { it == "http: GET api /health: 503" }, host.logs.toString())
        assertEquals(1, host.logs.count { it == "http: GET api /health: 200" }, host.logs.toString())
    }

    @Test
    @DisplayName("A dead server is ServerUnavailableException, which eventually does not retry")
    fun deadServer() {
        var checks = 0
        val target = target(FreePort.next()) {
            checks++
            throw ServerUnavailableException("gone")
        }
        assertThrows<ServerUnavailableException> { inTest { eventually { target.get("/") } } }
        assertEquals(1, checks)
    }

    @Test
    @DisplayName("Headers are never recorded and bodies are cut at 4096 characters")
    fun recordedFields() {
        on("/token") { it.reply(200, "r".repeat(5000)) }
        val reply = inTest { target().post("/token", "b".repeat(5000), mapOf("Authorization" to "Bearer s3cret")) }
        assertEquals(5000, reply.text.length)
        val http = steps().single().http!!
        assertEquals(listOf(4096, 4096), listOf(http.requestBody?.length, http.responseBody?.length))
        val written = ResultWriter.JSON.encodeToString(ResultV2.serializer(), host.recorder.build())
        assertFalse("s3cret" in written || "Authorization" in written)
        assertTrue(host.logs.none { "s3cret" in it })
    }

    @Test
    @DisplayName("recordBodies = false keeps the bodies out of the results, the failures and the log")
    fun bodiesNotRecorded() {
        // JSON として読み始められる本文と、そうでない本文（解析の例外のメッセージに本文が入る）
        on("/token") { it.reply(200, """{"token":"s3cret-reply", oops}""") }
        on("/word") { it.reply(200, "s3cret-reply") }
        val paths = listOf("/token", "/word")
        val replies = inTest { paths.map { target(recordBodies = false).post(it, "s3cret-request") } }
        assertEquals("s3cret-reply", replies.last().text)
        for (reply in replies) {
            val error = assertThrows<AssertionError> { reply.json() }
            assertTrue("HTTP 200" in error.message!!, error.message)
            assertFalse("s3cret" in error.stackTraceToString(), error.stackTraceToString())
        }
        val urls = paths.map { "http://127.0.0.1:${plugin.address.port}$it" }
        assertEquals(urls.map { HttpExchangeInfo("POST", it, 200) }, steps().map { it.http })
        val written = ResultWriter.JSON.encodeToString(ResultV2.serializer(), host.recorder.build())
        assertFalse("s3cret" in written, written)
        assertTrue(host.logs.none { "s3cret" in it }, host.logs.toString())
    }

    @Test
    @DisplayName("Invalid requests fail before anything is sent, without the header value")
    fun invalid() {
        inTest {
            assertThrows<IllegalArgumentException> { runBlocking { target().get("health") } }
            assertThrows<IllegalArgumentException> { runBlocking { target().request("GET", "/", timeout = Duration.ZERO) } }
            val error = assertThrows<IllegalArgumentException> {
                runBlocking { target().get("/", mapOf("Authorization" to "Bearer s3cret\n")) }
            }
            assertTrue("Authorization" in error.message!! && "s3cret" !in error.stackTraceToString(), error.message)
        }
        assertEquals(emptyList<StepResult>(), steps())
    }
}
