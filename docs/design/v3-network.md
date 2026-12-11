# fukurou v3 追加設計: 複数サーバー・サーバー上のコード・HTTP

v3 に 3 つの機能を足す。

- **A ネットワーク**: Velocity の後ろに複数の Paper を置き、1 つの本物のクライアントがその間を移動するテスト。
- **B サーバー上のコード**: テストの中に書いた Bukkit API の呼び出しを、そのままサーバーのメインスレッドで動かす `server.run { }`。
- **C HTTP と設定**: プラグインがサーバーの中で開く HTTP サーバーへ要求を送り、記録する。起動前にポートを決め、設定ファイルへ書き込む。

最初の利用者は Tazuna（動物をサーバー間で移すプラグイン）である。この文書は追加する公開 API とエージェントのプロトコルの仕様で、
A・B・C を並行して実装できるように担当するファイルも決める。既にある v3 の仕様は `v3-kotlin-only.md`、Velocity の元の構想は
`kotlin-harness.md` §6 にある。§6 と食い違うところはこの文書が優先する。

---

## 0. 結論

| # | 決定 | 理由 |
| --- | --- | --- |
| N1 | `Velocity` を `ServerType` として足す。バックエンドは種類の値ではなく `ServerSpec.backend(label) { }` で宣言する。最初に宣言したものが入口（最初に参加するサーバー）。 | プラグイン・ファイル・ポートはサーバーごとに違い、`ServerSpec` が既にその書き方を持っている。種類は比較できる値のままにする。 |
| N2 | バックエンドは今の `ServerInstance` をそのまま使う。run ディレクトリ・harness.log・エージェント・ログ・イベント・`execute` はサーバーごとに 1 つ。プロキシの `ServerInstance` がバックエンドを所有する。 | Paper 1 台の経路を変えない（要件 D）。 |
| N3 | テストはプロキシの result.json に 1 回だけ載る。バックエンドへのステップもそこに載せ、label の頭に `<短い label>: ` を付ける。バックエンドの result.json はテスト 0 件で、ログと起動の情報だけを持つ。 | テストの件数を水増しせず、1 つの時系列で読める。 |
| N4 | プレイヤーの操作（`teleport`・`state`・`give`・`sendCommand`・Audience など）は、呼んだ時点でそのプレイヤーが居るバックエンドへ送る。 | テストが移動のたびに宛先を選び直さなくてよい。 |
| N5 | プレイヤーの居場所は、各バックエンドのログの最後の参加・退出の行で決める。 | 移動先で操作できるようになったことを示すのは、移動先のサーバー自身の行である。 |
| N6 | プロキシにコマンド経路は無い。`network.command(...)` は `UnsupportedCapabilityException`。 | Velocity に RCON は無い。必要な操作は `/server` だけで、クライアントのチャットで送れる。 |
| N7 | `GameServer` の**メンバー** `suspend fun <R> run(timeout, block: ServerBlock<R>): R`。`ServerBlock` は直列化できる `fun interface`。 | 拡張関数にすると、import を忘れたとき黙って `kotlin.run` になり、テストの JVM で Bukkit を呼んでしまう。 |
| N8 | ラムダは Java の直列化で送り、テストの JVM の `java.class.path` を一緒に渡す。エージェントのクラスローダーは Paper → テスト対象のプラグイン → テストのクラスパスの順に探す。 | 同じマシンなのでクラスはパスで渡せる。プラグインのクラスがサーバーで動いているものと同一になる。 |
| N9 | サーバーで投げられた `AssertionError` は `ServerAssertionError`（`AssertionError`）、それ以外は `ServerTaskException`。どちらもサーバーのスタックトレースを持つ。 | `eventually { server.run { assertEquals(...) } }` が書ける。 |
| N10 | `ServerSpec.port(name): Int` は宣言した時点で番号を返す。`ServerSpec.file(path, text)` は文字列をそのまま書く。環境変数は `System.getenv` で読む。 | 番号も DB の URL もただの文字列になり、テンプレートの仕組みが要らない。 |
| N11 | `server.http(portName)` は `get` / `post` / `request` を持ち、1 要求を 1 ステップとして記録する。接続できないときは `AssertionError` の仲間を投げる。 | 既にある `eventually` だけで再試行できる。 |
| N12 | エージェントのプロトコルは version 1 のまま、op `run` を足す。`result.json` は `schemaVersion` 2 のまま、`minecraft.server` を文字列に広げ、`steps[].http` を足す。 | どちらも追加だけで、今の利用者を壊さない。 |
| N13 | 共有するファイルは最初の「継ぎ目のコミット」でまとめて変え、以後は 1 ファイル 1 担当にする（§8）。 | A・B・C を並行して作れる。 |

---

## 1. 利用者から見た形（Tazuna の e2e）

### 1.1 テスト

`TazunaItems.lead()`・`config.conf` のキー・環境変数の名前は、まだ実装されていない Tazuna 側の仮の名前である。それ以外はこの文書の API だけで書いている。

```kotlin
/** res と main の 2 台を Velocity の後ろに置くネットワーク。 */
class TazunaNetwork : GameServerExtension() {
    val alice by player("Alice", op = true)

    override fun type(config: FukurouConfig): ServerType = Velocity.fromProperties(config)

    override fun ServerSpec.configure() {
        label = "tazuna"
        // CI が用意した Postgres。両方のサーバーが同じデータベースを使う
        val databaseUrl = System.getenv("TAZUNA_DATABASE_URL")
            ?: throw SetupException("set TAZUNA_DATABASE_URL to a JDBC URL of a disposable Postgres database")
        listOf("res", "main").forEach { name ->
            backend(name) {
                serverHeap = "1G"
                plugins { underTest(PluginSource.systemProperty("tazuna")) }
                file(
                    "plugins/Tazuna/config.conf",
                    """
                    server-name = "$name"
                    database { url = "$databaseUrl" }
                    """.trimIndent(),
                )
            }
        }
    }
}

@ExtendWith(TazunaNetwork::class)
class TransferTest {
    @Test
    suspend fun `a leashed horse follows Alice to main`(network: TazunaNetwork) {
        val alice = network.alice
        val res = network.server.backend("res")
        val main = network.server.backend("main")

        val horse = res.leashHorse("Alice", "transferred")
        alice.switchTo("main")

        // UUID が変わる実装でもよいように、名前で探す
        eventually(20.seconds) {
            main.run {
                val player = Bukkit.getPlayerExact("Alice")!!
                val arrived = player.getNearbyEntities(8.0, 8.0, 8.0).filterIsInstance<Horse>()
                    .filter { PlainTextComponentSerializer.plainText().serialize(it.customName() ?: Component.empty()) == "transferred" }
                assertEquals(1, arrived.size, "horses beside Alice on main")
            }
        }
        // 複製されていないこと。誰も居なくなった res でも、足場のチャンクは fukurou が読み込んだままにする（§4.3）
        val left = res.run { Bukkit.getEntity(UUID.fromString(horse)) != null }
        assertFalse(left, "the horse is still on res")
        alice.screenshot("arrived")
    }

    @Test
    suspend fun `the horse stays on res when Alice logs out and comes back`(network: TazunaNetwork) {
        val alice = network.alice
        val res = network.server.backend("res")
        val main = network.server.backend("main")

        res.leashHorse("Alice", "stayed")
        alice.leave()
        alice.rejoin()                                        // 入口の res に戻る
        assertSame(res, alice.currentServer)

        eventually {
            res.run {
                val horses = Bukkit.getPlayerExact("Alice")!!.getNearbyEntities(16.0, 16.0, 16.0).filterIsInstance<Horse>()
                assertEquals(1, horses.size, "horses on res")
            }
        }
        assertEquals(0, main.entities(EntityQuery(type = Key.key("minecraft:horse"))).size)
    }
}

/** 名前付きの飼いならした馬をプレイヤーの隣に出し、すごい手綱でつなぐ。馬の UUID を返す。 */
private suspend fun GameServer.leashHorse(playerName: String, horseName: String): String = run {
    val player = Bukkit.getPlayerExact(playerName)!!
    val horse = player.world.spawn(player.location.add(2.0, 0.0, 0.0), Horse::class.java) {
        it.isTamed = true
        it.owner = player
        it.customName(Component.text(horseName))
    }
    player.inventory.setItemInMainHand(TazunaItems.lead())    // テスト対象のプラグインのクラスをそのまま呼べる
    check(horse.setLeashHolder(player)) { "the horse cannot be leashed" }
    horse.uniqueId.toString()
}
```

### 1.2 CI（Tazuna のワークフロー）

```yaml
services:
  postgres:
    image: postgres:18
    env: { POSTGRES_USER: tazuna, POSTGRES_PASSWORD: tazuna, POSTGRES_DB: tazuna }
    ports: ["5432:5432"]
    options: --health-cmd pg_isready --health-interval 5s --health-retries 12
env:
  TAZUNA_DATABASE_URL: jdbc:postgresql://127.0.0.1:5432/tazuna?user=tazuna&password=tazuna
```

Gradle 側は `testImplementation` に `paper-api` とプラグイン自身のモジュールを足すだけでよい（`compileOnly` では実行時のクラスパスに載らない）。
データベースは fukurou のリセットの対象外である。行を消す必要があれば、利用者が `setUp` で消す。

### 1.3 HTTP の例（Paper 1 台）

```kotlin
override fun ServerSpec.configure() {
    label = "mineauth"
    val api = port("api")
    file("plugins/MineAuth/config.yml", "port: $api\n")
    plugins { underTest(PluginSource.systemProperty("mineauth")) }
}

@Test
suspend fun health(server: GameServer) {
    val api = server.http("api")
    val response = eventually { api.get("/health").also { assertEquals(200, it.status) } }
    assertEquals("ok", response.json().jsonObject["status"]!!.jsonPrimitive.content)
}
```

`configure()` は 1 回の実行で 2 回以上呼ばれることがある（古い run ディレクトリの片付けのため）。`port()` はそのたびに違う番号を返しうるが、
1 つの定義の中では番号とファイルが必ず一致し、サーバーは 1 つの定義だけから起動する。環境変数を読むだけなら何回呼ばれてもよい。

---

## 2. 公開 API

### 2.1 ネットワーク（A）

```kotlin
// party.morino.fukurou.server.velocity
/** バックエンドを持てる種類。 */
public interface ProxyType : ServerType { public val backend: ServerType }

public data class Velocity(
    override val backend: Paper,                          // バックエンドの種類。全バックエンドに共通
    val version: String? = null,                          // null なら channel に合う最新（§4.1）
    val build: Int? = null,
    val channel: PaperChannel = PaperChannel.Stable,
) : ProxyType {                                           // id = "velocity"、minecraftVersion = backend.minecraftVersion
    companion object { fun fromProperties(config: FukurouConfig): Velocity }
}

// ServerSpec
public fun backend(label: String, configure: ServerSpec.() -> Unit = {})

// GameServer（backends は既にある）
public fun backend(label: String): GameServer             // 短い label（"res"）。無ければ一覧つきの IllegalArgumentException

// Player
public val currentServer: GameServer                      // Paper 1 台なら server と同じ
public suspend fun switchTo(label: String, timeout: Duration = 60.seconds)    // step: <player> / switch_server / "main"
public suspend fun awaitServer(label: String, timeout: Duration = 60.seconds) // step: <player> / await_server / "main"
public suspend fun leave()                                // step: <player> / leave / "res"（居たサーバー）
public suspend fun rejoin()                               // step: <player> / rejoin / "res"（入口。Paper 1 台なら server）
```

- `Velocity.fromProperties` は `backend = Paper.fromProperties(config)`、`version = fukurou.velocityVersion`（新しい既知のキー。環境変数は `FUKUROU_VELOCITY_VERSION`）、`channel = backend.channel`。
- `switchTo`: 既にそこに居れば何もしない。違えばクライアントのチャットで `/server <label>` を送り、`awaitServer` と同じ条件を待つ。`sendCommand` は使わない（プロキシのコマンドはバックエンドのログに出ないので、待つ行が無い）。
- `awaitServer`: プラグインの転送・`/send`・キックなど、テスト以外が起こした移動を待つ。**状態を待つ**ので、呼ぶ前に移動が終わっていても取りこぼさない。条件は「そのバックエンドだけがプレイヤーを参加中と見なしている」こと。時間切れは `AssertionError` で、どのサーバーに居るかをメッセージに入れる。元のサーバーへ戻る往復は状態では区別できないので、途中のサーバーを先に待つ。
- `leave`: クライアントを止め、居たサーバーのログに退出の行が出るまで待つ。止めている間の入力と状態の取得は `IllegalStateException("Alice left the server; call rejoin()")`。クライアントの死亡とは数えない。
- `rejoin`: クライアントを起動し直し、プロキシ経由で入口のサーバーに参加する。`leave` していなければ `IllegalStateException`。テストが `rejoin` せずに終わったら、次のテストの前にハーネスが起動し直す。
- `leave` / `rejoin` は要件 A の一覧には無いが、2 つ目の受け入れテスト（ログアウトと再参加）を書く手段が今の公開 API に無いので足す。Paper 1 台でも動く。
- `network.server.players` は全員、`backend("res").players` と `backend("res").player(name)` は今そこに居るプレイヤーだけを返す。`Player.server` はプロキシのまま（`players` の持ち主）。
- バックエンドの `join` / `test` / `stop` は `IllegalStateException`（プロキシが管理する）。

`backend` の検査（違反は `SetupException`）:

- `ProxyType` でない種類で `backend` を呼んだ / プロキシなのに 1 つも無い / 短い label が重複した。
- `backend` の中で、バックエンドごとに意味を持たない項目（`label`・`isolation`・`testTimeout`・`joinTimeout`・`installTimeout`・`clientHeap`）を変えた。使えるのは `serverHeap`・`startTimeout`・`plugins`・`serverFiles`・`file`・`port`。
- プロキシ自身に `plugins` を宣言した（Velocity のプラグインは対象外）。
- `<label>-<短い label>` が今の label の規則（kebab case、40 文字まで）に合わない。

プロキシの `serverHeap` の既定は `512M`（Paper は今までどおり `2G`）。

### 2.2 サーバー上のコード（B）

```kotlin
// party.morino.fukurou.server
public fun interface ServerBlock<out R> : Callable<@UnsafeVariance R>, Serializable

// GameServer
public suspend fun <R> run(timeout: Duration = 30.seconds, block: ServerBlock<R>): R    // step: server / run / テストクラスの単純名

// party.morino.fukurou.error
public class ServerAssertionError : AssertionError { val remoteType: String; val remoteStackTrace: String }
// 既存の ServerTaskException に cause を渡せるようにする。run では task = "run"
```

- ブロックは Bukkit のメインスレッドで動く。`suspend` ではない。`CompletionStage` を返しても待たない。
- 外の値は**コピー**で渡る。戻り値も直列化して返る。使える型は Java の `Serializable`（文字列・数値・`List`・`UUID`・`data class X(...) : java.io.Serializable` など）と `Unit`・`null`。
- `Player`・`Entity`・`Location` などの Bukkit の物は返せない。必要な値だけを取り出して返す。

| 書き方 | 結果 |
| --- | --- |
| `val name = "Alice"; server.run { name }` | 動く |
| `var n = 1; server.run { n++ }` | サーバーのコピーだけが変わる。テスト側の `n` は 1 のまま |
| テストクラスのプロパティやメソッドを使う | `this`（テストクラス）を捕まえるので送る前に失敗する。ローカルの `val` に写すか、トップレベルの関数にする |
| `alice`（fukurou の `Player`）を使う | 同じく失敗する。`alice.name` をローカルの `val` に写す |
| `object` やトップレベルの `var` を変える | サーバー側の別の実体が変わる。セッションの間は残る |

- 捕まえた値を直列化できないときは、送る前に `IllegalArgumentException`。「どのクラスが直列化できないか」と「ローカルの val に写す」ことをメッセージに書く。
- `GameServer` を受け手に持つブロック（`test { }`・`fixture { }`・`setUp` など）の中では、修飾しない `run { }` もこのメンバーになる。ただのスコープ関数には `kotlin.run { }` と書く（`repeat` と同じ注意として `docs/usage.md` に載せる）。§1.1 の `leashHorse` はこれを使っている。
- ステップの label はブロックを書いたクラスの単純名（ラムダに名前が無いため）。名前を付けるには `step("spawn a horse") { server.run { … } }`。

### 2.3 HTTP と設定（C）

```kotlin
// ServerSpec
public fun port(name: String): Int                        // 名前は ^[a-z0-9]+(?:-[a-z0-9]+)*$。同じ名前の 2 回目は同じ番号
public fun file(path: String, content: String)            // サーバーのディレクトリからの相対パス

// GameServer
public fun http(port: String): HttpTarget                 // 宣言していない名前は一覧つきの IllegalArgumentException

// party.morino.fukurou.http
public interface HttpTarget {
    public val port: Int
    public val baseUri: URI                               // http://127.0.0.1:<port>
    public suspend fun get(path: String, headers: Map<String, String> = emptyMap()): HttpReply
    public suspend fun post(path: String, body: String, headers: Map<String, String> = emptyMap()): HttpReply
    public suspend fun request(                           // step: server / http / "GET api /health"
        method: String, path: String, body: String? = null,
        headers: Map<String, String> = emptyMap(), timeout: Duration = 10.seconds,
    ): HttpReply
}
public class HttpReply {
    public val status: Int
    public val headers: Map<String, List<String>>
    public val text: String                               // Content-Type の charset、無ければ UTF-8
    public fun header(name: String): String?              // 大文字小文字を区別しない。最初の値
    public fun json(): JsonElement                        // JSON でなければ本文の先頭つきの AssertionError
}
public class HttpConnectionError : AssertionError         // 接続の拒否・切断・時間切れ
```

- 4xx / 5xx は例外にしない。状態コードはテストが確かめる。リダイレクトは追わない。`post` に `Content-Type` が無ければ `application/json` を付ける。
- 宛先は自分が起動したサーバーの `127.0.0.1` だけ。`path` は `/` で始まる（クエリは含めてよい）。
- `file` は絶対パスと `..` を含むパスを `SetupException` にする。重ねる順は「`serverFiles` のディレクトリ（宣言順）→ `file` → fukurou が管理するファイル（`server.properties`・`eula.txt`・`agent.properties`・`velocity.toml`・`forwarding.secret`）」で、後のものが勝つ。セッションごとに書き直す。
- `file` の中身は harness.log にも result.json にも書かない（パスだけを残す）。

---

## 3. ラムダの直列化（実験の結果）

Gradle 9.9.4・JDK 25 で小さなプロジェクトをコンパイルし、テストの JVM で直列化したラムダを**別の JVM**（JDK だけをクラスパスに持つ）で復元して呼んだ。
クラスは `java.class.path` を `URLClassLoader` に渡して読ませた。Kotlin 2.4.20（fukurou）と 2.5.0（Tazuna）で、結果は同じだった。2.4.20 では fukurou と同じ `languageVersion` 2.2 でも確かめた。

| 確かめたこと | 結果 |
| --- | --- |
| コンパイラの出力 | `invokedynamic`（`LambdaMetafactory.altMetafactory`）と、テストクラスの `$deserializeLambda$`。ブロックごとのクラスファイルは無い |
| `fun interface ServerBlock<out R> : Callable<…>, Serializable` | コンパイルできる。受け取る側は `Callable` にキャストするだけで呼べる |
| `server.run { }` の解決 | メンバーが `kotlin.run` に勝つ。受け手が `GameServer` の関数の中の修飾しない `run { }` も同じ |
| 捕まえた `val` | コピーされて動く。直列化した大きさはどれも 1 KB 未満 |
| 捕まえた `var` | コピーされる。サーバーで 2、テスト側は 1 のまま |
| `this` / `Serializable` でない物 | 送る側で `NotSerializableException: <クラス名>` |
| トップレベルの関数・`object`・中の `map { }`・JUnit の `assertEquals` | サーバー側で動く。失敗は `AssertionFailedError` としてスタックトレースにテストの行番号つきで出る |
| `Unit` を返すブロック | **`kotlin.Unit` は `Serializable` ではない**。戻り値の印を別に送る必要がある（§6） |
| `Serializable` でない `data class` を返す | サーバー側で `NotSerializableException` |
| ブロックを書いたクラス | **サーバー側で初期化される**（`companion object` の `init` が走る）。ブロックが別のラムダの中にあれば、初期化されるのはそのラムダのクラスだけ |
| `java.class.path` | Gradle のテストの JVM で、テストの実行時クラスパスがすべて入っている |

最後から 2 つ目のため、`companion object` に `@RegisterExtension` を置いたテストクラスでは、拡張のコンストラクターがサーバーでも走る。
`GameServerExtension` のコンストラクターはサーバーを起動しないので害は無いが、重い初期化を `companion object` に書かないよう `docs/usage.md` に注意を載せる。

---

## 4. ネットワークの中身（A）

### 4.1 Velocity の入手と Java

2026-12-11 に `https://fill.papermc.io/v3/projects/velocity` で確かめた値:

| 版 | 最新のビルド | チャンネル | Java の下限 |
| --- | --- | --- | --- |
| 4.3.2-SNAPSHOT | 56 | BETA | 25 |
| 4.3.1 | 45 | STABLE | 25 |
| 4.3.0 | 44 | STABLE | 25 |
| 3.5.1 | 615 | RECOMMENDED（非推奨の版） | 21 |

- 取得の形は Paper と同じ（`/versions/<版>/builds`、ダウンロードのキーは `server:default`）なので `PaperApi` の `projectUrl` と `PaperBuild` を使い回す。
- `version = null` なら新しい版から順に見て、`channel` に合うビルドがある最初の版を使う。`Stable` では 4.3.1 になる。見つからなければ `SetupException`。`RECOMMENDED` は `PaperBuildPicker` が知らないので自動では選ばない（`version` と `build` を固定すれば使える）。
- Java は fill の `/versions/<版>` の `java.version.minimum` を使う。`ServerPlatform` に `suspend fun requiredJava(): Int?`（既定は null で、今までどおり Mojang の値）を足し、`ServerJavaResolver` と `JavaCheck` はこの値を受け取る。無ければ Temurin 25 を今の仕組みがダウンロードする。バックエンドの Java はバックエンドごとに今までどおり決まる。
- **対応していない Minecraft**: Velocity 4.3.1 が知る最後のプロトコルは 26.3（777）。ソースを読む限り、知らない版のクライアントはプロキシのログに残らずに切断されるので、参加の時間切れになる。このときの `HarnessTimeoutException` に「Velocity <版> が Minecraft <版> に対応していない可能性がある」と添える。

### 4.2 起動と停止

1. プロキシの `ServerInstance.start` が、起動ごとに forwarding secret（16 バイトの乱数の 16 進）を作る。
2. バックエンドを**宣言順に 1 台ずつ**起動し、今の準備完了の確認（RCON・プラグイン・エージェント）まで終える。
3. 各バックエンドのポートを `velocity.toml` に書き、プロキシを起動する。
4. プレイヤーを 1 人ずつ、プロキシのアドレスへ参加させる。

停止はクライアント → プロキシ → バックエンドの順。`@FreshServer` と `Isolation.FreshServer` は全部を起動し直す。途中の失敗では起動済みのものをすべて止める。
バックエンドの起動の失敗は、そのバックエンドの result.json と、プロキシの `server-start` の失敗（メッセージにバックエンドの label を入れる）の両方に書く。

`ProvisionRequest` に 2 つ足す（どちらも既定は「無し」なので、Paper 1 台の動きは変わらない）。

```kotlin
val forwarding: ProxyForwarding? = null                   // バックエンドへ。secret を持ち、toString では伏せる
val backends: List<BackendAddress> = emptyList()          // プロキシへ。(label, host, port) の宣言順
```

**Velocity が書くもの**（`engine/velocity/VelocityConfig`）:

```toml
config-version = "2.9"
bind = "127.0.0.1:<port>"
online-mode = false
player-info-forwarding-mode = "modern"
forwarding-secret-file = "forwarding.secret"
[servers]
res = "127.0.0.1:<port>"
main = "127.0.0.1:<port>"
try = ["res"]
[forced-hosts]
[advanced]
login-ratelimit = 0
failover-on-unexpected-server-disconnect = false
```

- `config-version` が無いと古い設定と見なされて移行が走るので、必ず書く。
- `login-ratelimit = 0`: 既定の 3 秒では `leave` の直後の `rejoin` が切断される。
- `failover-… = false` と `try` を入口だけにすることで、サーバーの停止やキックのときに黙って別のサーバーへ移らない。
- bStats は `plugins/bStats/config.txt` に `enabled=false` を書いて止める。

**Paper が書くもの**: `config/paper-global.yml` の `proxies.velocity` に `enabled: true`・`online-mode: false`・`secret`。利用者のファイルが無ければこの項目だけのファイルを作る（残りは Paper が補う）。あって `proxies:` の行が無ければ末尾に足す。`proxies:` があれば `SetupException`（YAML のライブラリは足さない）。

**VelocityPlatform**: `readyPattern = Done \(`、`portConflictPattern = Can't bind to`、`openChannel = null`、能力は無し。`ServerBoot.stop` は、経路が無い種類では穏やかな停止を 60 秒待たず、すぐに TERM を送る（Velocity はシャットダウンフックで閉じる）。

プロキシに対する `command`・`fill`・`setBlock`・`time`・`weatherClear`・`block`・`entities`・`worldState`・`currentTick`・`awaitTicks`・`events`・`execute`・`run` は `UnsupportedCapabilityException`。メッセージで `server.backend("res")` を使うよう案内する。

### 4.3 今のクラスに要る変更

| クラス | 変更 |
| --- | --- |
| `ServerInstance` | バックエンドのリストと親（プロキシ）への参照を持つ。起動・停止・中断・作り直し・生存確認を §4.2 の順に伝える。`markLogs` / `skipMarked` / イベントの記録器を閉じる処理もバックエンドへ伝える。バックエンドのログはプロキシの `logRanges` には入れない（run ディレクトリの外を指すため）。バックエンドの result.json は `planned = []` で開く。`Isolation.Reset` なのに `ResetPlanner` が無い、という起動時の検査は、プロキシではバックエンドの能力を見る。 |
| `StepHost` / `StepRunner` | `StepHost.recorder: StepHost`（既定は自分、バックエンドではプロキシ）を足す。`resolve` と `deadlineOf` は `host.recorder` で実行中のテストを探し、`recorder !== host` なら label の頭に `<短い label>: ` を付ける。例外の分類は今までどおり記録先のサーバーで行うので、1 台の死亡でネットワーク全体が dead になる。 |
| `JoinCoordinator` | 接続先はプロキシの `joinAddress`、参加の行を見るのは入口のバックエンドのログ。生存確認は全サーバー。クライアントを 1 台ずつ起動するゲートは変えない。 |
| `PlayerSession` | サーバー側の操作（`teleport`・`gamemode`・`op`・`deop`・`give`・`look`・`state`・`sendCommand`・Audience・ボスバー）の宛先を `currentServer` にする。呼ぶたびに決める。`leave` した状態を持つ。 |
| `PlayerLocator`（新規） | 居場所を決める（下）。 |
| `Resetter` | 計画をバックエンドごとに作る。入口には全員、ほかには空の参加者で `ResetPlanner.plan` を呼ぶ（空でも足場・エンティティ・時刻・天気のコマンドは計画に入る）。誰も居ないサーバーでは足場のチャンクが読み込まれず `fill` が失敗しうるので、`plan` に `keepLoaded: Boolean = false` を足し、バックエンドでは true を渡す。true なら `VanillaResetPlanner` が計画の先頭に足場の範囲の `forceload add` を入れる（既に指定済みという応答は無視する）。Paper 1 台では false なので計画は変わらない。画面の正規化と `settle` は全体で 1 回。 |
| `ServerInstance.prepareTest` | リセットの前に、入口に居ないプレイヤーを `/server <入口>` で戻す（ステップにしない）。戻れなければ今の dirty と同じく起動し直す。`leave` したままのプレイヤーも起動し直す。 |
| `AudienceDispatcher` | プロキシ宛ては全プレイヤーへ、それぞれの `currentServer` の経路で送る。 |
| `ServerLease` / `MemoryBudget` | 見積もりに全サーバーを足す（下）。リースは 1 ネットワークで 1 つのまま。 |
| `LeaseRegistry` | 古い run ディレクトリの片付けで残す id に、バックエンドの run id を含める。 |
| 記録係（`RunRecorder`） | 変更なし。バックエンドごとに 1 つ作る。テスト 0 件の run は今も `passed` になる。 |

**居場所の決め方**: `ServerPlatform` に `leftPattern(player): Regex`（Paper は `<name> lost connection`。文字列は `engine/paper` だけに置く）を足す。
参加は `<name>[<address>] logged in with entity id` で見る。`joined the game` と `left the game` は、プラグインが消したり書き換えたりできるので使わない。
バックエンドごとにセッションの開始からのログを見て、その名前の最後の参加・退出の行が「参加」なら、そこに居ると数える。

- ちょうど 1 台ならそこが `currentServer`。移動の途中（0 台か 2 台）では、最後に確定した場所を返す。
- `awaitServer(x)` は「x だけが参加中」を待つ。実際の Velocity 4.3.1 と Paper 26.3 のログでは、移動先の参加の行が、元のサーバーの退出の行と同じ秒に出ていた。2 台が参加中に見える瞬間があると考える。
- 移動後の UUID はオフラインの UUID と一致する（ログの `UUID of player Alice is 10920508-…` と `OfflinePlayer:Alice` の計算値を比べて確かめた）。

**メモリの見積もり**:

```text
(プロキシの serverHeap + 750) + Σ(バックエンドの serverHeap + 750) + プレイヤー数 × (clientHeap + 900)
```

§1.1 の構成では (512+750) + 2×(1024+750) + (1536+900) = 7,246 MB。

### 4.4 記録

- run ディレクトリは `velocity-26.3-tazuna`・`paper-26.3-tazuna-res`・`paper-26.3-tazuna-main` の 3 つ。スクリーンショットとクライアントのログはプロキシの下に置く。
- プロキシの result.json は `minecraft.server = "velocity"`、`minecraft.version` はクライアントの版、`build` / `channel` は Velocity のもの。
- schema は `minecraft.server` を `const: "paper"` から `{"type":"string","pattern":"^[a-z][a-z0-9]*$","default":"paper"}` に広げる。`result.backends` は足さない（ビューアは label ごとに並べるので、今は要らない）。

---

## 5. HTTP と設定の中身（C）

- **ポート**: 20000〜29999 から選び、bind できることと、JVM の中で渡し済みでないことを確かめて返す。Linux が自動で割り当てる範囲（既定 32768〜）の外なので、宣言から起動までの間にほかの接続に取られにくい。起動までに取られた場合、fukurou は検知しない（プラグインが自分のログに書き、テストでは接続の失敗になる）。
- **ファイル**: `ServerInstance.serverFiles()` が作る `server-files` ディレクトリに、`file` の中身を最後に書く。`provision` は今までどおりこのディレクトリをコピーするので、`ServerBoot` と `PaperDirectory` は変えない。
- **要求**: `java.net.http.HttpClient`（HTTP/1.1）。テストの期限と取り消しに従う。
- **記録**: `RunObserver.httpExchanged(testId, info, provisionalStepId)` を足す（`screenshotTaken` と同じ形）。`steps[].http` に入れる。

```json
{"method":"POST","url":"http://127.0.0.1:23456/token","status":200,"requestBody":"…","responseBody":"…"}
```

- 本文はそれぞれ先頭の 4,096 文字まで。応答が無ければ `status` と `responseBody` は null。
- **ヘッダーは記録しない**（`Authorization` や `Cookie` が入る）。label にはクエリも本文も入れない。結果は公開のサイトに載ることがあるので、本物の資格情報を URL と本文に入れないよう `docs/usage.md` に書く。
- `eventually` の試行はステップにならない（今の規則）。試行ごとの「メソッド・パス・状態コード」は harness.log に残す。最後の応答を result.json に残したければ、`eventually` の外でもう一度要求する。
- ビューアの表示は変えない。`contract.ts` に型だけ足す（コンパイル後の `ui/dist` は変わらない見込み。CI の差分の確認で確かめる）。

---

## 6. エージェントのプロトコルの追加（B）

```text
→ {"id":N,"op":"run","block":"<base64>","classpath":["/abs/…"],"plugins":["Tazuna"],"timeoutMs":30000}
← {"id":N,"ok":true,"result":{"value":"<base64>"|null,"unit":false}}
← {"id":N,"ok":false,"error":{"type":"task_failed","message":"…","exception":"…","stackTrace":"…","assertion":true}}
```

- `block` と `value` は Java の直列化（base64）。`unit` は戻り値が `kotlin.Unit` のときに true（クラス名で見分ける）で、`value` は null になる。`assertion` は投げられたものが `AssertionError` のときに true。
- `classpath` はテストの JVM の `java.class.path`（絶対パスにし、無いものは除く）。`plugins` は検証済みのプラグイン名で、テスト対象 → 依存の順。
- 同じ接続・同じトークン・同じ 16 MiB の上限を使う。新しいポートは開けない。**このトークンを持つ者はサーバーで任意のコードを動かせる**ので、エージェントは今までどおり 127.0.0.1 だけで待ち受け、認証の前の `run` は拒む。
- 受け取ってから直列化して返すまで、すべてメインスレッドで行う（クラスの初期化が Bukkit に触れてもよいように）。`timeoutMs` の扱いは `execute` と同じ。
- 接続が切れた後に送り直さないのも `execute` と同じ（`AgentRequestException("connection_lost")`）。
- `run` を知らない古いエージェントは考えない（エージェントは常に同じ fukurou の jar から入る）。

**クラスローダー**（`CodeLoader`）: 次の順に探す。

1. Paper（`Bukkit.class.getClassLoader()`）。Bukkit・Adventure・Gson など。
2. `plugins` の各プラグインのクラスローダー。プラグインが読み込んだ Kotlin もここから来る。
3. `classpath` のファイル。

同じ `classpath` と `plugins` の組には同じローダーを使い、サーバーが止まるまで残す（`object` の状態が呼び出しをまたいで残る）。復元する `ObjectInputStream` もこのローダーで引く。

**テスト側の例外**:

| サーバーで起きたこと | テスト側 |
| --- | --- |
| `AssertionError` | `ServerAssertionError`。`eventually` が再試行する |
| それ以外の例外 | `ServerTaskException(task = "run", remoteType, message, remoteStackTrace)` |
| 戻り値を直列化できない | `ServerTaskException`。メッセージに「必要な値だけを返す」ことを書く |
| 時間切れ | `HarnessTimeoutException`（`execute` と同じ） |
| `UnsupportedClassVersionError` | `ServerTaskException`。「テストのクラスは Java N 向けで、サーバーは Java M。`fukurou.serverJava=current` を使う」と案内する |

前の 2 つは、サーバーのスタックトレースを `cause` のメッセージとしても付ける（IDE と JUnit の報告にそのまま出るように）。

**限界**:

- サーバーの Java は、テストのクラス（fukurou 自身は Java 21）を読める版でなければならない。`auto` がそれより古い Java を選ぶ版（1.20.4 までは Java 17）では `fukurou.serverJava=current` が要る。
- プラグインの jar が依存を別のパッケージへ移している（shadow の relocate）場合、テストから見えるクラスとは別物になる。プラグイン自身のクラスは影響を受けない。

---

## 7. テスト

どの担当も、自分の変更の単体テストと結合テストを書く。クライアントを使うテストは CI だけで動かす。

| 担当 | 単体（`check`） | 結合 |
| --- | --- | --- |
| A | `VelocityConfigTest`（toml）、`VelocityBuildTest`（保存した fill の応答から版とビルドを選ぶ）、`ForwardingConfigTest`（`paper-global.yml` の 3 通り）、`BackendSpecTest`（§2.1 の検査）、`PlayerLocatorTest`（移動・往復・途中・再参加のログ）、`NetworkInstanceTest`（偽のプラットフォームで、起動と停止の順・途中の失敗・ステップの記録先と接頭辞・1 台の死亡）、`MemoryBudgetTest` に 7,246 MB の例、`ServerLease` の片付けでバックエンドの run が残ること | `e2eTest` の `NetworkTest`: Paper 2 台 + Velocity + クライアント 1 台。`switchTo` の往復、プラグインの転送（`run` から `player.transfer` ではなく BungeeCord チャンネルの `Connect`）を `awaitServer` で待つ、移動後の `teleport` と `state`、`leave` / `rejoin`、テストの後に入口へ戻ること |
| B | `ServerBlockTest`（直列化・`this` を捕まえたときのメッセージ）、`AgentAccessTest`（`FakeAgent` で値・`Unit`・`null`・2 種類の例外・切断） | `agentTest` の `InlineCodeTest`: ワールドの操作と値の取得、`Unit`、`AssertionError` と `eventually`、例外のスタックトレースの行番号、コンパニオンプラグインのクラスが同一であること（今ある `FukurouE2eCompanionPlugin` を `JavaPlugin.getPlugin` に渡して確かめるので、C のファイルは変えない）、`Bukkit.isPrimaryThread()`、`object` の状態が残ること |
| C | `HttpTargetTest`（JDK の `HttpServer`。状態・ヘッダー・文字コード・JSON・接続の拒否・時間切れ）、`ServerFileTest`（重ねる順・`..` の拒否）、`PortTest`、`ResultSchemaTest` に `steps[].http`、記録にヘッダーが出ないこと | `agentTest` の `HttpTest`: コンパニオンプラグインが `file` で書いた設定のポートで HTTP サーバーを開き、`get` と `post` が記録される |

- D の確認は、今の `SmokeTest`・`MultiServerTest`・`V3Test`・`AgentIntegrationTest` を**変えずに**通すこと。
- `NetworkTest` は最新の stable の行だけで動かす。最新の alpha では Velocity がまだ対応していないことがあり、fukurou では直せない理由で CI が落ちるため。`e2eTest` は `fukurou.paperChannel=alpha` のとき `NetworkTest` を外す。

---

## 8. 担当するファイル

### 8.1 継ぎ目のコミット（最初に 1 つ）

A の担当が最初に作り、`check` を通してから B と C が分岐する。複数の担当が触るファイルはここで**すべて**変え終え、以後は下の持ち主だけが触る。
未実装の部分は `TODO("A")` のように投げる。

| ファイル | 継ぎ目で入れるもの | 以後の持ち主 |
| --- | --- | --- |
| `server/GameServer.kt` | `backend`・`run`・`http` の宣言 | A |
| `server/ServerSpec.kt`・`server/ServerDefinition.kt` | `backend`・`port`・`file` の宣言と保持 | A |
| `server/ServerBlock.kt`、`http/HttpTarget.kt`・`HttpReply.kt`・`HttpConnectionError.kt` | 公開の型 | B / C |
| `engine/session/ServerInstance.kt` | `run` → `agentAccess.run(...)`、`http` → `HttpAccess`、`serverFiles()` → `ServerFileSet.write(...)` への 1 行ずつの委譲 | A |
| `engine/agent/AgentAccess.kt` | `run` の宣言 | B |
| `engine/http/HttpAccess.kt`・`engine/boot/ServerFileSet.kt`・`engine/process/FreePort.kt`（`reserve()`） | 宣言 | C |
| `result/RunObserver.kt`・`result/model/step/HttpExchangeInfo.kt`・`StepResult.kt` | `httpExchanged`・`steps[].http` | C |
| `schema/result.v2.json`・`ui/viewer/src/contract.ts`・`docs/contract.md` | `minecraft.server` と `steps[].http` の両方 | C |
| `docs/usage.md` | 「Networks」「Inline server code」「HTTP and files」の空の節 | 節ごとに A / B / C |
| `spi/ServerPlatform.kt`・`spi/model/*` と、テスト側の `ServerApiTest`・`junit/fixture/platform/Fake*` | `requiredJava`・`leftPattern`・`forwarding`・`backends` の宣言と、それに合わせた偽物の更新 | A |
| `kotlin/build.gradle.kts`・`.github/workflows/ci.yml` | `agentTest` に `paper-api`（と `repo.papermc.io`）と `project(":e2e-companion")`、`e2eTest` の alpha での除外 | A |

### 8.2 その後の持ち主

| 担当 | ファイル（`engine/` などは `kotlin/src/main/kotlin/party/morino/fukurou/` の下） |
| --- | --- |
| A | 新規 `server/velocity/*`・`engine/velocity/*`・`engine/session/PlayerLocator.kt`。変更 `player/Player.kt`・`engine/session/*`・`engine/step/StepRunner.kt`・`engine/test/StepHost.kt`・`engine/audience/*`・`engine/boot/ServerBoot.kt`・`engine/boot/JavaCheck.kt`・`engine/java/ServerJavaResolver.kt`・`engine/paper/*`・`spi/ServerPlatform.kt`・`spi/model/*`・`junit/*`・`FukurouConfig.kt`、`README.md`、`e2eTest/**` |
| B | `kotlin/agent/**`（新規 `CodeLoader.java`・`RunBlock.java`、変更 `Operations.java`・`Protocol.java`）、`engine/agent/*`・`server/ServerBlock.kt`・`error/ServerTaskException.kt`・`error/ServerAssertionError.kt`、`FakeAgent.kt`・`AgentAccessTest.kt`・`agentTest/**/InlineCodeTest.kt` |
| C | `http/*`・`engine/http/*`・`engine/boot/ServerFileSet.kt`・`engine/process/FreePort.kt`・`result/**`・`schema/*`・`contract.ts`、`kotlin/e2e-companion/**`（HTTP サーバーを足す）・`agentTest/**/HttpTest.kt` |

- 持ち主でないファイルに変更が要ると分かったら、自分では変えず、持ち主に頼む。
- `PaperApi` を Velocity で使い回す変更と、`ServerPlatform` の追加（`requiredJava`・`leftPattern`）は A だけが触る。
- `e2eTest` に B と C のテストは足さない。クライアントが要らないので `agentTest` で足りる。
- マージの順は 継ぎ目 → B → C → A。B と C は互いに依存しない。A の `NetworkTest` は B の `run` を使う。
- MineAuth で HTTP のテストを試す PR は C がマージされた後の別の作業にする。

---

## 9. 採らなかった案

| 案 | 理由 |
| --- | --- |
| `Velocity(backends = listOf(...))` のように種類の値に持たせる | プラグインの出どころやファイルまで値に入り、`ServerSpec` と同じものを二重に作ることになる。 |
| バックエンドごとに `Paper` の設定を変える | 頼まれていない。全バックエンドで共通にする。 |
| Velocity の標準入力へコマンドを送る | 子プロセスの入力は `/dev/null` で、起動の仕組みを変えることになる。 |
| `switchTo` に `/send` を使う | プレイヤーが `/server` を打つ本物の経路を通らない。 |
| 居場所を Velocity のログで決める | 接続の途中の行が混ざり、移動先が操作を受けられる時点も分からない。 |
| 居場所をエージェントに毎回聞く | `agent = false` で使えず、入力のたびに全サーバーへの往復が増える。 |
| 全サーバーを 1 つの result.json にまとめる | run ディレクトリと schema の形が変わる。 |
| 同じテストをバックエンドの result.json にも載せる | テストの件数が台数倍になる。 |
| `run` を拡張関数にする | import を忘れると `kotlin.run` になり、黙ってテストの JVM で動く。 |
| `run` を `onServer` などの別名にする | メンバーなら安全に解決されることを確かめた。頼まれた名前を保つ。 |
| `agent-api` に Java のブロック型を置く | コアのコンパイル時に見えず、JDK の `Callable` で足りる。 |
| 戻り値を JSON（kotlinx.serialization）にする | 型ごとに `@Serializable` と型引数が要る。`execute` が既にある。 |
| ブロックを `suspend` にする / `CompletionStage` を待つ | メインスレッドで動かす意味と合わず、待ちは `eventually` で書ける。 |
| クラスファイルをソケットで送る | 同じマシンなのでパスで足りる。 |
| ポートをプレースホルダーにして起動時に置き換える | 中身が文字列でなくなり、ほかのバックエンドのポートを書くときに複雑になる。 |
| HTTP のクライアントのライブラリを足す | JDK の `HttpClient` で足りる。 |
| 状態コードが 4xx / 5xx なら例外にする | エラーの応答そのものがテストの対象になる。 |
| YAML のライブラリを足す | `proxies:` の 1 項目のためには重い。 |

---

## 10. まだ確かめていないこと

実装の最初に、担当が確かめる。

| 項目 | 担当 |
| --- | --- |
| 本物の Paper での `CodeLoader`（プラグインのクラスの同一性、`paper-plugin.yml` のプラグイン、Kotlin の重複）。実験の受け手は JDK だけの JVM だった | B |
| 誰も居ないバックエンドで `forceload add` の直後の `fill` と `kill @e` が効くこと（エンティティの読み込みは遅れることがある） | A |
| テスト 0 件の result.json が、ビューア・manifest の生成・`scripts/summarize-results.sh` を通ること（`summarize-results.sh` だけは読んで確かめた） | A |
| 移動の直後のクライアントの入力。読み込み画面の間の T キーが失われるなら、`switchTo` で待つ条件を足す | A |
| §4.2 の最小の `velocity.toml` と `paper-global.yml` を fukurou から起動すること | A |
| Velocity が TERM で 60 秒を待たずに終わること | A |
| `leave` から `rejoin` までに Velocity が古い接続を片付け終えること（「既に接続済み」にならないこと） | A |
| 7,246 MB の見積もりと実際の使用量の差、`ubuntu-24.04` のランナーでの `NetworkTest` の時間 | A |
| `contract.ts` の型の変更で `ui/dist` が変わらないこと | C |
