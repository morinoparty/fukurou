package party.morino.fukurou.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import party.morino.fukurou.engine.agent.BlockCodec
import party.morino.fukurou.error.ServerTaskException
import party.morino.fukurou.eventually
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.Serializable
import java.util.Base64

/** ブロックの直列化（v3 ネットワーク設計 §2.2・§3）。 */
class ServerBlockTest {
    /** テストクラスのプロパティ（使うと this を捕まえる）。 */
    private val property = "property"

    private val loader = javaClass.classLoader

    /** 直列化できる値。 */
    private class OnlyOnServer : Serializable

    /** ラムダを ServerBlock にする（GameServer.run の引数と同じ変換）。 */
    private fun <R> block(block: ServerBlock<R>): ServerBlock<R> = block

    /** 直列化して復元したもの。 */
    private fun copy(block: ServerBlock<*>): ServerBlock<*> =
        ObjectInputStream(ByteArrayInputStream(Base64.getDecoder().decode(BlockCodec.encode(block)))).readObject() as ServerBlock<*>

    @Test
    @DisplayName("captured values are copied; changes to a captured var stay in the copy")
    fun captures() {
        val name = "Alice"
        var count = 1
        val sent = copy(block { "$name ${++count}" })
        assertEquals("Alice 2", sent.call())
        assertEquals(1, count)
    }

    @Test
    @DisplayName("capturing the test class fails before sending and says what to do")
    fun capturesThis() {
        val error = assertThrows<IllegalArgumentException> { BlockCodec.encode(block { property }) }
        val message = error.message.orEmpty()
        assertTrue("party.morino.fukurou.server.ServerBlockTest is not Serializable" in message, message)
        assertTrue("local val" in message, message)
    }

    @Test
    @DisplayName("names the class that contains the block, also inside a suspend lambda")
    fun writtenIn() {
        assertEquals("ServerBlockTest", BlockCodec.writtenIn(block { 1 }))
        val nested = runBlocking { eventually { block { 1 } } }
        assertEquals("ServerBlockTest", BlockCodec.writtenIn(nested))
    }

    @Test
    @DisplayName("decodes null and Unit, and explains a value that the test JVM cannot read")
    fun decode() {
        assertNull(BlockCodec.decode(buildJsonObject { put("value", JsonNull); put("unit", false) }, loader))
        assertEquals(Unit, BlockCodec.decode(buildJsonObject { put("value", JsonNull); put("unit", true) }, loader))
        // サーバーにしか無いクラスの代わりに、直列化した後でクラス名を書き換える
        val bytes = ByteArrayOutputStream().also { out -> ObjectOutputStream(out).use { it.writeObject(OnlyOnServer()) } }.toByteArray()
        val renamed = String(bytes, Charsets.ISO_8859_1).replace("OnlyOnServer", "OnlyOnServeX").toByteArray(Charsets.ISO_8859_1)
        val value = Base64.getEncoder().encodeToString(renamed)
        val error = assertThrows<ServerTaskException> { BlockCodec.decode(buildJsonObject { put("value", value); put("unit", false) }, loader) }
        assertEquals("run", error.task)
        assertTrue("cannot be read in the test JVM" in error.message.orEmpty(), error.message)
    }

    @Test
    @DisplayName("the classpath has only existing absolute paths and contains this test")
    fun classpath() {
        assertTrue(BlockCodec.classpath.all { File(it).isAbsolute && File(it).exists() })
        val own = File(javaClass.protectionDomain.codeSource.location.toURI()).path
        assertTrue(own in BlockCodec.classpath, "$own is not in ${BlockCodec.classpath}")
    }
}
