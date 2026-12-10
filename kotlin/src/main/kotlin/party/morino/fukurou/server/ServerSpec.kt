package party.morino.fukurou.server

import party.morino.fukurou.FukurouDsl
import party.morino.fukurou.engine.boot.ServerFileSet
import party.morino.fukurou.engine.process.FreePort
import party.morino.fukurou.error.SetupException
import party.morino.fukurou.plugin.PluginSetBuilder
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

    /** サーバーの -Xmx。 */
    public var serverHeap: String = "2G"

    /** クライアントの -Xmx。 */
    public var clientHeap: String = "1536M"

    /** 宣言したプラグイン（宣言順）。 */
    internal val pluginSet: PluginSetBuilder = PluginSetBuilder()

    /** --server-files と同じく最初にコピーするディレクトリ（宣言順）。 */
    internal val serverFileDirectories: MutableList<Path> = mutableListOf()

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
