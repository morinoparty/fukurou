package party.morino.fukurou.agent

import net.kyori.adventure.key.Key
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.fail
import party.morino.fukurou.FukurouConfig
import party.morino.fukurou.error.UnsupportedCapabilityException
import party.morino.fukurou.eventually
import party.morino.fukurou.junit.GameServerExtension
import party.morino.fukurou.parallel
import party.morino.fukurou.plugin.PluginSource
import party.morino.fukurou.server.GameServer
import party.morino.fukurou.server.Isolation
import party.morino.fukurou.server.ServerSpec
import party.morino.fukurou.server.ServerType
import party.morino.fukurou.server.execute
import party.morino.fukurou.server.velocity.Velocity
import party.morino.fukurou.state.EntityQuery
import party.morino.fukurou.world.BlockPos
import kotlin.time.Duration.Companion.seconds

/** プレイヤーの無い Velocity と 2 台の Paper。どちらの Paper も、同じ名前のポートで HTTP サーバーを開く。 */
class NetworkAgentArena : GameServerExtension() {
    /** -Pfukurou.minecraftVersion が無ければ 1.21.4。 */
    override fun type(config: FukurouConfig): ServerType = Velocity.fromProperties(config, defaultVersion = "1.21.4")

    override fun ServerSpec.configure() {
        label = "agent-network"
        isolation = Isolation.None
        listOf("res", "main").forEach { name ->
            backend(name) {
                serverHeap = "1G"
                val api = port("api")
                file("plugins/FukurouE2eCompanion/config.yml", "http-port: $api\n")
                plugins { underTest(PluginSource.systemProperty("companion")) }
            }
        }
    }

    override suspend fun GameServer.onStarted() {
        backends.forEach { it.command("forceload add 0 0 15 15") }
    }
}

/** 後ろのサーバーごとのエージェントが混ざらないことを、クライアント無しで確かめる。プレイヤーの移動は e2eTest の NetworkTest が見る。 */
@ExtendWith(NetworkAgentArena::class)
class NetworkAgentTest {
    @Test
    @DisplayName("blocks, entities and plugin state belong to one backend")
    suspend fun state(network: GameServer) {
        val (res, main) = network.backends
        val at = BlockPos(4, 100, 4)
        main.setBlock(at, "minecraft:gold_block")
        main.command("summon minecraft:armor_stand 8 100 8 {NoGravity:1b,Tags:[\"network\"]}")
        main.execute<Map<String, String>, Unit>("e2e:set-flag", mapOf("value" to "main only"))
        main.run { InlineState.calls = 42 }

        assertEquals("main only", main.execute<String?>("e2e:get-flag"))
        assertEquals(42, main.run { InlineState.calls })
        assertEquals(1, main.entities(EntityQuery(tag = "network")).size)
        assertEquals(Key.key("minecraft:gold_block"), main.block(at).type)

        assertEquals(null, res.execute<String?>("e2e:get-flag"))
        assertEquals(0, res.run { InlineState.calls })
        assertTrue(res.entities(EntityQuery(tag = "network")).isEmpty(), "the armor stand is on res")
        assertEquals(Key.key("minecraft:air"), res.block(at).type)
    }

    @Test
    @DisplayName("events and logs of one backend do not reach the other")
    suspend fun events(network: GameServer) {
        val (res, main) = network.backends
        val (resMark, mainMark) = res.mark() to main.mark()
        res.events.record("RemoteServerCommandEvent").use { recorder ->
            main.events.expect("RemoteServerCommandEvent", 30.seconds, { it.string("command") == "say on main" }) { main.command("say on main") }
            main.awaitLog(Regex("on main"), after = mainMark)
            recorder.assertNone { it.string("command") == "say on main" }
            res.assertNoLog(Regex("on main"), after = resMark)
        }
    }

    @Test
    @DisplayName("parallel lanes work on both backends at once")
    suspend fun lanes(network: GameServer) {
        val (res, main) = network.backends
        // 同じ名前のポートでも、番号はサーバーごとに違う
        assertNotEquals(res.http("api").port, main.http("api").port)
        parallel {
            network.backends.forEach { server ->
                lane {
                    eventually { assertEquals(200, server.http("api").get("/health").status) }
                    server.awaitTicks(5)
                    server.execute<Map<String, String>, Unit>("e2e:set-flag", mapOf("key" to "lane", "value" to server.label))
                }
            }
        }
        for (server in listOf(res, main)) {
            assertEquals(server.label, server.execute<Map<String, String>, String?>("e2e:get-flag", mapOf("key" to "lane")))
        }
        assertNotEquals(res.label, main.label)
    }

    @Test
    @DisplayName("the proxy refuses server operations and names a backend to use")
    suspend fun proxy(network: GameServer) {
        val operations: Map<String, suspend () -> Any?> = mapOf(
            "command" to { network.command("say hi") },
            "setBlock" to { network.setBlock(BlockPos(0, 100, 0), "minecraft:stone") },
            "entities" to { network.entities() },
            "events" to { network.events.record("PlayerJoinEvent") },
            "execute" to { network.execute("e2e:online") },
            "run" to { network.run { } },
        )
        for ((name, operation) in operations) {
            try {
                operation()
            } catch (error: UnsupportedCapabilityException) {
                assertTrue("use server.backend(\"res\")" in error.message.orEmpty(), "$name: ${error.message}")
                continue
            }
            fail("$name worked on the proxy")
        }
    }
}
