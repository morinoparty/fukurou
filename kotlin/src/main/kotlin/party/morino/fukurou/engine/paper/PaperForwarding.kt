package party.morino.fukurou.engine.paper

import party.morino.fukurou.error.SetupException
import party.morino.fukurou.spi.model.ProxyForwarding
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** プロキシ（Velocity）の modern forwarding を受け取るよう、Paper の config/paper-global.yml を書く。 */
internal object PaperForwarding {
    /** サーバーのディレクトリからの相対パス。 */
    private const val CONFIG_FILE = "config/paper-global.yml"

    /** 最上位の proxies の項目。 */
    private val PROXIES = Regex("^[\"']?proxies[\"']?\\s*:", RegexOption.MULTILINE)

    /** 利用者のファイル（server-files からコピー済み）に足して書く。 */
    fun install(serverDir: Path, forwarding: ProxyForwarding) {
        val file = serverDir.resolve(CONFIG_FILE)
        val existing = if (file.isRegularFile()) file.readText() else null
        Files.createDirectories(file.parent)
        file.writeText(merge(existing, forwarding.secret))
    }

    /**
     * paper-global.yml の内容。書いていない項目は Paper が起動時に既定値で補う。
     *
     * @param existing 利用者のファイルの内容。無ければ null
     * @throws SetupException 利用者のファイルに proxies がある（YAML を解釈せずには重ねられない）
     */
    fun merge(existing: String?, secret: String): String {
        if (existing != null && PROXIES.containsMatchIn(existing)) {
            throw SetupException("fukurou manages proxies in $CONFIG_FILE for servers behind a proxy; remove it from the server files")
        }
        val before = existing.orEmpty()
        val separator = if (before.isEmpty() || before.endsWith("\n")) "" else "\n"
        return before + separator + """
            |proxies:
            |  velocity:
            |    enabled: true
            |    online-mode: false
            |    secret: $secret
            |
        """.trimMargin()
    }
}
