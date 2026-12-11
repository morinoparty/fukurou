package party.morino.fukurou.e2e

import com.google.common.io.ByteStreams
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.plugin.messaging.PluginMessageListener
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.fail
import party.morino.fukurou.event.BukkitEvents
import party.morino.fukurou.eventually
import party.morino.fukurou.junit.annotation.FreshServer
import party.morino.fukurou.parallel
import party.morino.fukurou.server.GameServer
import party.morino.fukurou.server.execute
import party.morino.fukurou.state.EntityQuery
import party.morino.fukurou.world.BlockPos
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/** BungeeCord チャンネルで届いたメッセージを覚えるプラグインの代わり。サーバーの上に 1 つずつできる。 */
object ProxyMessages : PluginMessageListener {
    /** 届いた順の [サブチャンネル, 最初の文字列]。 */
    val received: MutableList<List<String>> = mutableListOf()

    override fun onPluginMessageReceived(channel: String, player: org.bukkit.entity.Player, message: ByteArray) {
        val input = ByteStreams.newDataInput(message)
        val subchannel = input.readUTF()
        // Forward で届くものは、文字列の前に長さが付く
        if (subchannel == "fukurou") input.readShort()
        received += listOf(subchannel, input.readUTF())
    }
}

/**
 * 2 人の本物のクライアントが、Velocity の後ろの 3 台の Paper に分かれて動く。1 人の移動そのものは NetworkTest が見る。
 * Xvfb などが要るので CI の e2e ジョブだけで実行する。最新の alpha では動かさない（NetworkTest と同じ）。
 *
 * 順番を決めているのは、前のテストが入口以外に残したものを、次のテストで確かめるため。
 */
@ExtendWith(PartyArena::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class NetworkPlayersTest {
    @Test
    @Order(1)
    @DisplayName("players on different servers keep their identity and only hear their own server")
    suspend fun `apart`(network: PartyArena) {
        val (alice, bob) = network.alice to network.bob
        val (lobby, survival, minigame) = network.server.backends
        alice.switchTo("survival")

        assertSame(survival, alice.currentServer)
        assertSame(lobby, bob.currentServer)
        assertEquals(setOf("Alice", "Bob"), network.server.players.map { it.name }.toSet())
        assertEquals(listOf(listOf("Bob"), listOf("Alice"), emptyList()), listOf(lobby, survival, minigame).map { it.players.map { player -> player.name } })
        // 転送された UUID と op が、どのサーバーでも宣言と同じ
        assertEquals(mapOf(bob.uuid to false), lobby.online())
        assertEquals(mapOf(alice.uuid to true), survival.online())

        val (aliceMark, bobMark) = alice.mark() to bob.mark()
        survival.command("say only survival")
        alice.awaitChat(Regex("only survival"), after = aliceMark)
        lobby.command("say only lobby")
        bob.awaitChat(Regex("only lobby"), after = bobMark)
        // プロキシは全員への Audience。これを受け取った後なら、上の放送が漏れていればもう届いている
        val everyone = Component.text("hello network")
        network.server.sendMessage(everyone)
        alice.awaitChat(everyone)
        bob.awaitChat(everyone)
        alice.assertNoChat(Regex("only lobby"), after = aliceMark)
        bob.assertNoChat(Regex("only survival"), after = bobMark)

        alice.screenshot("survival")
        bob.screenshot("lobby")
        // 次のテストのために、入口ではないサーバーに残す
        survival.setBlock(LEFTOVER, "minecraft:gold_block")
        survival.command("summon minecraft:armor_stand 2 -60 2 {Tags:[\"leftover\"]}")
        assertEquals(1, survival.entities(EntityQuery(tag = "leftover")).size)
        alice.give(DIAMOND)
        eventually { assertEquals(1, alice.state().count(DIAMOND)) }
    }

    @Test
    @Order(2)
    @DisplayName("the reset cleans every server, but not the inventory left on another one")
    suspend fun `reset`(network: PartyArena) {
        val survival = network.server.backend("survival")
        assertEquals(listOf("Alice", "Bob"), network.server.backend("lobby").players.map { it.name }.sorted())
        assertEquals(0, network.alice.state().count(DIAMOND), "diamonds on lobby")
        network.alice.switchTo("survival")
        assertEquals(AIR, survival.block(LEFTOVER).type)
        assertTrue(survival.entities(EntityQuery(tag = "leftover")).isEmpty(), "the armor stand is still there")
        assertEquals(1, network.alice.state().count(DIAMOND), "diamonds on survival")
    }

    @Test
    @Order(3)
    @FreshServer
    @DisplayName("a fresh network has nothing left on any server")
    suspend fun `fresh network`(network: PartyArena) {
        assertEquals(listOf("Alice", "Bob"), network.server.backend("lobby").players.map { it.name }.sorted())
        network.alice.switchTo("survival")
        assertEquals(0, network.alice.state().count(DIAMOND), "diamonds on survival")
    }

    @Test
    @Order(4)
    @DisplayName("two players switch at the same time and meet again")
    suspend fun `switching in parallel`(network: PartyArena) {
        val (alice, bob) = network.alice to network.bob
        val minigame = network.server.backend("minigame")
        parallel {
            lane { alice.switchTo("survival") }
            lane { bob.switchTo("minigame") }
        }
        assertSame(network.server.backend("survival"), alice.currentServer)
        assertSame(minigame, bob.currentServer)
        assertTrue(network.server.backend("lobby").players.isEmpty(), "nobody is on lobby")

        alice.switchTo("minigame")
        assertEquals(listOf("Alice", "Bob"), minigame.execute<List<String>>("e2e:online"))
        alice.chat("found you")
        bob.awaitChat(Regex("found you"))
    }

    @Test
    @Order(5)
    @DisplayName("a move is a quit on one server, a join on the other, and nothing on the third")
    suspend fun `events of a move`(network: PartyArena) {
        val (lobby, survival, minigame) = network.server.backends
        val types = arrayOf(BukkitEvents.PLAYER_JOIN, BukkitEvents.PLAYER_QUIT)
        val left = lobby.events.record(*types)
        val bystander = minigame.events.record(*types)
        survival.events.expect(BukkitEvents.PLAYER_JOIN, 30.seconds, { it.player == "Alice" }) { network.alice.switchTo("survival") }
        left.await(10.seconds) { it.simpleName == "PlayerQuitEvent" && it.player == "Alice" }
        left.assertNone { it.player == "Bob" }
        bystander.assertNone()
    }

    @Test
    @Order(6)
    @DisplayName("plugins reach the proxy and each other over plugin messaging")
    suspend fun `plugin messaging`(network: PartyArena) {
        val (lobby, survival) = network.server.backends
        network.alice.switchTo("survival")
        listOf(lobby, survival).forEach { server ->
            server.run {
                val plugin = Bukkit.getPluginManager().getPlugin("FukurouAgent")!!
                Bukkit.getMessenger().registerOutgoingPluginChannel(plugin, "BungeeCord")
                Bukkit.getMessenger().registerIncomingPluginChannel(plugin, "BungeeCord", ProxyMessages)
            }
        }
        try {
            survival.sendToProxy("Alice", "GetServer")
            eventually { assertEquals(listOf(listOf("GetServer", "survival")), survival.proxyMessages()) }
            // survival の Alice から lobby のプラグインへ。lobby には Bob が居るので届く
            survival.sendToProxy("Alice", "Forward", "lobby", "fukurou", payload = "from survival")
            eventually { assertEquals(listOf(listOf("fukurou", "from survival")), lobby.proxyMessages()) }
        } finally {
            listOf(lobby, survival).forEach { server ->
                server.run {
                    val plugin = Bukkit.getPluginManager().getPlugin("FukurouAgent")!!
                    Bukkit.getMessenger().unregisterIncomingPluginChannel(plugin, "BungeeCord", ProxyMessages)
                }
            }
        }
    }

    @Test
    @Order(7)
    @DisplayName("switchTo and awaitServer fail clearly when the player does not get there")
    suspend fun `failed moves`(network: PartyArena) {
        val alice = network.alice
        val lobby = network.server.backend("lobby")
        // 既に居るサーバーへは移動しない（クライアントに何も入力しない）
        val mark = alice.mark()
        alice.switchTo("lobby")
        alice.assertNoChat(Regex("already connected"), after = mark)

        val timeout = thrown<AssertionError> { alice.awaitServer("survival", 3.seconds) }
        assertTrue("Alice is on lobby" in timeout.message.orEmpty(), timeout.message)
        val unknown = thrown<IllegalArgumentException> { alice.switchTo("creative") }
        assertTrue("backends: lobby, survival, minigame" in unknown.message.orEmpty(), unknown.message)
        assertSame(lobby, alice.currentServer)
    }

    @Test
    @Order(8)
    @DisplayName("a player kicked from a server lands on the first one")
    suspend fun `kicked`(network: PartyArena) {
        network.alice.switchTo("survival")
        network.server.backend("survival").command("kick Alice game over")
        network.alice.awaitServer("lobby")
        // 戻された後も操作できる
        network.alice.sendCommand("time query day")
    }

    @Test
    @Order(9)
    @DisplayName("a player who leaves does not disturb a player on another server")
    suspend fun `leaving alone`(network: PartyArena) {
        val (alice, bob) = network.alice to network.bob
        val survival = network.server.backend("survival")
        alice.switchTo("survival")
        bob.leave()
        assertEquals(listOf("Alice"), survival.players.map { it.name })
        assertTrue(network.server.backend("lobby").players.isEmpty(), "nobody is on lobby")
        alice.sendCommand("time query day")
        bob.rejoin()
        assertSame(network.server.backend("lobby"), bob.currentServer)
        assertSame(survival, alice.currentServer)
    }

    /** サーバーが見ているプレイヤー（UUID → op か）。 */
    private suspend fun GameServer.online(): Map<UUID, Boolean> =
        run { HashMap(Bukkit.getOnlinePlayers().associate { it.uniqueId to it.isOp }) }

    /** player の接続で、BungeeCord チャンネルのメッセージをプロキシに送る。payload は Forward の中身。 */
    private suspend fun GameServer.sendToProxy(player: String, vararg words: String, payload: String? = null) {
        val parts = words.toList()
        run {
            val message = ByteStreams.newDataOutput().apply {
                parts.forEach(::writeUTF)
                payload?.let { text ->
                    val body = ByteStreams.newDataOutput().apply { writeUTF(text) }.toByteArray()
                    writeShort(body.size)
                    write(body)
                }
            }
            val plugin = Bukkit.getPluginManager().getPlugin("FukurouAgent")!!
            Bukkit.getPlayerExact(player)!!.sendPluginMessage(plugin, "BungeeCord", message.toByteArray())
        }
    }

    /** サーバーの ProxyMessages に届いたもの。 */
    private suspend fun GameServer.proxyMessages(): List<List<String>> = run { ArrayList(ProxyMessages.received) }

    /** block が T を投げることを確かめ、その例外を返す（suspend のまま呼ぶ）。 */
    private suspend inline fun <reified T : Throwable> thrown(crossinline block: suspend () -> Unit): T {
        try {
            block()
        } catch (error: Throwable) {
            if (error is T) return error
            throw error
        }
        fail("expected ${T::class.java.name} to be thrown")
    }

    private companion object {
        val DIAMOND: Key = Key.key("minecraft:diamond")
        val AIR: Key = Key.key("minecraft:air")

        /** テストが入口ではないサーバーに残すブロック（リセットするアリーナの中）。 */
        val LEFTOVER = BlockPos(3, -60, 3)
    }
}
