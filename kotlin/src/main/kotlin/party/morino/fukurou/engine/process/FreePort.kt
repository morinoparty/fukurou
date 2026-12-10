package party.morino.fukurou.engine.process

import party.morino.fukurou.error.SetupException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

/** 127.0.0.1 の空きポート。 */
internal object FreePort {
    /** reserve で渡す範囲。Linux が自動で割り当てる範囲（既定 32768〜）の外なので、起動までに取られにくい。 */
    private val RESERVED_RANGE = 20_000..29_999

    /** reserve で渡した番号（この JVM の中で 2 回渡さない）。 */
    private val reserved = mutableSetOf<Int>()

    /** ポート 0 で bind して閉じ、OS が割り当てた番号を返す。 */
    fun next(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

    /**
     * プラグインが使うポートを決める（ServerSpec.port）。番号だけを返し、ポートは開けたままにしない。
     *
     * @param candidates 試す番号
     * @throws SetupException 空いている番号が無い
     */
    @Synchronized
    fun reserve(candidates: Iterable<Int> = RESERVED_RANGE.shuffled()): Int =
        candidates.firstOrNull { it !in reserved && isFree(it) }?.also { reserved += it }
            ?: throw SetupException("no free port to reserve")

    /** どのアドレスでも使われていないか（プラグインは 0.0.0.0 で待ち受けることがある）。 */
    private fun isFree(port: Int): Boolean =
        try {
            ServerSocket(port).close()
            true
        } catch (_: IOException) {
            false
        }
}
