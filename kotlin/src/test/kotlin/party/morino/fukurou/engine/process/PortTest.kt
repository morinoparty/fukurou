package party.morino.fukurou.engine.process

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import party.morino.fukurou.error.SetupException
import party.morino.fukurou.server.ServerSpec
import party.morino.fukurou.server.paper.Paper
import java.net.ServerSocket

class PortTest {
    @Test
    @DisplayName("port() returns one number per name, outside the range Linux assigns")
    fun perName() {
        val spec = ServerSpec(Paper("1.21.11"))
        val api = spec.port("api")
        assertEquals(api, spec.port("api"))
        val others = listOf(spec.port("admin-api"), ServerSpec(Paper("1.21.11")).port("api"))
        assertTrue((others + api).all { it in 20_000..29_999 })
        others.forEach { assertNotEquals(api, it) }
        assertEquals(setOf("api", "admin-api"), spec.ports.keys)
    }

    @Test
    @DisplayName("port() rejects names that are not kebab case")
    fun names() {
        val spec = ServerSpec(Paper("1.21.11"))
        for (name in listOf("", "Api", "a_b", "a-")) assertThrows<SetupException>(name) { spec.port(name) }
    }

    @Test
    @DisplayName("reserve() skips ports in use and ports it already gave out")
    fun skips() {
        val free = FreePort.next()
        ServerSocket(0).use { used ->
            assertEquals(free, FreePort.reserve(listOf(used.localPort, free)))
            assertThrows<SetupException> { FreePort.reserve(listOf(used.localPort, free)) }
        }
    }
}
