package party.morino.fukurou.engine.session

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import party.morino.fukurou.Fukurou
import party.morino.fukurou.FukurouConfig
import party.morino.fukurou.engine.client.PortableMc
import party.morino.fukurou.engine.paper.capability.PaperPlayerCommands
import party.morino.fukurou.engine.process.HostCheck
import party.morino.fukurou.error.FukurouException
import party.morino.fukurou.error.ServerUnavailableException
import party.morino.fukurou.error.UnsupportedCapabilityException
import party.morino.fukurou.junit.fixture.platform.FakePlatform
import party.morino.fukurou.player.PlayerProfile
import party.morino.fukurou.server.CommandResponse
import party.morino.fukurou.server.GameServer
import party.morino.fukurou.server.Isolation
import party.morino.fukurou.server.ServerType
import party.morino.fukurou.server.velocity.ProxyType
import party.morino.fukurou.spi.Capabilities
import party.morino.fukurou.spi.CommandChannel
import party.morino.fukurou.spi.PlatformServices
import party.morino.fukurou.spi.PlatformSession
import party.morino.fukurou.spi.ResponseCheck
import party.morino.fukurou.spi.ServerPlatform
import party.morino.fukurou.spi.capability.ResetPlanner
import party.morino.fukurou.spi.model.CommandCall
import party.morino.fukurou.spi.model.ProvisionRequest
import party.morino.fukurou.spi.model.Provisioned
import party.morino.fukurou.version.MinecraftVersion
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** プロキシのネットワークの起動・停止・記録を、シェルを起動する偽の種類で確かめる。Minecraft は使わない。 */
class NetworkInstanceTest {
    @TempDir
    lateinit var dir: Path

    /** 起動した順と、止まるよう頼まれた順（run id）。 */
    private val events = CopyOnWriteArrayList<String>()

    /** 受け取った起動の依頼（run id → 依頼）。 */
    private val requests = mutableMapOf<String, ProvisionRequest>()

    /** 準備完了の前に終わるサーバーの run id。 */
    private var broken: String? = null

    /** src/test/fake-client のスクリプトと共有するディレクトリ。 */
    private val state: Path = Path.of(System.getenv("FUKUROU_FAKE_CLIENT"))

    /** op のコマンドと、そのときまでに起動したクライアントの数。 */
    private val ops = CopyOnWriteArrayList<String>()

    private lateinit var fukurou: Fukurou
    private val originalProbe = HostCheck.probe

    @BeforeEach
    fun setUp() {
        HostCheck.probe = { null }
        state.toFile().deleteRecursively()
        Files.createDirectories(state)
        // ダウンロードする代わりに、偽のクライアントを portablemc として置く
        val portablemc = PortableMc.executable(dir.resolve("work/tools"))
        Files.createDirectories(portablemc.parent)
        Files.createSymbolicLink(portablemc, Path.of("src/test/fake-client/portablemc").toAbsolutePath())
        val properties = mapOf(
            "fukurou.acceptEula" to "true",
            "fukurou.workDir" to dir.resolve("work").toString(),
            "fukurou.outDir" to dir.resolve("out").toString(),
            "fukurou.serverJava" to "current",
        )
        fukurou = Fukurou(FukurouConfig.fromSources(properties, emptyMap()))
    }

    @AfterEach
    fun tearDown() {
        fukurou.close()
        HostCheck.probe = originalProbe
    }

    /** 偽のサーバー。サーバーのディレクトリに die を置くと終わり、TERM で終わると terminated を残す。 */
    private inner class Platform(
        override val type: ServerType,
        services: PlatformServices,
        private val fake: FakePlatform = FakePlatform(type, services),
    ) : ServerPlatform by fake {
        private var runId = ""

        override suspend fun requiredJava(): Int = Runtime.version().feature()

        override suspend fun provision(request: ProvisionRequest): Provisioned {
            runId = request.serverDir.parent.name
            events += "start $runId"
            requests[runId] = request
            val script = if (runId == broken) "exit 3" else {
                // in に書かれた行（偽のクライアントの参加と退出）をログに写す
                "trap 'echo terminated; exit 0' TERM; : > in; exec 3< in; echo 'Done (0.1s)!'; " +
                    "while [ ! -e stop ] && [ ! -e die ]; do while read -r line <&3; do echo \"\$line\"; done; sleep 0.05; done"
            }
            Files.writeString(state.resolve("dir-${runId.substringAfterLast('-')}"), request.serverDir.toAbsolutePath().toString())
            return fake.provision(request).copy(command = listOf("sh", "-c", script))
        }

        override fun openChannel(provisioned: Provisioned): CommandChannel? =
            if (type is ProxyType) null else FindingChannel(fake.openChannel(provisioned), runId.substringAfterLast('-'))

        override fun bind(session: PlatformSession): Capabilities = if (type is ProxyType) Capabilities.EMPTY else Capabilities.of(Planner, PaperPlayerCommands)

        override val responseCheck = ResponseCheck { _, response -> response == MISSING }

        override suspend fun requestStop(channel: CommandChannel?) {
            events += "stop $runId"
            if (type !is ProxyType) fake.requestStop(channel)
        }
    }

    /** "find <name>" に、そのプレイヤーが label に居なければバニラと同じ応答を返す経路。 */
    private inner class FindingChannel(private val fake: CommandChannel, private val label: String) : CommandChannel by fake {
        override suspend fun send(command: String): CommandResponse {
            if (command.startsWith("op ")) ops += "$label: $command (${starts().size} clients started)"
            val player = command.removePrefix("find ")
            val missing = player != command && state.resolve("at-$player").readText().trim() != label
            return if (missing) CommandResponse(command, MISSING) else fake.send(command)
        }
    }

    /** 参加者ごとに 1 つ、居なければ失敗するコマンドを送るリセット。 */
    private object Planner : ResetPlanner {
        override fun plan(participants: List<PlayerProfile>, reset: Isolation.Reset, keepLoaded: Boolean): List<CommandCall> =
            participants.map { CommandCall("find ${it.name}", player = it.name) }
    }

    private inner class Backend : ServerType {
        override val id = "fake"
        override val minecraftVersion = MinecraftVersion("26.3")

        override fun createPlatform(services: PlatformServices): ServerPlatform = Platform(this, services)
    }

    private inner class Proxy : ProxyType {
        override val backend: ServerType = Backend()
        override val id = "proxy"
        override val minecraftVersion = MinecraftVersion("26.3")

        override fun createPlatform(services: PlatformServices): ServerPlatform = Platform(this, services)
    }

    /** label ごとに run id を変える（run id は JVM の中で使い回せない）。 */
    private fun network(label: String, isolation: Isolation = Isolation.None) = fukurou.server(Proxy()) {
        this.label = label
        this.isolation = isolation
        startTimeout = 30.seconds
        backend("res")
        backend("main")
    }

    private fun result(runId: String): JsonObject =
        Json.parseToJsonElement(dir.resolve("out/$runId/result.json").readText()).jsonObject

    private fun JsonObject.string(name: String): String = getValue(name).jsonPrimitive.content

    @Test
    @DisplayName("starts the backends in order before the proxy, stops the proxy first, and records steps on the proxy")
    fun lifecycle() = runBlocking {
        val server = network("net-a").start()
        val (proxy, res, main) = listOf("proxy-26.3-net-a", "fake-26.3-net-a-res", "fake-26.3-net-a-main")
        assertEquals(listOf("start $res", "start $main", "start $proxy"), events)
        // プロキシは後ろのサーバーの接続先を、全員が同じ秘密を受け取る
        assertEquals(listOf("res", "main"), requests.getValue(proxy).backends.map { it.label })
        assertEquals(server.backend("main").joinAddress.port, requests.getValue(proxy).backends.last().port)
        val secret = requests.getValue(proxy).forwarding!!.secret
        assertTrue(requests.values.all { it.forwarding?.secret == secret })
        assertFalse(secret in requests.getValue(proxy).toString())
        // 秘密を置くディレクトリは、ほかのユーザーに読ませない
        for (request in requests.values) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(request.serverDir)))
        }

        assertSame(server.backends.first(), server.backend("res"))
        assertTrue("backends: res, main" in assertThrows<IllegalArgumentException> { server.backend("x") }.message.orEmpty())
        assertThrows<IllegalStateException> { server.backend("res").stop() }
        assertThrows<IllegalStateException> { server.backend("res").join(PlayerProfile("Alice")) }

        server.test("steps") {
            backend("main").command("say hi")
            backend("res").fixture("stage") { command("say stage") }
            val error = assertThrows<UnsupportedCapabilityException> { command("say hi") }
            assertTrue("use server.backend(\"res\")" in error.message.orEmpty(), error.message)
            assertThrows<UnsupportedCapabilityException> { currentTick() }
            assertThrows<UnsupportedCapabilityException> { time(0) }
        }
        server.stop()

        assertEquals(listOf("stop $proxy", "stop $res", "stop $main"), events.drop(3))
        // コマンド経路の無いプロキシは、60 秒待たずに TERM で止める
        assertTrue("terminated" in dir.resolve("out/$proxy/logs/sessions/0/server.log").readText())
        val test = result(proxy).getValue("tests").jsonArray.single().jsonObject
        assertEquals("passed", test.string("status"))
        val steps = test.getValue("steps").jsonArray.map { it.jsonObject }
        assertEquals(listOf("main: say hi", "res: say stage", "say hi"), steps.map { it.string("label") })
        assertEquals("stage", steps[1].string("fixture"))
        for (backend in listOf(res, main)) {
            val recorded = result(backend)
            assertEquals("passed", recorded.string("status"))
            assertTrue(recorded.getValue("tests").jsonArray.isEmpty())
            assertEquals("fake", recorded.getValue("minecraft").jsonObject.string("server"))
        }
    }

    @Test
    @DisplayName("a fresh server restarts every server of the network in the same order")
    fun freshServer() = runBlocking {
        val (proxy, res, main) = listOf("proxy-26.3-net-d", "fake-26.3-net-d-res", "fake-26.3-net-d-main")
        val starts = listOf("start $res", "start $main", "start $proxy")
        val stops = listOf("stop $proxy", "stop $res", "stop $main")
        val server = network("net-d", Isolation.FreshServer).start()
        server.test("first") {}
        val secret = requests.getValue(proxy).forwarding!!.secret
        server.test("second") { backend("main").command("say hi") }
        assertEquals(starts + stops + starts, events)
        // 2 回目のプロキシは、起動し直したサーバーの接続先と新しい秘密を受け取る
        assertEquals(server.backends.map { it.joinAddress.port }, requests.getValue(proxy).backends.map { it.port })
        assertFalse(secret == requests.getValue(proxy).forwarding!!.secret)
        server.stop()
        assertEquals(listOf(2, 2, 2), listOf(proxy, res, main).map { result(it).getValue("sessions").jsonArray.size })
    }

    @Test
    @DisplayName("a backend that does not start fails both results and stops what was running")
    fun brokenBackend() = runBlocking {
        broken = "fake-26.3-net-b-main"
        val error = assertThrows<FukurouException> { network("net-b").start() }
        assertTrue("backend main did not start" in error.message.orEmpty(), error.message)
        assertEquals(listOf("start fake-26.3-net-b-res", "start fake-26.3-net-b-main", "stop fake-26.3-net-b-res"), events)
        assertTrue("backend main" in result("proxy-26.3-net-b").getValue("failure").jsonObject.string("message"))
        assertEquals("server-start", result("fake-26.3-net-b-main").getValue("failure").jsonObject.string("phase"))
    }

    @Test
    @DisplayName("the death of one backend ends the whole network")
    fun deadBackend() = runBlocking {
        val server: GameServer = network("net-c").start()
        assertThrows<ServerUnavailableException> {
            server.test("dies") {
                val directory = requests.getValue("fake-26.3-net-c-main").serverDir
                Files.createFile(directory.resolve("die"))
                backend("res").awaitLog(Regex("never"), 30.seconds)
            }
        }
        assertTrue(events.containsAll(listOf("stop proxy-26.3-net-c", "stop fake-26.3-net-c-res")), events.toString())
        assertThrows<ServerUnavailableException> { server.test("after") {} }
        server.stop()
        val tests = result("proxy-26.3-net-c").getValue("tests").jsonArray.map { it.jsonObject.string("status") }
        assertEquals(listOf("failed", "skipped"), tests)
        assertEquals("server", result("proxy-26.3-net-c").getValue("failure").jsonObject.string("phase"))
        // 終わったサーバー自身の run も失敗になり、巻き込まれただけのサーバーはならない
        assertEquals("error", result("fake-26.3-net-c-main").string("status"))
        assertEquals("server", result("fake-26.3-net-c-main").getValue("failure").jsonObject.string("phase"))
        assertEquals("passed", result("fake-26.3-net-c-res").string("status"))
    }

    /** 記録されたテストの id → status。 */
    private fun statuses(runId: String): Map<String, String> =
        result(runId).getValue("tests").jsonArray.map { it.jsonObject }.associate { it.string("id") to it.string("status") }

    /** 偽のクライアントを起動した順。 */
    private fun starts(): List<String> = state.resolve("starts").let { if (it.exists()) it.readLines() else emptyList() }

    @Test
    @DisplayName("a client that dies between tests is relaunched, and does not stop another player's return to the first server")
    fun deadClientDuringReturn() = runBlocking {
        val server = network("net-e").start()
        val alice = server.join(PlayerProfile("Alice"))
        val bob = server.join(PlayerProfile("Bob"))
        server.test("bob-dies") {
            alice.switchTo("main")
            Runtime.getRuntime().exec(arrayOf("kill", "-9", state.resolve("pid-Bob").readText().trim())).waitFor()
        }
        server.test("after-bob") {
            // Alice は戻るだけで済み、Bob だけを起動し直す
            assertEquals(listOf("Alice", "Bob", "Bob"), starts())
            assertEquals(listOf("res", "res"), listOf(alice, bob).map { it.currentServer.label.substringAfterLast('-') })
            alice.switchTo("main")
            Files.writeString(state.resolve("on-switch"), "kill -9 $(cat $state/pid-Alice)")
        }
        server.test("after-alice") {
            assertEquals(listOf("Alice", "Bob", "Bob", "Alice"), starts())
            assertSame(server.backend("res"), alice.currentServer)
        }
        server.stop()
        assertEquals(mapOf("bob-dies" to "passed", "after-bob" to "passed", "after-alice" to "passed"), statuses("proxy-26.3-net-e"))
    }

    @Test
    @DisplayName("a server that dies while a player is sent back fails the run and skips the remaining tests")
    fun deadServerDuringReturn() = runBlocking {
        val server = network("net-f").start()
        val alice = server.join(PlayerProfile("Alice"))
        server.test("first") {
            alice.switchTo("main")
            Files.writeString(state.resolve("on-switch"), "touch \"$(cat $state/dir-main)/die\"")
        }
        assertThrows<ServerUnavailableException> { server.test("second") {} }
        server.stop()
        assertEquals(mapOf("first" to "passed", "second" to "skipped"), statuses("proxy-26.3-net-f"))
        for (run in listOf("proxy-26.3-net-f", "fake-26.3-net-f-main")) {
            assertEquals("server", result(run).getValue("failure").jsonObject.string("phase"), run)
        }
    }

    @Test
    @DisplayName("a player who leaves during the reset because of the previous test is relaunched and the reset runs again")
    fun movedDuringReset() = runBlocking {
        val server = network("net-g", Isolation.Reset(settle = Duration.ZERO, normalizeView = false)).start()
        server.join(PlayerProfile("Alice"))
        server.test("leaves-a-transfer-running") {
            // サーバーからは居なくなったが、ログにはまだ出ていない
            Files.writeString(state.resolve("at-Alice"), "main")
        }
        server.test("next") { assertEquals(listOf("Alice", "Alice"), starts()) }
        server.stop()
        assertEquals(mapOf("leaves-a-transfer-running" to "passed", "next" to "passed"), statuses("proxy-26.3-net-g"))
    }

    @Test
    @DisplayName("op = true applies on every server before the player joins, without a reset and again on a fresh server")
    fun declaredOp() = runBlocking {
        val server = network("net-h").start()
        val alice = server.join(PlayerProfile("Alice", op = true))
        server.join(PlayerProfile("Bob"))
        val joined = listOf("res: op Alice (0 clients started)", "main: op Alice (0 clients started)")
        assertEquals(joined, ops)
        server.test("rejoin") {
            alice.leave()
            alice.rejoin()
        }
        // op の一覧はサーバーに残っている
        assertEquals(joined, ops)
        server.stop()

        val fresh = network("net-i", Isolation.FreshServer).start()
        fresh.join(PlayerProfile("Alice", op = true))
        fresh.test("first") {}
        fresh.test("second") {}
        assertEquals(listOf(3, 3, 4, 4), ops.drop(2).map { it.substringAfter('(').substringBefore(' ').toInt() })
        fresh.stop()
    }

    private companion object {
        /** プレイヤーが居ないときのバニラの応答。 */
        const val MISSING = "No player was found"
    }
}
