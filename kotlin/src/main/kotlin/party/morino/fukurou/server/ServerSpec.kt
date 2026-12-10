package party.morino.fukurou.server

import party.morino.fukurou.FukurouDsl
import party.morino.fukurou.error.SetupException
import party.morino.fukurou.plugin.PluginSetBuilder
import party.morino.fukurou.server.velocity.ProxyType
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 起動前にだけ触れる設定。種類に共通の項目だけを持つ（server.properties のような種類固有の設定は ServerType の値に置く）。
 *
 * @property type サーバーの種類
 */
@FukurouDsl
public class ServerSpec internal constructor(public val type: ServerType) {
    /** result id の末尾と出力ディレクトリ名。^[a-z0-9]+(?:-[a-z0-9]+)*$、40 文字まで。 */
    public var label: String = "default"

    /** テスト同士の隔離方法。 */
    public var isolation: Isolation = Isolation.Reset()

    /** サーバーの起動を待つ時間。 */
    public var startTimeout: Duration = 600.seconds

    /** クライアントのインストール（portablemc --dry）を待つ時間。 */
    public var installTimeout: Duration = 900.seconds

    /** 参加を待つ時間。最初のウィンドウの待ちにも使う。 */
    public var joinTimeout: Duration = 900.seconds

    /** テスト 1 件の期限（ソフトデッドライン、§4.11）。 */
    public var testTimeout: Duration = 600.seconds

    /** サーバーの -Xmx。プロキシの既定は 512M。 */
    public var serverHeap: String = if (type is ProxyType) "512M" else "2G"

    /** クライアントの -Xmx。 */
    public var clientHeap: String = "1536M"

    /** 宣言したプラグイン（宣言順）。 */
    internal val pluginSet: PluginSetBuilder = PluginSetBuilder()

    /** --server-files と同じく最初にコピーするディレクトリ（宣言順）。 */
    internal val serverFileDirectories: MutableList<Path> = mutableListOf()

    /** プロキシの後ろのサーバー（短い label → 設定、宣言順）。 */
    internal val backends: MutableMap<String, ServerSpec> = linkedMapOf()

    /** プラグインを宣言する。 */
    public fun plugins(block: PluginSetBuilder.() -> Unit) {
        pluginSet.block()
    }

    /** サーバーのディレクトリへ最初にコピーするファイル（--server-files と同じ）。 */
    public fun serverFiles(directory: Path) {
        serverFileDirectories.add(directory)
    }

    /**
     * プロキシ（Velocity）の後ろのサーバーを宣言する。最初に宣言したものが入口（最初に参加するサーバー）になる。
     *
     * label は /server で使う名前で、result id では "<プロキシの label>-<label>" になる。
     * configure ではサーバーごとの項目だけを決められる（隔離・テストと参加の期限・クライアントのヒープは外側に書く）。
     */
    public fun backend(label: String, configure: ServerSpec.() -> Unit = {}) {
        if (type !is ProxyType) throw SetupException("${type.id} servers have no backends; use a proxy type such as Velocity")
        if (label in backends) throw SetupException("backend '$label' is declared twice")
        // velocity.toml の [servers] では try が予約されている。形と長さは ServerDefinition が外側の label と合わせて検査する
        if (label == "try" || !ServerDefinition.LABEL.matches(label)) {
            throw SetupException("backend label '$label' must be kebab case (${ServerDefinition.LABEL.pattern}) and not 'try'")
        }
        val spec = ServerSpec(type.backend).apply(configure)
        val defaults = ServerSpec(type.backend)
        val misplaced = NETWORK_WIDE.filter { (_, value) -> value(spec) != value(defaults) }.keys
        if (misplaced.isNotEmpty()) {
            throw SetupException("backend '$label' sets ${misplaced.joinToString(", ")}; set it on the network instead")
        }
        backends[label] = spec
    }

    private companion object {
        /** バックエンドごとには決められない項目（名前 → 値）。 */
        val NETWORK_WIDE: Map<String, (ServerSpec) -> Any> = linkedMapOf(
            "label" to { it.label },
            "isolation" to { it.isolation },
            "testTimeout" to { it.testTimeout },
            "joinTimeout" to { it.joinTimeout },
            "installTimeout" to { it.installTimeout },
            "clientHeap" to { it.clientHeap },
        )
    }
}
