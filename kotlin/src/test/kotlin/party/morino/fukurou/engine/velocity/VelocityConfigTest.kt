package party.morino.fukurou.engine.velocity

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import party.morino.fukurou.spi.model.BackendAddress

class VelocityConfigTest {
    @Test
    @DisplayName("lists every backend in order and lets players in only through the first")
    fun render() {
        val toml = VelocityConfig.render(
            "127.0.0.1",
            25565,
            20,
            listOf(BackendAddress("res", "127.0.0.1", 4001), BackendAddress("main", "127.0.0.1", 4002)),
        )
        assertEquals(
            """
            config-version = "2.9"
            bind = "127.0.0.1:25565"
            show-max-players = 20
            online-mode = false
            player-info-forwarding-mode = "modern"
            forwarding-secret-file = "forwarding.secret"
            [servers]
            res = "127.0.0.1:4001"
            main = "127.0.0.1:4002"
            try = ["res"]
            [forced-hosts]
            [advanced]
            login-ratelimit = 0
            failover-on-unexpected-server-disconnect = false

            """.trimIndent(),
            toml,
        )
    }
}
