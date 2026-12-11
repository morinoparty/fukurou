package party.morino.fukurou.e2e

import party.morino.fukurou.FukurouConfig
import party.morino.fukurou.junit.GameServerExtension
import party.morino.fukurou.player.Player
import party.morino.fukurou.plugin.PluginSource
import party.morino.fukurou.server.ServerSpec
import party.morino.fukurou.server.ServerType
import party.morino.fukurou.server.velocity.Velocity

/**
 * Velocity の後ろに Paper を 3 台置き、2 人が別々に動くネットワーク（NetworkPlayersTest）。入口は lobby。
 *
 * サーバー 4 台とクライアント 2 台になる（見積もり 11384 MB）。16 GB の runner に収まるよう、Paper のヒープは 1G にする。
 */
class PartyArena : GameServerExtension() {
    /** op のプレイヤー。 */
    val alice: Player by player("Alice", op = true)

    /** op ではないプレイヤー。 */
    val bob: Player by player("Bob")

    override fun type(config: FukurouConfig): ServerType = Velocity.fromProperties(config)

    override fun ServerSpec.configure() {
        label = "party"
        listOf("lobby", "survival", "minigame").forEach { name ->
            backend(name) {
                serverHeap = "1G"
                plugins { underTest(PluginSource.systemProperty("companion")) }
            }
        }
    }
}
