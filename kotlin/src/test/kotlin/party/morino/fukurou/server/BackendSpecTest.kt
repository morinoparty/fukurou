package party.morino.fukurou.server

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import party.morino.fukurou.Fukurou
import party.morino.fukurou.FukurouConfig
import party.morino.fukurou.error.SetupException
import party.morino.fukurou.plugin.PluginSource
import party.morino.fukurou.server.paper.Paper
import party.morino.fukurou.server.paper.PaperChannel
import party.morino.fukurou.server.velocity.Velocity
import kotlin.time.Duration.Companion.seconds

/** プロキシのネットワークの宣言（何も起動しない）。 */
class BackendSpecTest {
    private val fukurou = Fukurou(FukurouConfig.fromSources(emptyMap(), emptyMap()))
    private val velocity = Velocity(Paper("26.3"))

    /** 宣言が SetupException になり、メッセージに text を含む。 */
    private fun assertRejected(text: String, type: ServerType = velocity, configure: ServerSpec.() -> Unit) {
        val error = assertThrows<SetupException> { fukurou.server(type, configure) }
        assertTrue(text in error.message.orEmpty(), error.message)
    }

    @Test
    @DisplayName("backends keep their order, get the network's label and isolation, and default to the Paper heap")
    fun definition() {
        val definition = fukurou.server(velocity) {
            isolation = Isolation.None
            backend("res") { serverHeap = "1G" }
            backend("main")
            // 宣言の後に変えても効く
            label = "tazuna"
        }
        assertEquals(listOf("res", "main"), definition.backends.keys.toList())
        assertEquals(listOf("tazuna-res", "tazuna-main"), definition.backends.values.map { it.label })
        assertEquals(listOf("1G", "2G"), definition.backends.values.map { it.serverHeap })
        assertEquals("512M", definition.serverHeap)
        assertTrue(definition.backends.values.all { it.isolation == Isolation.None && it.type == velocity.backend })
    }

    @Test
    @DisplayName("rejects declarations that cannot work")
    fun rejected() {
        assertRejected("paper servers have no backends", type = Paper("26.3")) { backend("res") }
        assertRejected("without servers") {}
        assertRejected("declared twice") { backend("res"); backend("res") }
        assertRejected("kebab case") { backend("Res") }
        assertRejected("not 'try'") { backend("try") }
        assertRejected("sets isolation, testTimeout; set it on the network") {
            backend("res") {
                isolation = Isolation.None
                testTimeout = 1.seconds
            }
        }
        assertRejected("inside backend { }") {
            backend("res")
            plugins { underTest(PluginSource.systemProperty("x")) }
        }
        assertRejected("at most 40 characters") {
            label = "a".repeat(30)
            backend("b".repeat(10))
        }
    }

    @Test
    @DisplayName("Velocity.fromProperties uses the Paper properties for the backends and the channel")
    fun fromProperties() {
        val config = FukurouConfig.fromSources(
            mapOf("fukurou.minecraftVersion" to "26.3", "fukurou.paperChannel" to "beta"),
            mapOf("FUKUROU_VELOCITY_VERSION" to "4.3.1"),
        )
        assertEquals(Velocity(Paper("26.3", PaperChannel.Beta), "4.3.1", channel = PaperChannel.Beta), Velocity.fromProperties(config))
        val unset = FukurouConfig.fromSources(emptyMap(), emptyMap())
        assertEquals(Velocity(Paper("1.21.11")), Velocity.fromProperties(unset, defaultVersion = "1.21.11"))
    }
}
