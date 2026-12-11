package party.morino.fukurou.e2e

import party.morino.fukurou.junit.GameServerExtension
import party.morino.fukurou.player.Player
import party.morino.fukurou.server.Isolation
import party.morino.fukurou.server.ServerSpec

/**
 * クライアントの入力の e2e（InputTest）のサーバー。プレイヤーは op の Alice 1 人。
 *
 * リセットをしないので、参加した直後の状態（op と、入力を受け付けるか）がそのままテストに見える。
 */
class InputArena : GameServerExtension() {
    val alice: Player by player("Alice", op = true)

    override fun ServerSpec.configure() {
        label = "input"
        serverHeap = "1G"
        isolation = Isolation.None
    }
}
