package party.morino.fukurou.spi.model

import party.morino.fukurou.spi.plugin.ResolvedPlugin
import java.nio.file.Path

/**
 * セッションの準備の依頼。
 *
 * @property serverDir <workDir>/servers/<runId>/server（provision の前にエンジンが空にする）
 * @property sessionIndex セッションの番号（0 始まり）
 * @property plugins ダウンロードと検査を済ませたプラグイン
 * @property serverFiles 最初にコピーするディレクトリ
 * @property maxPlayers 参加させるプレイヤーの数
 * @property serverHeap サーバーの -Xmx
 * @property serverJava サーバーを起動する java
 * @property forwarding プロキシの後ろのサーバーなら、プレイヤーの情報の受け取り方
 * @property backends プロキシなら、後ろのサーバー（宣言順。最初が入口）
 */
public data class ProvisionRequest(
    val serverDir: Path,
    val sessionIndex: Int,
    val plugins: List<ResolvedPlugin>,
    val serverFiles: Path?,
    val maxPlayers: Int,
    val serverHeap: String,
    val serverJava: Path,
    val forwarding: ProxyForwarding? = null,
    val backends: List<BackendAddress> = emptyList(),
)
