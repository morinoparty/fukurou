package party.morino.fukurou.e2e

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.extension.ExtendWith
import party.morino.fukurou.pause
import party.morino.fukurou.server.GameServer
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.Path
import kotlin.io.path.readText
import kotlin.time.Duration.Companion.seconds

/**
 * リセットの無いサーバーで、op と入力が参加した直後から効き、クライアントが固まっていても文字が失われない。
 *
 * クライアントの描画は、読み込みの後や CI では 1 秒以上止まることがある。それを確実に起こすため、SIGSTOP で止める。
 */
@ExtendWith(InputArena::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class InputTest {
    @Test
    @Order(1)
    @DisplayName("the first command after the join arrives, and the declared op holds without a reset")
    suspend fun `first command`(arena: InputArena) {
        arena.alice.sendCommand("time query day")
        assertTrue(arena.alice.state().op, "Alice is op")
    }

    @Test
    @Order(2)
    @DisplayName("op holds and input arrives right after a rejoin")
    suspend fun `rejoin`(arena: InputArena) {
        arena.alice.leave()
        arena.alice.rejoin()
        arena.alice.sendCommand("time query day")
        assertTrue(arena.alice.state().op, "Alice is op")
    }

    @Test
    @Order(3)
    @DisplayName("chat waits for the chat screen of a frozen client")
    suspend fun `chat on a frozen client`(arena: InputArena, server: GameServer) {
        freezeClient()
        arena.alice.chat("typed while frozen")
        server.awaitLog(Regex("<Alice> typed while frozen$"), 20.seconds)
    }

    @Test
    @Order(4)
    @DisplayName("typeText waits until a frozen client has focused the clicked text field")
    suspend fun `typing into a dialog`(arena: InputArena, server: GameServer) {
        val alice = arena.alice
        // 署名や権限の要るコマンドは、クライアントが実行の前に確認の画面を出す。help はどちらも要らない
        server.command(
            """dialog show Alice {type:"minecraft:notice",title:"t",""" +
                """inputs:[{type:"minecraft:text",key:"a",label:"a"},{type:"minecraft:text",key:"b",label:"b"}],""" +
                """action:{label:"ok",action:{type:"minecraft:dynamic/run_command",template:"help ${'$'}(b)"}}}""",
        )
        // ダイアログが開いたことはサーバーからは分からない
        pause(3.seconds)
        alice.screenshot("dialog")
        freezeClient()
        // 最初の欄にはフォーカスが付いた状態で開くので、2 つ目の欄を使う
        alice.click(FIELD_X, FIELD_Y)
        alice.typeText("typed at once")
        alice.screenshot("typed")
        alice.click(FIELD_X, OK_Y)
        server.awaitLog(Regex("Alice issued server command: /help typed at once$"), 20.seconds)
    }

    /**
     * このサーバーの Alice のクライアントを止め、FREEZE 秒後に動かす。その間の入力は、動き出した最初のフレームでまとめて読まれる。
     * 同じ JVM が、ほかのサーバーの Alice も動かしていることがある。
     */
    private fun freezeClient() {
        val client = ProcessHandle.current().descendants().toList().single { process ->
            // ProcessHandle.info() は長いコマンドラインの引数を返さない。終わったばかりのプロセスのファイルは無い
            val command = runCatching { Path("/proc/${process.pid()}/cmdline").readText().split('\u0000') }.getOrDefault(emptyList())
            command.firstOrNull().orEmpty().endsWith("java") && command.any { it.endsWith("-input/clients/Alice") }
        }
        signal("STOP", client.pid())
        thread(isDaemon = true) {
            TimeUnit.SECONDS.sleep(FREEZE)
            signal("CONT", client.pid())
        }
    }

    private fun signal(name: String, pid: Long) {
        check(ProcessBuilder("kill", "-$name", pid.toString()).start().waitFor() == 0) { "kill -$name $pid failed" }
    }

    private companion object {
        /** クライアントを止める秒数。 */
        const val FREEZE = 3L

        /** ダイアログの 2 つ目の入力欄と ok ボタンの位置（ウィンドウは常に 1280x720）。 */
        const val FIELD_X = 640
        const val FIELD_Y = 258
        const val OK_Y = 688
    }
}
