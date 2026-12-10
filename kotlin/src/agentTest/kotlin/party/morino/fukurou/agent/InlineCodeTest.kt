package party.morino.fukurou.agent

import net.kyori.adventure.key.Key
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.EntityType
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import party.morino.fukurou.e2e.companion.FukurouE2eCompanionPlugin
import party.morino.fukurou.error.HarnessTimeoutException
import party.morino.fukurou.error.ServerAssertionError
import party.morino.fukurou.error.ServerTaskException
import party.morino.fukurou.eventually
import party.morino.fukurou.server.GameServer
import party.morino.fukurou.world.BlockPos
import java.io.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** サーバー側に残る状態（テストの JVM の同じ object とは別の実体）。 */
object InlineState {
    var retries: Int = 0
    var calls: Int = 0
    var slowDone: Boolean = false
}

/** ブロックから返す値。 */
data class Spawned(val id: UUID, val tags: List<String>, val at: BlockTriple) : Serializable

/** 座標。 */
data class BlockTriple(val x: Int, val y: Int, val z: Int) : Serializable

/** トップレベルの関数もサーバーで動く。 */
private fun spawnStand(tag: String): Spawned {
    val world = Bukkit.getWorlds().first()
    val stand = world.spawnEntity(Location(world, 4.5, 100.0, 20.5), EntityType.ARMOR_STAND) as ArmorStand
    stand.setGravity(false)
    stand.addScoreboardTag(tag)
    val at = stand.location
    return Spawned(stand.uniqueId, stand.scoreboardTags.toList(), BlockTriple(at.blockX, at.blockY, at.blockZ))
}

/** 本物の Paper の上で `server.run { }` を確かめる（v3 ネットワーク設計 §2.2・§6）。 */
@ExtendWith(AgentArena::class)
class InlineCodeTest {
    @Test
    @DisplayName("run calls the Bukkit API on the main thread and returns the value")
    suspend fun bukkitApi(server: GameServer) {
        assertTrue(server.run { Bukkit.isPrimaryThread() })
        val x = 4
        val placed = server.run {
            val block = Bukkit.getWorlds().first().getBlockAt(x, 100, 4)
            block.type = Material.GOLD_BLOCK
            block.type.name
        }
        assertEquals("GOLD_BLOCK", placed)
        assertEquals(Key.key("minecraft:gold_block"), server.block(BlockPos(4, 100, 4)).type)
    }

    @Test
    @DisplayName("other users cannot read the server directory, which holds the agent token and the RCON password")
    suspend fun privateDirectory(server: GameServer) {
        val permissions = server.run { PosixFilePermissions.toString(Files.getPosixFilePermissions(Path.of("").toAbsolutePath())) }
        assertEquals("rwx------", permissions)
    }

    @Test
    @DisplayName("run returns Serializable objects, Unit and null")
    suspend fun values(server: GameServer) {
        val tag = "fukurou-inline"
        val spawned = server.run { spawnStand(tag) }
        assertEquals(listOf(tag), spawned.tags)
        assertEquals(BlockTriple(4, 100, 20), spawned.at)
        val id = spawned.id
        assertTrue(server.run { Bukkit.getEntity(id) is ArmorStand })
        val unit: Unit = server.run { Bukkit.getEntity(id)!!.remove() }
        assertEquals(Unit, unit)
        assertNull(server.run { Bukkit.getPlayerExact("Nobody")?.name })
    }

    @Test
    @DisplayName("the plugin's classes are the ones that run on the server")
    suspend fun pluginClasses(server: GameServer) {
        // テストのクラスパスにも同じ jar があるが、サーバーが読み込んだクラスでなければ getPlugin は投げる
        val name = server.run { JavaPlugin.getPlugin(FukurouE2eCompanionPlugin::class.java).name }
        assertEquals("FukurouE2eCompanion", name)
    }

    @Test
    @DisplayName("an AssertionError on the server is ServerAssertionError, which eventually retries")
    suspend fun assertions(server: GameServer) {
        val expected = 3
        val error = thrown<ServerAssertionError> { server.run { assertEquals(expected, 1 + 1, "sum") } }
        assertTrue("sum" in error.message.orEmpty() && "expected: <3> but was: <2>" in error.message.orEmpty(), error.message)
        assertEquals("org.opentest4j.AssertionFailedError", error.remoteType)

        val reached = eventually(20.seconds, 50.milliseconds) {
            server.run {
                InlineState.retries++
                assertEquals(expected, InlineState.retries)
                InlineState.retries
            }
        }
        assertEquals(3, reached)
        assertEquals(0, InlineState.retries, "the test JVM has its own InlineState")
    }

    @Test
    @DisplayName("Kotlin's assert() is enabled on the server")
    suspend fun kotlinAssert(server: GameServer) {
        val sum = 1 + 1
        val error = thrown<ServerAssertionError> { server.run { assert(sum == 3) { "sum is $sum" } } }
        assertEquals("sum is 2", error.message)
    }

    @Test
    @DisplayName("a block that is still running after its timeout says so")
    suspend fun timeout(server: GameServer) {
        val error = thrown<HarnessTimeoutException> {
            server.run(300.milliseconds) {
                Thread.sleep(1_000)
                InlineState.slowDone = true
            }
        }
        assertTrue("still running on the main thread after 300 ms" in error.message.orEmpty(), error.message)
        assertTrue(server.run { InlineState.slowDone })
    }

    @Test
    @DisplayName("another exception is ServerTaskException with the test's line in the server stack trace")
    suspend fun exceptions(server: GameServer) {
        val line = Throwable().stackTrace.first().lineNumber + 2
        val error = thrown<ServerTaskException> {
            server.run { throw IllegalStateException("boom") }
        }
        assertEquals("run", error.task)
        assertEquals("java.lang.IllegalStateException", error.remoteType)
        assertTrue("boom" in error.message.orEmpty(), error.message)
        assertTrue("InlineCodeTest.kt:$line" in error.remoteStackTrace.orEmpty(), error.remoteStackTrace)
        assertTrue("InlineCodeTest.kt:$line" in error.cause?.message.orEmpty(), "the cause shows the server stack trace")
    }

    @Test
    @DisplayName("a Bukkit object cannot be returned")
    suspend fun unserializableResult(server: GameServer) {
        val error = thrown<ServerTaskException> {
            // 値を受けないと、ブロックの型が Unit と推論されて何も返らない
            val world = server.run { Bukkit.getWorlds().first() }
            assertEquals(null, world)
        }
        assertEquals("java.io.NotSerializableException", error.remoteType)
        assertTrue("return only the values the test needs" in error.message.orEmpty(), error.message)
    }

    @Test
    @DisplayName("an object keeps its state between blocks")
    suspend fun objectState(server: GameServer) {
        server.run { InlineState.calls = 41 }
        assertEquals(42, server.run { ++InlineState.calls })
        assertEquals(0, InlineState.calls)
    }

    /** block が T を投げることを確かめ、その例外を返す（suspend のまま呼ぶ）。 */
    private suspend inline fun <reified T : Throwable> thrown(crossinline block: suspend () -> Unit): T {
        try {
            block()
        } catch (error: Throwable) {
            if (error is T) return error
            throw error
        }
        throw AssertionError("expected ${T::class.java.name} to be thrown")
    }
}
