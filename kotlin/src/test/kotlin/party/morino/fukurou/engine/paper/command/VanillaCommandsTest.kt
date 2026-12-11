package party.morino.fukurou.engine.paper.command

import net.kyori.adventure.key.Key
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import party.morino.fukurou.world.BlockPos
import party.morino.fukurou.world.Location
import party.morino.fukurou.world.Worlds

class VanillaCommandsTest {
    @Test
    @DisplayName("Teleport runs in the location's world")
    fun teleport() {
        val call = VanillaCommands.teleport("Alice", Location(0.5, -49.0, 0.5, 0f, 30f, Worlds.NETHER))
        assertEquals("execute in minecraft:the_nether run tp Alice 0.5 -49 0.5 0 30", call.command)
        assertEquals("Alice", call.player)
    }

    @Test
    @DisplayName("Give uses the item key and fill/setblock run in the world")
    fun giveAndBlocks() {
        assertEquals("give Alice minecraft:diamond 3", VanillaCommands.give("Alice", Key.key("diamond"), 3).command)
        assertEquals(
            "execute in minecraft:overworld run fill 0 -60 0 2 -58 2 minecraft:stone",
            VanillaCommands.fill(BlockPos(0, -60, 0), BlockPos(2, -58, 2), "minecraft:stone", Worlds.OVERWORLD).command,
        )
        assertEquals(
            "execute in minecraft:the_end run setblock 1 2 3 minecraft:oak_stairs[facing=east]",
            VanillaCommands.setBlock(BlockPos(1, 2, 3), "minecraft:oak_stairs[facing=east]", Worlds.END).command,
        )
    }

    @Test
    @DisplayName("Op and deop ignore 'Nothing changed'; the echo pattern escapes the command")
    fun opAndEcho() {
        assertEquals(listOf("Nothing changed"), VanillaCommands.op("Alice").ignore)
        assertEquals("deop Alice", VanillaCommands.deop("Alice").command)
        assertEquals(listOf("Nothing changed"), VanillaCommands.deop("Alice").ignore)
        val echo = VanillaCommands.issuedCommand("Alice", "st :thinking-face:")
        assertTrue(echo.containsMatchIn("[12:00:01 INFO]: Alice issued server command: /st :thinking-face:"))
    }

    @Test
    @DisplayName("Join and leave are read from the connection lines, not from the messages a plugin can hide or fake")
    fun joinAndLeave() {
        val joined = VanillaCommands.joined("Al")
        assertTrue(joined.containsMatchIn("[20:45:04 INFO]: Al[/127.0.0.1:42276] logged in with entity id 49 at ([minecraft:overworld]-6.5, -60.0, 8.5)"))
        assertFalse(joined.containsMatchIn("[20:45:04 INFO]: Hal[/127.0.0.1:42276] logged in with entity id 49 at"))
        assertFalse(joined.containsMatchIn("[20:45:04 INFO]: System chat: Al joined the game"))
        val left = VanillaCommands.left("Al")
        assertTrue(left.containsMatchIn("[20:45:10 INFO]: Al lost connection: Disconnected"))
        assertFalse(left.containsMatchIn("[20:45:10 INFO]: Hal lost connection: Disconnected"))
        assertFalse(left.containsMatchIn("[20:45:10 INFO]: System chat: Al left the game"))
    }

    @Test
    @DisplayName("Rotate teleports the player in place with trimmed yaw and pitch")
    fun rotate() {
        val call = VanillaCommands.rotate("Alice", 90f, -45.5f)
        assertEquals("execute as Alice at @s run tp @s ~ ~ ~ 90 -45.5", call.command)
        assertEquals("Alice", call.player)
        assertEquals("execute as Bob at @s run tp @s ~ ~ ~ 0 0.1", VanillaCommands.rotate("Bob", -0f, 0.1f).command)
        assertThrows<IllegalArgumentException> { VanillaCommands.rotate("Alice", Float.NaN, 0f) }
        assertThrows<IllegalArgumentException> { VanillaCommands.rotate("Alice", 0f, Float.POSITIVE_INFINITY) }
    }
}
