package party.morino.fukurou.e2e

import com.google.common.io.ByteStreams
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.entity.Pig
import org.bukkit.event.EventHandler
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.fail
import party.morino.fukurou.eventually
import party.morino.fukurou.server.GameServer
import kotlin.math.abs

/** 参加と退出のメッセージを消すプラグインの代わり。サーバーの上に 1 つずつできる。 */
object HiddenMessages : Listener {
    @EventHandler
    fun join(event: PlayerJoinEvent) = event.joinMessage(null)

    @EventHandler
    fun quit(event: PlayerQuitEvent) = event.quitMessage(null)
}

/**
 * 1 つの本物のクライアントが、Velocity の後ろの 2 台の Paper の間を移動する。
 * Xvfb などが要るので CI の e2e ジョブだけで実行する。Velocity が未対応のことがある最新の alpha では動かさない。
 *
 * 順番を決めているのは、main に居るまま終わるテストの次のテストで、入口に戻されていることを確かめるため。
 */
@ExtendWith(NetworkArena::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class NetworkTest {
    @Test
    @Order(1)
    @DisplayName("switchTo moves the player and sends server-side operations to the server they are on")
    suspend fun `switching servers`(network: NetworkArena) {
        val alice = network.alice
        val res = network.server.backend("res")
        val main = network.server.backend("main")
        assertSame(res, alice.currentServer)
        assertEquals(listOf("Alice"), res.players.map { it.name })

        alice.switchTo("main")
        assertSame(main, alice.currentServer)
        assertTrue(res.players.isEmpty(), "players on res: ${res.players}")
        // main の RCON とエージェントに届く
        alice.teleport(3.5, -60.0, 3.5)
        eventually { assertEquals(3.5, alice.state().location.x, 0.1) }
        val greeting = Component.text("hello on main")
        alice.sendMessage(greeting)
        alice.awaitChat(greeting)
        alice.screenshot("main")

        // 着いた直後のクライアントの入力が失われない
        alice.switchTo("res")
        assertSame(res, alice.currentServer)
        alice.switchTo("main")
        assertSame(main, alice.currentServer)
        alice.sendCommand("time query day")
    }

    @Test
    @Order(2)
    @DisplayName("the player is back on the first server after a test that ended elsewhere")
    suspend fun `returns to the entry`(network: NetworkArena) {
        val alice = network.alice
        assertSame(network.server.backend("res"), alice.currentServer)
        // リセットの位置に立っている
        assertTrue(abs(alice.state().location.z + 8.5) < 0.5, "Alice is at ${alice.state().location}")
    }

    @Test
    @Order(3)
    @DisplayName("awaitServer sees a transfer started by a plugin")
    suspend fun `plugin transfer`(network: NetworkArena) {
        val alice = network.alice
        network.server.backend("res").connect("Alice", "main")
        alice.awaitServer("main")
        assertSame(network.server.backend("main"), alice.currentServer)
    }

    @Test
    @Order(4)
    @DisplayName("leave and rejoin bring the player back to the first server")
    suspend fun `leave and rejoin`(network: NetworkArena) {
        val alice = network.alice
        val res = network.server.backend("res")
        alice.switchTo("main")
        alice.leave()
        assertTrue(network.server.backends.all { it.players.isEmpty() }, "nobody is online")
        try {
            alice.state()
            fail("state() worked while Alice was away")
        } catch (error: IllegalStateException) {
            assertTrue("call rejoin()" in error.message.orEmpty(), error.message)
        }
        alice.rejoin()
        assertSame(res, alice.currentServer)
        alice.give(Key.key("minecraft:diamond"))
        eventually { assertTrue(alice.state().inventory.any { it?.type == Key.key("minecraft:diamond") }, "diamond") }
    }

    @Test
    @Order(5)
    @DisplayName("inline server code and a plugin's HTTP server see the player move between the servers")
    suspend fun `inline code and http across servers`(network: NetworkArena) {
        val alice = network.alice
        val name = alice.name
        val res = network.server.backend("res")
        val main = network.server.backend("main")
        val api = main.http("api")
        assertEquals("[]", eventually { api.get("/online") }.text)

        // res で Alice の隣に豚を出す。この豚は移動しない
        val pig = res.run {
            val player = Bukkit.getPlayerExact(name)!!
            player.world.spawn(player.location.add(2.0, 0.0, 0.0), Pig::class.java) { it.setAI(false) }.uniqueId
        }
        alice.switchTo("main")

        assertEquals("""["Alice"]""", api.get("/online").text)
        main.run {
            assertNotNull(Bukkit.getPlayerExact(name), "Alice on main")
            assertNull(Bukkit.getEntity(pig), "the pig on main")
        }
        res.run {
            assertNull(Bukkit.getPlayerExact(name), "Alice on res")
            assertNotNull(Bukkit.getEntity(pig), "the pig on res")
        }
        assertThrows<IllegalArgumentException> { res.http("api") }
    }

    @Test
    @Order(6)
    @DisplayName("a plugin that hides the join and quit messages does not hide the move")
    suspend fun `hidden messages`(network: NetworkArena) {
        val alice = network.alice
        val main = network.server.backend("main")
        network.server.backends.forEach { server ->
            server.run { Bukkit.getPluginManager().registerEvents(HiddenMessages, Bukkit.getPluginManager().getPlugin("FukurouAgent")!!) }
        }
        try {
            alice.switchTo("main")
            assertSame(main, alice.currentServer)
            main.assertNoLog(Regex("Alice joined the game"))
            alice.switchTo("res")
            main.assertNoLog(Regex("Alice left the game"))
        } finally {
            network.server.backends.forEach { server -> server.run { HandlerList.unregisterAll(HiddenMessages) } }
        }
    }

    @Test
    @Order(7)
    @DisplayName("a test may end while a transfer is still running")
    suspend fun `unfinished transfer`(network: NetworkArena) {
        network.server.backend("res").connect("Alice", "main")
    }

    @Test
    @Order(8)
    @DisplayName("the test after an unfinished transfer starts on the first server")
    suspend fun `after an unfinished transfer`(network: NetworkArena) {
        assertSame(network.server.backend("res"), network.alice.currentServer)
        assertTrue(abs(network.alice.state().location.z + 8.5) < 0.5, "Alice is at ${network.alice.state().location}")
    }

    /** プラグインと同じように、BungeeCord チャンネルでプロキシに転送を頼む。 */
    private suspend fun GameServer.connect(player: String, target: String) {
        run {
            // どのサーバーにもある、有効なプラグインとして送る
            val sender = Bukkit.getPluginManager().getPlugin("FukurouAgent")!!
            Bukkit.getMessenger().registerOutgoingPluginChannel(sender, "BungeeCord")
            val message = ByteStreams.newDataOutput().apply {
                writeUTF("Connect")
                writeUTF(target)
            }
            Bukkit.getPlayerExact(player)!!.sendPluginMessage(sender, "BungeeCord", message.toByteArray())
        }
    }
}
