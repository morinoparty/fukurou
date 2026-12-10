package party.morino.fukurou.engine.session

/**
 * プレイヤーがどのサーバーに居るかを、各サーバーのログの参加・退出の行から決める。純粋。
 *
 * 移動先の参加の行は元のサーバーの退出の行と同じ頃に出るので、2 台に居るように見える瞬間も、どこにも居ない瞬間もある。
 */
internal object PlayerLocator {
    /**
     * セッションの開始からのログで、最後の参加・退出の行が参加ならそこに居る。
     *
     * @param log セッションの開始からのログ
     * @param joined そのプレイヤーの参加を示す行
     * @param left そのプレイヤーの退出を示す行
     */
    fun isPresent(log: String, joined: Regex, left: Regex): Boolean {
        val lastJoin = joined.findAll(log).lastOrNull()?.range?.first ?: return false
        val lastLeave = left.findAll(log).lastOrNull()?.range?.first ?: return true
        return lastJoin > lastLeave
    }

    /** ちょうど 1 台に居ればそのサーバー。移動の途中（0 台か 2 台以上）なら null。 */
    fun <S> settled(servers: List<S>, isPresent: (S) -> Boolean): S? = servers.filter(isPresent).singleOrNull()
}
