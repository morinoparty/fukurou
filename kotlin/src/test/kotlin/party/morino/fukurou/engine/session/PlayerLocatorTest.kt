package party.morino.fukurou.engine.session

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import party.morino.fukurou.engine.paper.command.VanillaCommands

class PlayerLocatorTest {
    private val joined = "[19:41:34 INFO]: Alice[/127.0.0.1:42276] logged in with entity id 49 at ([minecraft:overworld]-6.5, -60.0, 8.5)\n"
    private val left = "[19:41:43 INFO]: Alice lost connection: Disconnected\n"

    private fun onServer(log: String, player: String = "Alice"): Boolean =
        PlayerLocator.isPresent(log, VanillaCommands.joined(player), VanillaCommands.left(player))

    /** res と main のログから決まる居場所。 */
    private fun settled(res: String, main: String): String? =
        mapOf("res" to res, "main" to main).let { logs -> PlayerLocator.settled(logs.keys.toList()) { onServer(logs.getValue(it)) } }

    @Test
    @DisplayName("the last join or leave line decides whether the player is there")
    fun presence() {
        assertFalse(onServer("[19:40:00 INFO]: Done (3s)!\n"))
        assertTrue(onServer(joined))
        assertFalse(onServer(joined + left))
        assertTrue(onServer(joined + left + joined))
        assertFalse(onServer(joined, player = "Ali"))
        assertTrue(onServer(joined + "[19:41:50 INFO]: Bob lost connection: Disconnected\n"))
    }

    @Test
    @DisplayName("a move settles only when exactly one server has the player")
    fun settled() {
        assertEquals("res", settled(joined, ""))
        // 移動先の参加が元の退出より先に書かれた瞬間と、逆の瞬間
        assertNull(settled(joined, joined))
        assertNull(settled(joined + left, ""))
        assertEquals("main", settled(joined + left, joined))
        // 戻ってきた後と、抜けた後
        assertEquals("res", settled(joined + left + joined, joined + left))
        assertNull(settled(joined + left + joined + left, joined + left))
    }
}
