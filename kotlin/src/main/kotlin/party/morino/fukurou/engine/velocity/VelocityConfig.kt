package party.morino.fukurou.engine.velocity

import party.morino.fukurou.spi.model.BackendAddress

/** velocity.toml の内容。純粋。 */
internal object VelocityConfig {
    /** forwarding secret のファイル名。 */
    const val SECRET_FILE: String = "forwarding.secret"

    /**
     * @param host 待ち受けるアドレス
     * @param port 待ち受けるポート
     * @param maxPlayers サーバー一覧に出す最大の人数
     * @param backends 後ろのサーバー（宣言順。最初が入口）
     */
    fun render(host: String, port: Int, maxPlayers: Int, backends: List<BackendAddress>): String = buildString {
        // 無いと古い設定と見なされて移行が走る
        appendLine("config-version = \"2.9\"")
        appendLine("bind = \"$host:$port\"")
        appendLine("show-max-players = $maxPlayers")
        appendLine("online-mode = false")
        appendLine("player-info-forwarding-mode = \"modern\"")
        appendLine("forwarding-secret-file = \"$SECRET_FILE\"")
        appendLine("[servers]")
        // label は kebab case なので、TOML の引用の要らないキーになる
        backends.forEach { appendLine("${it.label} = \"${it.host}:${it.port}\"") }
        // 入口だけにし、停止やキックのときに黙って別のサーバーへ移さない
        appendLine("try = [\"${backends.first().label}\"]")
        appendLine("[forced-hosts]")
        appendLine("[advanced]")
        // 既定の 3 秒では、抜けた直後の再参加が切断される
        appendLine("login-ratelimit = 0")
        appendLine("failover-on-unexpected-server-disconnect = false")
    }
}
