package party.morino.fukurou.e2e

import party.morino.fukurou.FukurouConfig
import party.morino.fukurou.junit.GameServerExtension
import party.morino.fukurou.player.Player
import party.morino.fukurou.server.ServerSpec
import party.morino.fukurou.server.ServerType
import party.morino.fukurou.server.velocity.Velocity

/**
 * Velocity の後ろに Paper を 2 台（res と main）置くネットワーク。入口は res。
 *
 * サーバー 3 台とクライアント 1 台になるので、Paper のヒープは 1G にする。
 */
class NetworkArena : GameServerExtension() {
    /** 2 台の間を移動するプレイヤー。 */
    val alice: Player by player("Alice", op = true)

    override fun type(config: FukurouConfig): ServerType = Velocity.fromProperties(config)

    override fun ServerSpec.configure() {
        label = "network"
        listOf("res", "main").forEach { name -> backend(name) { serverHeap = "1G" } }
    }
}
