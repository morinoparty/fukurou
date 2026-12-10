package party.morino.fukurou.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import party.morino.fukurou.Fukurou
import party.morino.fukurou.FukurouConfig
import party.morino.fukurou.eventually
import party.morino.fukurou.junit.GameServerExtension
import party.morino.fukurou.plugin.PluginSource
import party.morino.fukurou.server.GameServer
import party.morino.fukurou.server.Isolation
import party.morino.fukurou.server.ServerSpec
import party.morino.fukurou.server.ServerType
import party.morino.fukurou.server.paper.Paper
import kotlin.io.path.readText

/** 起動前に書いた設定のポートで、コンパニオンプラグインが HTTP サーバーを開く Paper。 */
class HttpArena : GameServerExtension() {
    /** -Pfukurou.minecraftVersion が無ければ 1.21.4。 */
    override fun type(config: FukurouConfig): ServerType = Paper.fromProperties(config, defaultVersion = "1.21.4")

    override fun ServerSpec.configure() {
        label = "http"
        isolation = Isolation.None
        serverHeap = "1G"
        val api = port("api")
        file("plugins/FukurouE2eCompanion/config.yml", "http-port: $api\n")
        plugins { underTest(PluginSource.systemProperty("companion")) }
    }
}

/** プラグインがサーバーの中で開く HTTP サーバーへ要求を送り、記録する（v3 追加設計 §2.3）。 */
@ExtendWith(HttpArena::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class HttpTest {
    @Test
    @Order(1)
    suspend fun `the plugin answers on the port written before the start`(server: GameServer) {
        val api = server.http("api")
        eventually { assertEquals(200, api.get("/health").status) }

        val health = api.get("/health")
        assertEquals("ok", health.json().jsonObject["status"]!!.jsonPrimitive.content)
        val echo = api.post("/echo", """{"name":"梟"}""", mapOf("Authorization" to "Bearer s3cret"))
        assertEquals(201, echo.status)
        assertEquals("""{"name":"梟"}""", echo.text)
        assertEquals(404, api.get("/nothing").status)
        assertThrows<IllegalArgumentException> { server.http("admin") }
    }

    @Test
    @Order(2)
    fun `the requests of the previous test are in result json`(server: GameServer) {
        val outDir = Fukurou.fromSystemProperties().use { it.config.outDir }
        val text = outDir.resolve(server.resultId).resolve("result.json").readText()
        val exchanges = Json.parseToJsonElement(text).jsonObject["tests"]!!.jsonArray
            .flatMap { it.jsonObject["steps"]!!.jsonArray }
            .mapNotNull { it.jsonObject["http"] as? JsonObject }
        assertEquals(
            listOf("GET" to 200, "POST" to 201, "GET" to 404),
            exchanges.map { it["method"]!!.jsonPrimitive.content to it["status"]!!.jsonPrimitive.int },
        )
        assertEquals("""{"name":"梟"}""", exchanges[1]["responseBody"]!!.jsonPrimitive.content)
        assertFalse("s3cret" in text)
    }
}
