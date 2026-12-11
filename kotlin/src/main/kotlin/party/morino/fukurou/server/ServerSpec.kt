package party.morino.fukurou.server

import party.morino.fukurou.FukurouDsl
import party.morino.fukurou.engine.boot.ServerFileSet
import party.morino.fukurou.engine.process.FreePort
import party.morino.fukurou.error.SetupException
import party.morino.fukurou.plugin.PluginSetBuilder
import party.morino.fukurou.server.velocity.ProxyType
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** バックエンドごとには決められない項目（名前 → 値）。 */
private val NETWORK_WIDE: Map<String, (ServerSpec) -> Any> = linkedMapOf(
    "label" to { it.label },
    "isolation" to { it.isolation },
    "testTimeout" to { it.testTimeout },
    "joinTimeout" to { it.joinTimeout },
    "installTimeout" to { it.installTimeout },
    "clientHeap" to { it.clientHeap },
)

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

    /** プロキシの後ろのサーバー（短い label → 設定、宣言順）。 */
    internal val backends: MutableMap<String, ServerSpec> = linkedMapOf()

    /** 宣言したプラグイン（宣言順）。 */
    internal val pluginSet: PluginSetBuilder = PluginSetBuilder()

    /** --server-files と同じく最初にコピーするディレクトリ（宣言順）。 */
    internal val serverFileDirectories: MutableList<Path> = mutableListOf()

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

    /** port で決めた番号（名前 → 番号）。 */
    internal val ports: MutableMap<String, Int> = linkedMapOf()

    /** file で書くファイル（パス to 中身、宣言順）。 */
    internal val files: MutableList<Pair<String, String>> = mutableListOf()

    /** プラグインを宣言する。 */
    public fun plugins(block: PluginSetBuilder.() -> Unit) {
        pluginSet.block()
    }

    /** サーバーのディレクトリへ最初にコピーするファイル（--server-files と同じ）。 */
    public fun serverFiles(directory: Path) {
        serverFileDirectories.add(directory)
    }

    /**
     * プラグインが開くポートを決めて番号を返す。設定ファイルに書き込み（[file]）、テストからは GameServer.http(name) で送る。
     * 同じ名前なら同じ番号を返す。name は ^[a-z0-9]+(?:-[a-z0-9]+)*$。
     */
    public fun port(name: String): Int {
        if (!ServerDefinition.LABEL.matches(name)) {
            throw SetupException("port name '$name' must be kebab case (${ServerDefinition.LABEL.pattern})")
        }
        return ports.getOrPut(name) { FreePort.reserve() }
    }

    /**
     * 起動前に content をサーバーのディレクトリの path（相対パス）に書く。serverFiles のディレクトリより後に重ねる。
     * server.properties など fukurou が管理する値はさらに後に書かれる。中身はログにも result.json にも残さない。
     */
    public fun file(path: String, content: String) {
        ServerFileSet.checkPath(path)
        files.add(path to content)
    }
}
