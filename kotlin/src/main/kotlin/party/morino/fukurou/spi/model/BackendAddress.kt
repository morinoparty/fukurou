package party.morino.fukurou.spi.model

/**
 * プロキシの後ろのサーバーの接続先。
 *
 * @property label プロキシでのサーバーの名前（/server <label>）
 * @property host 待ち受けるアドレス
 * @property port 待ち受けるポート
 */
public data class BackendAddress(val label: String, val host: String, val port: Int)
