package party.morino.fukurou.spi.model

/**
 * プロキシがバックエンドへプレイヤーの情報を渡すときの設定（Velocity の modern forwarding）。
 *
 * @property secret プロキシと全バックエンドが共有する秘密。起動ごとに新しくする
 */
public data class ProxyForwarding(val secret: String) {
    /** 秘密をログに出さない。 */
    override fun toString(): String = "ProxyForwarding(secret=***)"
}
