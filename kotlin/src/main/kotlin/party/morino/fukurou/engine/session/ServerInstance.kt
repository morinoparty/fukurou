package party.morino.fukurou.engine.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import net.kyori.adventure.audience.Audience
import net.kyori.adventure.key.Key
import party.morino.fukurou.Fukurou
import party.morino.fukurou.engine.audience.BossBarSync
import party.morino.fukurou.engine.boot.JavaCheck
import party.morino.fukurou.engine.boot.ServerBoot
import party.morino.fukurou.engine.boot.ServerFileSet
import party.morino.fukurou.engine.http.HttpAccess
import party.morino.fukurou.engine.log.Ansi
import party.morino.fukurou.engine.log.LogWindow
import party.morino.fukurou.engine.log.WindowedLogView
import party.morino.fukurou.engine.net.Sha256
import party.morino.fukurou.engine.process.HostCheck
import party.morino.fukurou.engine.process.ProcessRegistry
import party.morino.fukurou.engine.services.EnginePlatformServices
import party.morino.fukurou.engine.step.StepRunner
import party.morino.fukurou.engine.step.StepScope
import party.morino.fukurou.engine.test.ActiveTests
import party.morino.fukurou.engine.test.StepHost
import party.morino.fukurou.engine.test.TestRun
import party.morino.fukurou.error.ClientDiedException
import party.morino.fukurou.error.FukurouException
import party.morino.fukurou.error.ServerUnavailableException
import party.morino.fukurou.error.SetupException
import party.morino.fukurou.error.UnsupportedCapabilityException
import party.morino.fukurou.http.HttpTarget
import party.morino.fukurou.log.LogMark
import party.morino.fukurou.log.LogMatch
import party.morino.fukurou.log.LogView
import party.morino.fukurou.player.Player
import party.morino.fukurou.player.PlayerProfile
import party.morino.fukurou.plugin.PluginSetBuilder
import party.morino.fukurou.result.ResultWriter
import party.morino.fukurou.result.RunObserver
import party.morino.fukurou.result.RunRecorder
import party.morino.fukurou.result.event.PlannedTest
import party.morino.fukurou.result.event.TestOutcome
import party.morino.fukurou.result.model.enums.RunFailurePhase
import party.morino.fukurou.result.model.enums.SessionKind
import party.morino.fukurou.result.model.enums.TestStatus
import party.morino.fukurou.result.model.kind.IsolationMode
import party.morino.fukurou.result.model.kind.PluginRole
import party.morino.fukurou.result.model.run.MinecraftInfo
import party.morino.fukurou.result.model.run.RunFailure
import party.morino.fukurou.result.model.session.LogInfo
import party.morino.fukurou.result.model.session.LogKind
import party.morino.fukurou.result.model.step.StepPhase
import party.morino.fukurou.result.model.suite.ArenaInfo
import party.morino.fukurou.result.model.suite.PluginInfo
import party.morino.fukurou.result.model.suite.SelectionInfo
import party.morino.fukurou.result.model.suite.SuiteInfo
import party.morino.fukurou.result.model.test.LogRange
import party.morino.fukurou.result.model.test.ResetInfo
import party.morino.fukurou.result.output.ArtifactLayout
import party.morino.fukurou.result.output.HarnessLog
import party.morino.fukurou.result.output.ResultIds
import party.morino.fukurou.result.output.StatusMapper
import kotlinx.serialization.json.JsonElement
import net.kyori.adventure.key.Key as AdventureKey
import party.morino.fukurou.engine.agent.AgentAccess
import party.morino.fukurou.engine.java.ServerJavaResolver
import party.morino.fukurou.event.ServerEvents
import party.morino.fukurou.state.BlockSnapshot
import party.morino.fukurou.state.EntityQuery
import party.morino.fukurou.state.EntitySnapshot
import party.morino.fukurou.state.WorldSnapshot
import party.morino.fukurou.server.CommandCheck
import party.morino.fukurou.server.CommandFailedError
import party.morino.fukurou.server.CommandResponse
import party.morino.fukurou.server.GameServer
import party.morino.fukurou.server.Isolation
import party.morino.fukurou.server.ServerBlock
import party.morino.fukurou.server.ServerDefinition
import party.morino.fukurou.server.ServerType
import party.morino.fukurou.spi.Capabilities
import party.morino.fukurou.spi.Capability
import party.morino.fukurou.spi.CommandChannel
import party.morino.fukurou.spi.PlatformSession
import party.morino.fukurou.spi.ServerPlatform
import party.morino.fukurou.spi.capability.PlayerCommands
import party.morino.fukurou.spi.capability.PluginSupport
import party.morino.fukurou.spi.capability.ResetPlanner
import party.morino.fukurou.spi.capability.WorldCommands
import party.morino.fukurou.spi.model.CommandCall
import party.morino.fukurou.spi.model.CommandRoute
import party.morino.fukurou.spi.model.BackendAddress
import party.morino.fukurou.spi.model.ProvisionRequest
import party.morino.fukurou.spi.model.ProxyForwarding
import party.morino.fukurou.spi.plugin.ResolvedPlugin
import party.morino.fukurou.world.BlockPos
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.isRegularFile
import kotlin.reflect.KClass
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * 起動済みのサーバー（GameServer の実装。セッションの開閉とテストの進行を受け持つ）。
 *
 * 1 インスタンス = 1 run ディレクトリ = 1 つの result.json。fresh-server で作り直しても同じインスタンスのまま
 * セッション（sessions[]）を進める。プレイヤー（PlayerSession）もセッションをまたいで同じインスタンスを使う。
 *
 * JUnit 拡張（WP7）はテストごとに [prepareTest] → [beginTest] → [resetBeforeTest] → 本体 → [finishTest] を呼ぶ。
 * [test] は同じ順序を JUnit なしで行う。
 *
 * プロキシのネットワークでは、プロキシのインスタンスが後ろのサーバー（[backends]）を所有し、起動・停止・テストの進行を
 * まとめて受け持つ。プレイヤーもテストの記録もプロキシのもので、後ろのサーバーの result.json はテスト 0 件になる。
 *
 * @property fukurou 所有者
 * @property definition 凍結した設定
 * @property resultId result の id（run ディレクトリ名）
 * @property layout run ディレクトリの配置
 * @property harness harness.log
 * @property recorder result.json の記録係
 * @property proxy このサーバーを後ろに置くプロキシ。単独のサーバーとプロキシ自身では null
 * @property shortLabel ServerSpec.backend で宣言した名前（"res"）。単独のサーバーとプロキシ自身では label と同じ
 */
internal class ServerInstance private constructor(
    val fukurou: Fukurou,
    val definition: ServerDefinition,
    override val resultId: String,
    val layout: ArtifactLayout,
    val harness: HarnessLog,
    val recorder: RunRecorder,
    private val proxy: ServerInstance?,
    val shortLabel: String,
) : GameServer, PlatformSession, StepHost {
    /** サーバーの種類。 */
    override val type: ServerType get() = definition.type

    /** result id の末尾。 */
    override val label: String get() = definition.label

    /** 後ろのサーバー（宣言順）。プロキシでなければ空。 */
    override var backends: List<ServerInstance> = emptyList()
        private set

    /** プレイヤーが最初に参加するサーバー。プロキシでなければ自分。 */
    val entry: ServerInstance get() = backends.firstOrNull() ?: this

    /** プレイヤーが居られるサーバー。プロキシでなければ自分だけ。 */
    val playable: List<ServerInstance> get() = backends.ifEmpty { listOf(this) }

    /** プレイヤーとテストを持つサーバー（プロキシの後ろのサーバーではプロキシ）。 */
    private val owner: ServerInstance get() = proxy ?: this

    /** ステップを記録するテストが走るサーバー。 */
    override val testHost: StepHost get() = owner

    /** プロキシのテストに載せるステップの label には、どのサーバーのものかを付ける。 */
    override val stepLabelPrefix: String get() = if (proxy == null) "" else "$shortLabel: "

    /** 記録係（RunObserver の境界）。 */
    override val observer: RunObserver get() = recorder

    /** run ごとの作業ディレクトリ。 */
    val dirs: SessionDirs = SessionDirs(fukurou.config.workDir, resultId)

    /** 種類の戦略。1 サーバーにつき 1 つ。 */
    val platform: ServerPlatform = type.createPlatform(
        EnginePlatformServices(fukurou.config, fukurou.downloader, harness::info, harness::warn),
    )

    /** parallel のレーンを起動するスコープ（置き去りにできるよう呼び出し元とは切り離す）。 */
    override val harnessScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("fukurou-$resultId"))

    /** ボスバーの表示の同期。 */
    val bossBars: BossBarSync = BossBarSync(this)

    /** 今のセッションの index（start の前は -1）。 */
    @Volatile
    var sessionIndex: Int = -1
        private set

    /** 今のセッションのサーバーの起動と準備（プロセス・ログ・コマンド経路）。 */
    @Volatile
    private var boot: ServerBoot? = null

    /** 今のセッションの能力。 */
    @Volatile
    private var capabilities: Capabilities = Capabilities.EMPTY

    /** 今のセッションのテスト用のサーバーログの窓。 */
    @Volatile
    private var serverWindow: LogWindow? = null

    /** 今のセッションのサーバーログの全体（プレイヤーの居場所を決める）。 */
    @Volatile
    private var presenceWindow: LogWindow? = null

    /** プレイヤー名 → PlayerSession（セッションをまたいで使い回す）。 */
    private val sessions = ConcurrentHashMap<String, PlayerSession>()

    /** 今のセッションで参加したプレイヤー（参加順）。 */
    private val joined = CopyOnWriteArrayList<PlayerSession>()

    /** 次に使う前に起動し直すプレイヤー → 理由。 */
    val dirty: MutableMap<String, String> = ConcurrentHashMap()

    /** 今のセッションで回収済みのクライアントログ（再起動の前の分）。セッションの終了時にまとめて載せる。 */
    private val collectedLogs = CopyOnWriteArrayList<LogInfo>()

    /** テストの開始時に mark したログ（artifact のパス → 窓）。 */
    @Volatile
    private var marked: List<Pair<String, LogWindow>> = emptyList()

    /** テストの途中でクライアントを起動し直す前の、そのクライアントのログの範囲（logRanges に残す）。 */
    private val closedRanges = ConcurrentHashMap<String, LogRange>()

    /** 解決済みのプラグイン（最初の start で 1 回だけ解決する）。 */
    @Volatile
    private var plugins: List<ResolvedPlugin>? = null

    /** 最初の start で決めたサーバーの java（fukurou.serverJava の解決結果）。 */
    @Volatile
    private var serverJava: Path? = null

    /** このセッションで既にテストを走らせたか（fresh-server の判定）。 */
    @Volatile
    private var sessionRanTest = false

    /** サーバーの死亡や再起動の失敗で以後のテストを走らせない理由。 */
    @Volatile
    var deadReason: String? = null
        private set

    /** 実行中のテストでステップが見たサーバーの死亡。 */
    @Volatile
    private var serverError: ServerUnavailableException? = null

    /** sessionStarted を送り、まだ sessionFinished を送っていないセッションがあるか。 */
    @Volatile
    private var sessionOpen = false

    /** stop 済みか。 */
    @Volatile
    private var closed = false

    /**
     * JVM の終了（Gradle の取り消し・SIGTERM）で中断したか。以後はプロセスの死亡を中断の結果として扱い、
     * run の失敗・テストの結果・未実行のテストの skipped を記録しない（not run のまま残す）。
     */
    @Volatile
    var isInterrupted: Boolean = false
        private set

    /** test { } の計画順。 */
    private var nextOrder = 0

    /** サーバーのコンソールの記録（テストごとの窓）。 */
    override val log: LogView = WindowedLogView(
        window = { serverWindow ?: throw IllegalStateException("$resultId has not been started") },
        source = "the server log ($resultId)",
        artifactPath = { ArtifactLayout.sessionServerLog(sessionIndex) },
        liveness = ::checkLiveness,
        // tearDown など記録しないスコープではテストの期限を使わない
        deadline = { StepRunner.deadlineOf(this) },
    )

    /** クライアントの接続先。 */
    override val joinAddress: InetSocketAddress
        get() = boot?.provisioned?.joinAddress ?: throw IllegalStateException("$resultId has not been started")

    /** 参加済みのプレイヤー（参加順）。プロキシの後ろのサーバーでは、今ここに居るプレイヤーだけ。 */
    override val players: List<Player> get() = playersHere()

    /** players の内部の型の版。 */
    private fun playersHere(): List<PlayerSession> =
        proxy?.joined?.filter { !it.away && it.currentServer === this } ?: joined.toList()

    /** 今のセッションで参加したプレイヤー（PlatformSession）。 */
    override val joinedPlayers: List<String> get() = players.map { it.name }

    /** サーバー全体への Audience。抜けているプレイヤーには送らない。 */
    override fun audiences(): Iterable<Audience> = playersHere().filter { !it.away }

    /** 後ろのサーバー。 */
    override fun backend(label: String): ServerInstance =
        backends.firstOrNull { it.shortLabel == label }
            ?: throw IllegalArgumentException(
                "$resultId has no backend '$label'; backends: ${backends.joinToString(", ") { it.shortLabel }.ifEmpty { "none" }}",
            )

    /** このサーバーのログの最後の参加・退出の行で、プレイヤーが居るかを決める。 */
    fun hasPlayer(name: String): Boolean {
        val window = presenceWindow ?: return false
        return PlayerLocator.isPresent(window.read(), platform.joinedPattern(name), platform.leftPattern(name))
    }

    /** 今のセッションのコマンド経路（PlatformSession）。 */
    override val channel: CommandChannel? get() = boot?.channel

    /** 参加済みのプレイヤー（内部の型のまま）。 */
    val joinedSessions: List<PlayerSession> get() = joined.toList()

    /** 今のセッションのサーバーログのファイル。 */
    val serverLogFile: Path get() = layout.path(ArtifactLayout.sessionServerLog(sessionIndex))

    // --- 起動 --------------------------------------------------------------------

    /**
     * サーバーを起動し、準備完了（レディネス + プラグインの有効化）まで待つ。
     *
     * 失敗は run の失敗（setup / server-start）として記録してから投げる。呼び出し側は記録し直さなくてよい。
     * プロキシでは、後ろのサーバーを宣言順に 1 台ずつ起動し終えてから自分を起動する。
     *
     * @param forwarding プロキシの後ろのサーバーなら、プロキシが決めた設定
     */
    suspend fun start(kind: SessionKind, forwarding: ProxyForwarding? = null) {
        check(!closed) { "$resultId was stopped" }
        var phase = RunFailurePhase.SETUP
        try {
            // setsid などが無いホストでは、ダウンロードより前に止める。Xvfb などはプレイヤーを宣言したときだけ要る
            // （宣言せずに後から join するときは、クライアントを起動する直前に確かめる）
            HostCheck.ensure(fukurou.config)
            if (definition.players.isNotEmpty()) HostCheck.ensureClients()
            if (!fukurou.config.acceptEula) throw SetupException(EULA_MESSAGE)
            // 能力と設定の整合は、ダウンロードや起動より前に確かめる（プラグインを入れられない種類など）
            validate(platform.bind(this))
            val resolved = resolvePlugins()
            phase = RunFailurePhase.SERVER_START
            beginSession(kind)
            val shared = if (backends.isEmpty()) forwarding else ProxyForwarding(newSecret())
            for (backend in backends) {
                try {
                    backend.start(kind, shared)
                } catch (error: Throwable) {
                    if (error is CancellationException) throw error
                    throw FukurouException("backend ${backend.shortLabel} did not start: ${StatusMapper.messageOf(error)}", error)
                }
            }
            // エージェントへの接続は startTimeout の残り時間で待つ（v3 設計 §1.1）
            val bootStarted = TimeSource.Monotonic.markNow()
            val started = ServerBoot.boot(
                platform = platform,
                name = resultId,
                request = ProvisionRequest(
                    serverDir = dirs.serverDir,
                    sessionIndex = sessionIndex,
                    plugins = resolved,
                    serverFiles = serverFiles(),
                    // 参加者の数だけでは足りない利用（後から join する）もあるので、Paper の既定を下限にする
                    maxPlayers = maxOf(owner.definition.players.size, MIN_MAX_PLAYERS),
                    serverHeap = definition.serverHeap,
                    serverJava = checkNotNull(serverJava) { "server java is resolved with the plugins" },
                    forwarding = shared,
                    backends = backends.map { BackendAddress(it.shortLabel, it.joinAddress.hostString, it.joinAddress.port) },
                ),
                prepare = dirs::wipeServerDir,
                logFile = serverLogFile,
                artifactPath = ArtifactLayout.sessionServerLog(sessionIndex),
                timeout = definition.startTimeout,
                warn = harness::warn,
            )
            boot = started
            serverWindow = LogWindow(started.logFile)
            presenceWindow = LogWindow(started.logFile)
            capabilities = platform.bind(this)
            checkPlugins(resolved)
            // サーバー内エージェント（v3）に接続する。種類がエージェントを入れなければ何もしない
            val agentBudget = (definition.startTimeout - bootStarted.elapsedNow()).coerceAtLeast(MIN_AGENT_CONNECT)
            agent.connect(started.provisioned.agentEndpoint, agentBudget)
            harness.info("session $sessionIndex (${kind.name.lowercase()}): $resultId is ready at ${started.provisioned.joinAddress}")
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            // 中断でプロセスが止められた結果の失敗は、起動の失敗として記録しない
            if (isShuttingDown()) throw error
            val message = StatusMapper.messageOf(error)
            harness.error("${phase.name.lowercase()} failed: $message", error)
            recorder.runFailed(phase, message)
            deadReason = message
            // 起動の途中で止まったプロセスを残さず、ここまでのログを回収する
            withContext(NonCancellable) { runCatching { stopSession(message) } }
            throw error
        }
    }

    /** 宣言したプレイヤーのクライアントを先にインストールする（全員の参加より前）。 */
    suspend fun install(profiles: List<PlayerProfile>) {
        // Xvfb などが無いホストでは、クライアントのダウンロードより前に止める
        if (profiles.isNotEmpty()) HostCheck.ensureClients()
        profiles.forEach { playerSession(it).ensureInstalled() }
    }

    /** セッションの状態を新しくして sessionStarted を送る。 */
    private fun beginSession(kind: SessionKind) {
        sessionIndex++
        sessionRanTest = false
        joined.clear()
        dirty.clear()
        collectedLogs.clear()
        marked = emptyList()
        serverError = null
        sessions.values.forEach { it.launches = 0 }
        bossBars.reset()
        sessionOpen = true
        recorder.sessionStarted(sessionIndex, kind)
    }

    /** 能力と設定の整合を検査する（§1.3）。 */
    private fun validate(capabilities: Capabilities) {
        if (definition.plugins.isNotEmpty() && capabilities.get(PluginSupport::class) == null) {
            throw SetupException("${type.id} servers cannot load plugins (no PluginSupport capability); remove plugins { } from $label")
        }
        // リセットするのは後ろのサーバーなので、プロキシではその能力を見る。後ろのサーバー自身は調べ直さない
        val planners = if (backends.isEmpty()) listOf(capabilities) else backends.map { it.platform.bind(it) }
        if (proxy == null && definition.isolation is Isolation.Reset && planners.any { it.get(ResetPlanner::class) == null }) {
            throw SetupException(
                "${type.id} servers cannot reset between tests (no ResetPlanner capability); " +
                    "set isolation = Isolation.FreshServer or Isolation.None on $label",
            )
        }
    }

    /** プラグインを解決し、サーバーの Java が足りるかを確かめる（最初の start だけ）。 */
    private suspend fun resolvePlugins(): List<ResolvedPlugin> {
        plugins?.let { return it }
        val resolved = fukurou.pluginResolver.resolve(definition.plugins)
        resolved.forEach { harness.info("plugin ${it.file} (${it.role}${it.source?.let { source -> ", $source" }.orEmpty()})") }
        // fukurou.serverJava（auto / current / パス）から実際の java を決める（v3 設計 §3）
        val ownJava = platform.requiredJava()
        val required = ownJava ?: fukurou.mojang.javaMajor(type.minecraftVersion.id)
        val java = ServerJavaResolver.resolve(fukurou, required, resolved, harness::info, harness::warn)
        val subject = if (ownJava == null) "Minecraft ${type.minecraftVersion.id}" else "the ${type.id} server"
        JavaCheck.check(subject, required, java, resolved, harness::warn)
        serverJava = java
        plugins = resolved
        return resolved
    }

    /** プラグインの有効化を確かめ、serverReady を送る。無効なプラグインがあれば SetupException。 */
    private suspend fun checkPlugins(resolved: List<ResolvedPlugin>) {
        val support = capabilities.get(PluginSupport::class)
        val enabled = if (support != null && resolved.isNotEmpty()) {
            support.checkEnabled(::readServerLog, resolved, PLUGIN_CHECK_TIMEOUT)
        } else {
            emptyMap()
        }
        val infos = resolved.map { pluginInfo(it, enabled[it.file]) }
        recorder.serverReady(platform.describe(boot!!.provisioned), infos)
        val failed = infos.filter { it.enabled == false }
        if (failed.isNotEmpty()) {
            // 詳しい理由（どのエラー行か）は種類の PluginSupport が harness.log に書いている
            throw SetupException(
                "plugin check failed: ${failed.joinToString(", ") { it.name ?: it.file }} " +
                    "${if (failed.size == 1) "was" else "were"} not enabled; see ${ArtifactLayout.HARNESS_LOG} and " +
                    ArtifactLayout.sessionServerLog(sessionIndex),
            )
        }
        harness.info("plugins enabled: ${infos.joinToString(", ") { it.name ?: it.file }.ifEmpty { "none" }}")
    }

    /** セッションの開始からのサーバーログ（ANSI 除去済み、PlatformSession）。 */
    override fun readServerLog(): String {
        val file = boot?.logFile ?: return ""
        if (!file.isRegularFile()) return ""
        return Ansi.strip(String(Files.readAllBytes(file), Charsets.UTF_8))
    }

    /** result.plugins の 1 要素。 */
    private fun pluginInfo(plugin: ResolvedPlugin, enabled: Boolean?): PluginInfo =
        PluginInfo(
            file = plugin.file,
            sha256 = plugin.sha256,
            name = plugin.descriptorName,
            version = plugin.descriptorVersion,
            role = if (plugin.role == PluginSetBuilder.DEPENDENCY) PluginRole.DEPENDENCY else PluginRole.UNDER_TEST,
            source = plugin.source,
            classFileMajor = plugin.classFileMajor,
            enabled = enabled,
        )

    /** 起動前にサーバーのディレクトリへ置くファイル。中身には秘密が入りうるので、ログにはパスだけを残す。 */
    private fun serverFiles(): Path? {
        definition.files.forEach { (path, _) -> harness.info("server file $path") }
        return ServerFileSet.write(dirs.root.resolve("server-files"), definition.serverFiles, definition.files)
    }

    // --- 参加 --------------------------------------------------------------------

    /** プレイヤーの PlayerSession（無ければ作る）。 */
    suspend fun playerSession(profile: PlayerProfile): PlayerSession {
        sessions[profile.name]?.let { existing ->
            // 同じ名前で op の違う宣言は、どちらの権限で動かすか決まらない
            require(existing.profile == profile) { "${profile.name} was already declared as ${existing.profile}" }
            return existing
        }
        val portablemc = fukurou.portableMc()
        return sessions.computeIfAbsent(profile.name) { PlayerSession.create(this, profile, portablemc) }
    }

    /** プレイヤーを参加させる。失敗は run の失敗（client-join）として記録してから投げる。 */
    override suspend fun join(profile: PlayerProfile): Player {
        requireOwner("join")
        check(!closed) { "$resultId was stopped" }
        checkNotNull(boot) { "$resultId has not been started" }
        val player = playerSession(profile)
        if (player in joined) return player
        try {
            if (profile.op) grantOp(profile.name)
            JoinCoordinator.join(this, player)
        } catch (error: Throwable) {
            if (error is CancellationException || isShuttingDown()) throw error
            val message = StatusMapper.messageOf(error)
            harness.error("client-join failed: $message", error)
            recorder.runFailed(RunFailurePhase.CLIENT_JOIN, message)
            throw error
        }
        return player
    }

    /**
     * 参加の前に op にする。参加のイベントから op で、リセットの無い隔離でも効く。
     *
     * op の一覧はサーバーのディレクトリに残るので、leave / rejoin や起動し直しでは送り直さない（テストが呼んだ deop も残る）。
     * 新しいサーバー（FreshServer）では全員がもう一度 join を通る。
     */
    private suspend fun grantOp(name: String) {
        for (target in playable) {
            val calls = target.capability(PlayerCommands::class)?.op(name)
                ?: throw UnsupportedCapabilityException(target.type.id, "PlayerCommands")
            for (call in calls) {
                val response = target.send(call.command).text
                if (target.platform.responseCheck.isError(call, response)) throw CommandFailedError(call.command, response, target.resultId)
            }
        }
    }

    /** 宣言順に 1 人ずつ参加させる（同時に起動すると CPU を取り合い、読み込みが大幅に遅くなるため）。 */
    override suspend fun join(vararg profiles: PlayerProfile): List<Player> = profiles.map { join(it) }

    /** JoinCoordinator から: 参加を確認した。窓を付け替えて記録する。 */
    fun playerJoined(player: PlayerSession) {
        if (player !in joined) joined += player
        recorder.playerJoined(player.name)
    }

    /** 参加済みのプレイヤー。 */
    override fun player(name: String): Player =
        playersHere().firstOrNull { it.name == name }
            ?: throw IllegalArgumentException(
                "$name ${if (proxy == null) "has not joined" else "is not on"} $resultId; joined players: ${playersHere().joinToString(", ") { it.name }.ifEmpty { "none" }}",
            )

    // --- コマンド -------------------------------------------------------------------

    /** 種類のコマンド経路へ送る。ステップとして記録する。 */
    override suspend fun command(command: String, check: CommandCheck): CommandResponse {
        val stripped = command.removePrefix("/")
        return StepRunner.step(this, StepRunner.ON_SERVER, ACTION_COMMAND, stripped) { _, _ ->
            val response = send(stripped)
            // エラーの応答でも例外にならない経路なので、黙って失敗すると以後のステップが違うワールドで走る
            if (check == CommandCheck.FailOnError && platform.responseCheck.isError(CommandCall(stripped), response.text)) {
                throw CommandFailedError(stripped, response.text, resultId)
            }
            response
        }
    }

    /** 能力の計画したコマンドを 1 つずつ送り、1 コマンド 1 ステップで記録する。 */
    suspend fun executeCalls(calls: List<CommandCall>) {
        for (call in calls) {
            StepRunner.step(this, StepRunner.ON_SERVER, ACTION_COMMAND, call.command) { _, _ ->
                // v1 はプロキシが無いので、バックエンドへの振り分けはできない
                if (call.route is CommandRoute.PlayerBackend) throw UnsupportedCapabilityException(type.id, "CommandRoute.PlayerBackend")
                val response = send(call.command)
                if (platform.responseCheck.isError(call, response.text)) throw CommandFailedError(call.command, response.text, resultId)
            }
        }
    }

    /**
     * 記録せずにコマンドを送る（リセットや能力の実行から）。
     *
     * @throws ServerUnavailableException サーバーが応答しない。プロセスが終わっていれば「is not running」
     */
    suspend fun send(command: String): CommandResponse {
        requireNotProxy("commands")
        val current = channel ?: throw UnsupportedCapabilityException(type.id, "commands")
        return try {
            current.send(command)
        } catch (error: ServerUnavailableException) {
            // プロセスが終わっているなら、RCON の接続失敗ではなくサーバーの停止として伝える
            val exit = boot?.process?.exitCode ?: throw error
            throw ServerUnavailableException("$resultId is not running (exited with code $exit)")
        }
    }

    /** 1 ブロックを埋める。 */
    override suspend fun fill(from: BlockPos, to: BlockPos, block: String, world: Key) {
        executeCalls(worldCommands().fill(from, to, block, world))
    }

    /** 1 ブロックを置く。 */
    override suspend fun setBlock(at: BlockPos, block: String, world: Key) {
        executeCalls(worldCommands().setBlock(at, block, world))
    }

    /** 時刻を設定する。 */
    override suspend fun time(ticks: Long) {
        executeCalls(worldCommands().time(ticks))
    }

    /** 天気を晴れにする。 */
    override suspend fun weatherClear() {
        executeCalls(worldCommands().weatherClear())
    }

    /** WorldCommands の能力。 */
    private fun worldCommands(): WorldCommands {
        requireNotProxy("WorldCommands")
        return capability(WorldCommands::class) ?: throw UnsupportedCapabilityException(type.id, "WorldCommands")
    }

    /** ワールドもコマンドもエージェントも無いプロキシへの操作なら、後ろのサーバーを使うよう案内して投げる。 */
    private fun requireNotProxy(operation: String) {
        if (backends.isEmpty()) return
        throw UnsupportedCapabilityException(type.id, operation, hint = "use server.backend(\"${entry.shortLabel}\")")
    }

    /** プロキシがまとめて行う操作を、後ろのサーバーに直接呼んだら投げる。 */
    private fun requireOwner(operation: String) {
        check(proxy == null) { "$resultId is managed by its proxy; call $operation on ${proxy?.resultId}" }
    }

    /** 種類が提供する能力。 */
    override fun <C : Capability> capability(kind: KClass<C>): C? = capabilities.get(kind)

    // --- サーバー内エージェント（v3 設計 §2.1） ------------------------------------------------

    /** エージェントへの接続と、状態の取得・イベント・execute。 */
    private val agent: AgentAccess = AgentAccess(this)

    /** agent。プロキシにはエージェントが無いので、後ろのサーバーを使うよう案内して投げる。 */
    val agentAccess: AgentAccess
        get() {
            requireNotProxy("agent")
            return agent
        }

    override suspend fun block(at: BlockPos, world: AdventureKey): BlockSnapshot = agentAccess.block(at, world)

    override suspend fun entities(query: EntityQuery): List<EntitySnapshot> = agentAccess.entities(query)

    override suspend fun worldState(world: AdventureKey): WorldSnapshot = agentAccess.worldState(world)

    override suspend fun currentTick(): Long = agentAccess.currentTick()

    override suspend fun awaitTicks(ticks: Int): Unit = agentAccess.awaitTicks(ticks)

    override val events: ServerEvents get() = agentAccess.events

    override suspend fun execute(task: String, args: JsonElement?, timeout: Duration): JsonElement =
        agentAccess.execute(task, args, timeout)

    override suspend fun <R> run(timeout: Duration, block: ServerBlock<R>): R {
        // テスト対象のプラグインを先に探す。checkPlugins を通っているので、どれも有効
        val names = plugins.orEmpty().sortedBy { it.role != PluginSetBuilder.UNDER_TEST }.mapNotNull { it.descriptorName }
        return agentAccess.run(names, timeout, block)
    }

    // --- HTTP ------------------------------------------------------------------------

    override fun http(port: String, recordBodies: Boolean): HttpTarget {
        val number = requireNotNull(definition.ports[port]) {
            "port '$port' is not declared on $resultId; declared ports: ${definition.ports.keys.joinToString(", ").ifEmpty { "none" }}"
        }
        return HttpAccess(this, port, number, recordBodies, ::checkServerAlive)
    }

    // --- ログ ------------------------------------------------------------------------

    /** サーバーログの現在の末尾。 */
    override fun mark(): LogMark = log.mark()

    /** サーバーログに pattern が出るまで待つ（wait_for_log ステップ）。 */
    override suspend fun awaitLog(pattern: Regex, timeout: Duration, after: LogMark?): LogMatch =
        StepRunner.step(this, StepRunner.ON_SERVER, "wait_for_log", pattern.pattern) { _, _ -> log.await(pattern, timeout, after) }

    /** サーバーログに pattern の行があれば LogAssertionError（assert_no_log ステップ）。 */
    override fun assertNoLog(pattern: Regex, after: LogMark?) {
        StepRunner.instant(this, StepRunner.ON_SERVER, "assert_no_log", pattern.pattern) { log.assertAbsent(pattern, after) }
    }

    // --- 生存 --------------------------------------------------------------------

    /** サーバー（ネットワークなら全サーバー）と参加中の全クライアントが生きているか（すべての待ちが呼ぶ）。 */
    fun checkLiveness() {
        owner.checkServersAlive()
        checkClientsAlive()
    }

    /** 自分と後ろのサーバーのプロセスが生きているか。 */
    fun checkServersAlive() {
        checkServerAlive()
        backends.forEach { it.checkServerAlive() }
    }

    /** サーバーのプロセスが生きているか。 */
    fun checkServerAlive() {
        val exit = boot?.process?.exitCode ?: return
        throw ServerUnavailableException("$resultId is not running (exited with code $exit)")
    }

    /** サーバーのプロセスが生きているか（例外にしない版）。 */
    val isServerAlive: Boolean get() = boot?.process?.isAlive == true && backends.all { it.isServerAlive }

    /** 参加中のクライアントの生存。 */
    override fun checkClientsAlive() {
        owner.joined.forEach { it.checkAlive() }
    }

    /** 参加中のクライアントのうち死んでいるもの。 */
    override fun deadClient(): ClientDiedException? =
        owner.joined.firstNotNullOfOrNull { player -> runCatching { player.checkAlive() }.exceptionOrNull() as? ClientDiedException }

    /** ステップがサーバーの死亡を見た。 */
    override fun serverDied(error: ServerUnavailableException) {
        if (serverError == null) serverError = error
    }

    /** harness.log への情報。 */
    override fun log(message: String): Unit = harness.info(message)

    /** harness.log への警告。 */
    override fun warn(message: String): Unit = harness.warn(message)

    // --- テストの進行（JUnit 拡張と test { } が共有する） ----------------------------------

    /**
     * テストの前の準備: 必要なら fresh-server に作り直し、汚れた・死んだクライアントを起動し直す。
     *
     * 失敗は run の失敗として記録し、未実行のテストを skipped にしてから投げる。
     *
     * @param fresh このテストが新しいサーバーを要求するか（@FreshServer / Isolation.FreshServer）
     * @throws ServerUnavailableException サーバーが既に死んでいる（deadReason）
     */
    suspend fun prepareTest(fresh: Boolean) {
        deadReason?.let { throw ServerUnavailableException(it) }
        checkNotInterrupted()
        // 起動直後のセッション（まだテストを走らせていない）はそのままで新品なので作り直さない
        if (fresh && sessionRanTest) {
            try {
                restartFresh()
            } catch (error: Throwable) {
                if (error is CancellationException || isShuttingDown()) throw error
                // 再参加の失敗は join が run の失敗（client-join）として記録済みだが、deadReason は付けていない。
                // 付けないと以後のテストが参加者の欠けたセッションで走ってしまうので、ここで打ち切る
                val reason = deadReason ?: "fresh-server restart failed: ${StatusMapper.messageOf(error)}"
                abort(reason)
                throw error
            }
        }
        for (player in joined.toList()) {
            checkNotInterrupted()
            val reason = dirty[player.name] ?: player.deathReason() ?: try {
                player.returnToEntry()
            } catch (error: ServerUnavailableException) {
                if (isShuttingDown()) throw error
                recordRunFailure(RunFailure(RunFailurePhase.SERVER, "$DIED_BETWEEN_TESTS: ${error.message}"))
                abort(DIED_BETWEEN_TESTS)
                throw error
            }
            if (reason != null) relaunchOrAbort(player, reason) { player.relaunch() }
        }
    }

    /** クライアントを起動し直す。失敗は run の失敗として記録し、以後のテストを走らせない。 */
    private suspend fun relaunchOrAbort(player: PlayerSession, reason: String, relaunch: suspend () -> Unit) {
        harness.info("${player.name}: relaunching the client ($reason)")
        try {
            relaunch()
        } catch (error: Throwable) {
            if (error is CancellationException || isShuttingDown()) throw error
            val reasonText = "client relaunch failed: ${player.name}"
            val message = "$reasonText: ${StatusMapper.messageOf(error)}"
            recordRunFailure(RunFailure(RunFailurePhase.CLIENT_JOIN, message), error)
            abort(reasonText)
            throw FukurouException(message, error)
        }
    }

    /**
     * run の失敗を記録する。後ろのサーバーのプロセスが終わっていれば、そのサーバーの result.json にも残す
     * （残さないと、落ちたサーバーの run だけを見たときに passed に見える）。セッションを閉じる前に呼ぶ。
     */
    private fun recordRunFailure(failure: RunFailure, error: Throwable? = null) {
        harness.error(failure.message, error)
        recorder.runFailed(failure.phase, failure.message)
        for (backend in backends) {
            if (backend.boot?.process?.exitCode != null) backend.recorder.runFailed(RunFailurePhase.SERVER, failure.message)
        }
    }

    /**
     * 以後のテストを走らせないようにする: deadReason を付け、未実行のテストを skipped にし、
     * 残っているプロセス（クライアント・Xvfb・サーバー）を止める。止めないとメモリ予算からも見えないまま動き続ける。
     *
     * run の失敗は呼び出し元が先に記録しておく（最初の失敗だけが残るため）。
     */
    suspend fun abort(reason: String): Unit = withContext(NonCancellable) {
        if (deadReason == null) deadReason = reason
        recorder.skipPending(reason)
        runCatching { stopSession(reason) }.onFailure { harness.error("could not stop the session after: $reason", it) }
    }

    /** 中断（JVM の終了）の後なら、何も記録せずに投げる。 */
    private fun checkNotInterrupted() {
        if (isShuttingDown()) throw FukurouException("$resultId was interrupted (the JVM is shutting down)")
    }

    /** 中断したか、JVM のシャットダウンが始まったか（フックが interrupt を呼ぶ前の短い間も含める）。 */
    fun isShuttingDown(): Boolean = isInterrupted || ProcessRegistry.isShuttingDown

    /**
     * 今のセッションを閉じ、まっさらなサーバーで次のセッションを始めて全員を再参加させる。
     *
     * 止めた後（メモリ予算による退避の後）に呼んでもよい。
     */
    suspend fun restartFresh() {
        val rejoin = joined.map { it.profile }
        stopSession(null)
        start(SessionKind.FRESH_SERVER)
        rejoin.forEach { join(it) }
    }

    /**
     * テストを始める: TestRun を作って登録し、testStarted を送り、ログの開始位置を付ける。
     *
     * @param testId 計画済みのテストの id（RunRecorder.runPlanned / plan で登録してあること）
     * @param timeout テストの期限
     * @param owner 同時に走ってよいテストの持ち主（ActiveTests.begin）
     */
    fun beginTest(testId: String, timeout: Duration, owner: Any? = null): TestRun {
        // 中断の後に始めたテストは記録しない（not run のまま残す）
        checkNotInterrupted()
        val run = TestRun(this, testId, sessionIndex, timeout)
        ActiveTests.begin(run, owner ?: run)
        sessionRanTest = true
        harness.info("test $testId starting (session $sessionIndex)")
        recorder.testStarted(testId, sessionIndex, joined.map { it.profile })
        markLogs()
        return run
    }

    /**
     * 隔離の設定に従ってテストの前のリセットを行う。Reset 以外では何もしない。
     *
     * 前のテストが始めた移動（待たずに終わったもの）やキックで、リセットの途中にプレイヤーが居なくなることがある。
     * このテストの失敗にしないよう、起動し直してからもう一度だけリセットする。
     *
     * @throws FukurouException リセットのコマンドが失敗した（テストは error / reset）
     * @throws ServerUnavailableException サーバーが応答しない
     */
    suspend fun resetBeforeTest(run: TestRun) {
        val reset = definition.isolation as? Isolation.Reset ?: return
        val info = try {
            val first = Resetter.reset(this, reset)
            // prepareTest が理由のあるプレイヤーを起動し直しているので、ここで dirty なのはリセットで見つからなかった人だけ
            val gone = joined.filter { it.name in dirty || !it.isAtEntry() }
            gone.forEach { relaunchOrAbort(it, dirty[it.name] ?: MOVED_DURING_RESET) { relaunchDuringTest(it) } }
            if (gone.isEmpty()) first else Resetter.reset(this, reset)
        } catch (error: ServerUnavailableException) {
            recorder.resetFinished(run.testId, ResetInfo(error = error.message))
            serverDied(error)
            throw error
        }
        recorder.resetFinished(run.testId, info)
        info.error?.let { error ->
            run.resetError = error
            throw FukurouException("reset failed: $error")
        }
    }

    /**
     * テストを閉じる: 失敗なら全員の画面を撮り、ログ範囲を記録して testFinished を送る。
     * サーバーが死んでいれば run の失敗（server）にし、未実行のテストを skipped にする。
     *
     * @param error テストが投げた例外（成功なら null）
     * @return 記録した結末
     */
    suspend fun finishTest(run: TestRun, error: Throwable?): TestOutcome = withContext(NonCancellable) {
        if (isShuttingDown()) {
            // 中断の後にテストが見た失敗は、プロセスを止めた結果。撮影もサーバーの死亡の記録もせず、interrupted にする
            // （interrupt が既に skipped にしていれば、testSkipped は警告だけで何もしない）
            ActiveTests.finish(run)
            recorder.testSkipped(run.testId, SKIP_INTERRUPTED)
            return@withContext TestOutcome(TestStatus.SKIPPED, skipReason = SKIP_INTERRUPTED)
        }
        // 押したままのキーとボタンを離し、イベントの記録器を閉じる（v3）
        sessions.values.forEach { it.releaseHeldInput() }
        playable.forEach { it.agent.closeRecorders() }
        try {
            val died = deadClient()
            val outcome = if (error is CancellationException && error !is TimeoutCancellationException) {
                // 取り消された（中断された）テストは走り切れなかったので、契約どおり skipped にする
                TestOutcome(TestStatus.SKIPPED, skipReason = SKIP_INTERRUPTED)
            } else {
                StatusMapper.outcome(
                    error = error,
                    failingStep = run.stepOf(error),
                    leasePhase = run.phase,
                    clientDead = died != null,
                    resetError = run.resetError,
                )
            }
            if (outcome.status == TestStatus.FAILED || outcome.status == TestStatus.ERROR) {
                harness.error("test ${run.testId} ${outcome.status.name.lowercase()}: ${outcome.message}")
                FailureCapture.capture(this@ServerInstance, run, outcome.provisionalStepId ?: run.firstFailedStep?.provisionalId)
                // 置き去りにしたレーンが操作しているかもしれないプレイヤーを先に（理由を優先して残す）
                run.stranded.forEach { dirty.putIfAbsent(it, DIRTY_STRANDED_REASON) }
                run.touched.forEach { dirty.putIfAbsent(it, DIRTY_INPUT_REASON) }
            } else {
                harness.info("test ${run.testId} ${outcome.status.name.lowercase()}")
            }
            recorder.testFinished(run.testId, outcome, logRanges())
            outcome
        } finally {
            ActiveTests.finish(run)
            // サーバーの死亡は以後のテストを止める
            val reason = StatusMapper.serverDiedReason(run.testId)
            val died = serverError?.let { RunFailure(RunFailurePhase.SERVER, "$reason: ${it.message}") }
                ?: StatusMapper.runFailure(error, run.testId)
                ?: if (boot != null && !isServerAlive) RunFailure(RunFailurePhase.SERVER, "$reason: server exited during the test") else null
            if (died != null && deadReason == null && !isShuttingDown()) {
                recordRunFailure(died)
                // 残ったクライアントと Xvfb（死んでいなければサーバーも）を止め、メモリ予算に戻す
                abort(reason)
            }
        }
    }

    /** 実行中のテストが無いときに、JUnit 以外から計画に無いテストを足す。 */
    private fun planStandalone(id: String, name: String, tags: Set<String>) {
        val source = "standalone:$resultId#$id"
        recorder.plan(
            PlannedTest(
                className = "standalone",
                method = id,
                id = id,
                name = name,
                tags = tags.sorted(),
                order = nextOrder++,
                source = source,
                sha256 = Sha256.of(source),
                isolation = if (definition.isolation == Isolation.FreshServer) IsolationMode.FRESH_SERVER else IsolationMode.RESET,
                timeoutSeconds = definition.testTimeout.inWholeMilliseconds / MILLIS_PER_SECOND,
                players = joined.map { it.profile },
            ),
        )
    }

    /** JUnit を使わないときの記録スコープ。mark → relaunch → reset → block → finish → result.json 書き換え。 */
    override suspend fun <T> test(id: String, name: String, tags: Set<String>, block: suspend GameServer.() -> T): T {
        requireOwner("test")
        ResultIds.checkTestId(id)
        check(!closed) { "$resultId was stopped" }
        planStandalone(id, name, tags)
        deadReason?.let { reason ->
            // 死んだサーバーではテストを走らせない（理由付きの skipped にする）
            recorder.testSkipped(id, reason)
            throw ServerUnavailableException(reason)
        }
        prepareTest(fresh = definition.isolation == Isolation.FreshServer)
        val run = beginTest(id, definition.testTimeout)
        var failure: Throwable? = null
        try {
            resetBeforeTest(run)
            return withContext(StepScope(run, StepPhase.TEST)) { block() }
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            finishTest(run, failure)
        }
    }

    /** ステップを phase=fixture / fixture=name で記録する。 */
    override suspend fun <T> fixture(name: String, block: suspend GameServer.() -> T): T {
        ResultIds.checkTestId(name)
        val scope = StepScope.current() ?: StepScope(ActiveTests.on(testHost))
        return withContext(scope.copy(phase = StepPhase.FIXTURE, fixture = name)) { block() }
    }

    /** サーバーログと参加中のクライアントログにテストの開始位置を付ける。 */
    private fun markLogs() {
        val windows = mutableListOf<Pair<String, LogWindow>>()
        // 後ろのサーバーのログはこの run ディレクトリの外なので、範囲には載せず開始位置だけを付ける
        backends.forEach { it.markLogs() }
        closedRanges.clear()
        serverWindow?.let { windows += ArtifactLayout.sessionServerLog(sessionIndex) to it }
        joined.forEach { windows += it.clientLogPath to it.logWindow }
        windows.forEach { it.second.mark() }
        marked = windows
    }

    /** リセットの出力を照合の対象から外す（logRanges には残る）。 */
    fun skipMarked() {
        marked.forEach { it.second.skip() }
        backends.forEach { it.skipMarked() }
    }

    /**
     * テストの途中で player のクライアントを起動し直す。latest.log は作り直されるので、前のログの範囲をここで確定し、
     * 新しいログは先頭からこのテストのものとする。
     */
    suspend fun relaunchDuringTest(player: PlayerSession) {
        val before = marked.filter { it.first == player.clientLogPath }
        before.forEach { (path, window) -> window.lineRange()?.let { closedRanges[path] = it } }
        marked = marked - before.toSet()
        player.relaunch()
        marked = marked + (player.clientLogPath to player.logWindow)
    }

    /** mark 以降に書かれた行の範囲。1 行も無いログは載せない。 */
    private fun logRanges(): Map<String, LogRange> =
        closedRanges + marked.mapNotNull { (path, window) -> window.lineRange()?.let { path to it } }

    // --- 停止 --------------------------------------------------------------------

    /**
     * 今のセッションを閉じる: クライアント → Xvfb → サーバー → 後ろのサーバーの順に止め、ログを回収して sessionFinished を送る。
     *
     * 最後まで進めてから最初の失敗を投げる。
     */
    suspend fun stopSession(failure: String?) : Unit = withContext(NonCancellable) {
        if (!takeOpenSession()) return@withContext
        val current = boot
        boot = null
        val errors = mutableListOf<Throwable>()
        // エージェントの接続はサーバーより先に閉じる（停止で切れた接続を死亡と取り違えない）
        runCatching { agent.disconnect() }.onFailure { harness.error("could not close the agent connection", it) }
        // 参加を確認できなかったクライアントや、起動の途中で失敗したもの（ディスプレイだけ残った）も止める
        for (player in sessions.values) {
            runCatching { player.shutdown() }.onFailure { errors += it; harness.error("could not stop ${player.name}", it) }
        }
        if (current != null) {
            runCatching { current.stop(platform) }.onFailure { errors += it; harness.error("could not stop the server", it) }
        }
        for (backend in backends) {
            runCatching { backend.stopSession(failure ?: deadReason) }.onFailure { errors += it }
        }
        val logs = runCatching { collectLogs() }.getOrElse {
            errors += it
            harness.error("could not collect logs", it)
            emptyList()
        }
        recorder.sessionFinished(sessionIndex, logs, failure ?: deadReason)
        errors.firstOrNull()?.let { throw it }
    }

    /** 開いているセッションを閉じる側に 1 回だけ回す（stopSession と中断の後片付けが同時に呼ばれても二重にしない）。 */
    @Synchronized
    private fun takeOpenSession(): Boolean {
        if (!sessionOpen) return false
        sessionOpen = false
        return true
    }

    /** サーバーのコンソールの記録（既に artifact の中にある）と、起動したクライアントのログ・クラッシュレポート。 */
    private fun collectLogs(): List<LogInfo> {
        val infos = mutableListOf<LogInfo>()
        if (serverLogFile.isRegularFile()) {
            infos += LogInfo(
                LogKind.SERVER,
                ArtifactLayout.sessionServerLog(sessionIndex),
            )
        }
        infos += collectedLogs
        for (player in sessions.values.filter { it.launches > 0 }) {
            layout.collectClientLog(sessionIndex, player.name, player.launches, player.client.latestLog)?.let { infos += it }
            infos += layout.collectCrashReports(player.name, player.client.crashReportsDir)
        }
        return infos
    }

    /** クライアントの再起動の前に、その起動のログを回収しておく。 */
    fun collectClientLog(player: PlayerSession) {
        layout.collectClientLog(sessionIndex, player.name, player.launches, player.client.latestLog)?.let { collectedLogs += it }
    }

    /** 止めて result.json を確定する。冪等。 */
    override suspend fun stop() {
        requireOwner("stop")
        if (closed) return
        closed = true
        try {
            stopSession(null)
        } catch (error: Throwable) {
            // 後片付けの失敗は元の失敗を隠さないよう teardown として残す
            recorder.runFailed(RunFailurePhase.TEARDOWN, "could not stop the session: ${StatusMapper.messageOf(error)}")
        } finally {
            backends.forEach { it.finishRun() }
            finishRun()
            fukurou.unregister(this)
            if (!fukurou.config.keepWork) (backends + this).forEach { runCatching { it.dirs.delete() } }
        }
    }

    /** result.json と harness.log を確定する。 */
    private fun finishRun() {
        closed = true
        recorder.runFinished()
        harness.info("${recorder.status.name.lowercase()}: wrote ${layout.resultFile}")
        harness.close()
        harnessScope.cancel()
    }

    /** runBlocking(Dispatchers.IO) { stop() } と同じ。 */
    override fun close() {
        runBlocking(Dispatchers.IO) { stop() }
    }

    /**
     * JVM の終了（Gradle の取り消し・SIGTERM）の前半。プロセスを止める前に呼ぶ（§5.8）。
     * 実行中のテストを skipped: interrupted にし、run の失敗 interrupted を記録する。
     *
     * プロセスが死ぬより前に記録するので、JUnit のスレッドがその死亡を見ても「サーバーが死んだ」にはならない。
     */
    fun interrupt() {
        if (closed) return
        closed = true
        isInterrupted = true
        backends.forEach { it.interrupt() }
        val running = ActiveTests.on(this)
        if (running != null) {
            // 走り切れなかったテストは契約どおり skipped にし、途中の記録は残さない
            recorder.testSkipped(running.testId, SKIP_INTERRUPTED)
            ActiveTests.finish(running)
        }
        recorder.runFailed(RunFailurePhase.INTERRUPTED, "interrupted during ${running?.testId ?: "session $sessionIndex"}")
    }

    /**
     * JVM の終了の後半。ProcessRegistry がプロセスを止めた後に呼ぶ。
     * ログを回収してセッションを閉じ、result.json を確定する。
     */
    fun finishInterrupt() {
        if (!isInterrupted) return
        backends.forEach { it.finishInterrupt() }
        if (takeOpenSession()) {
            val logs = runCatching { collectLogs() }.getOrElse {
                harness.error("could not collect logs", it)
                emptyList()
            }
            recorder.sessionFinished(sessionIndex, logs, SKIP_INTERRUPTED)
        }
        finishRun()
    }

    /** 表示用。 */
    override fun toString(): String = "ServerInstance($resultId)"

    /** 生成と定数。 */
    companion object {
        /** EULA に同意していないときのメッセージ（Kotlin 版の渡し方に合わせる）。 */
        const val EULA_MESSAGE: String =
            "fukurou downloads and runs the Minecraft server and clients, which requires accepting the " +
                "Minecraft EULA (https://aka.ms/MinecraftEULA). Pass -Pfukurou.acceptEula=true (or set FUKUROU_ACCEPT_EULA=true) to accept it."

        /** プラグインの有効化を待つ時間。起動完了の時点で有効化は終わっているはず。 */
        val PLUGIN_CHECK_TIMEOUT: Duration = 15.seconds

        /** テストとテストの間にサーバーが終わったときの、以後のテストの skipReason。 */
        const val DIED_BETWEEN_TESTS: String = "server died between tests"

        /** リセットの間に入口から移動したプレイヤーを起動し直す理由。 */
        const val MOVED_DURING_RESET: String = "the player left the first server during the reset"

        /** dirty の理由: passed で終わらなかったテストで入力を受けた。 */
        const val DIRTY_INPUT_REASON: String = "the previous test left keys pressed or a screen open"

        /** dirty の理由: 置き去りにしたレーンがまだ操作していた。 */
        const val DIRTY_STRANDED_REASON: String = "a lane of the previous test was still driving the client after its timeout"

        /** 中断されたテストの skipReason。 */
        const val SKIP_INTERRUPTED: String = "interrupted"

        /** コマンドのステップの action。 */
        private const val ACTION_COMMAND = "command"

        /** max-players の下限（Paper の既定と同じ）。 */
        private const val MIN_MAX_PLAYERS = 20

        /** 起動に startTimeout を使い切ったときでも、エージェントへの接続に残す最低の待ち時間。 */
        private val MIN_AGENT_CONNECT: Duration = 10.seconds

        /** ミリ秒 → 秒。 */
        private const val MILLIS_PER_SECOND = 1000.0

        /** forwarding secret のバイト数。 */
        private const val SECRET_BYTES = 16

        /** プロキシと後ろのサーバーが共有する、起動ごとの秘密（16 進）。 */
        private fun newSecret(): String = HexFormat.of().formatHex(ByteArray(SECRET_BYTES).also(SecureRandom()::nextBytes))

        /** JVM 内で使った run id（-2, -3 … を付けて重ならないようにする）。 */
        private val takenIds = mutableSetOf<String>()

        /**
         * run ディレクトリを用意し、記録係を作って計画を書く（ダウンロードより前）。起動はしない。
         *
         * @param suite result.suite（JUnit 拡張の情報）。null なら定義から作る
         * @param planned 計画したテスト
         */
        fun open(fukurou: Fukurou, definition: ServerDefinition, suite: SuiteInfo?, planned: List<PlannedTest>): ServerInstance {
            val server = create(fukurou, definition, suite, planned, proxy = null, shortLabel = definition.label)
            server.backends = definition.backends.map { (short, backend) ->
                create(fukurou, backend, suite = null, planned = emptyList(), proxy = server, shortLabel = short)
            }
            // 後ろのサーバーの停止と中断はプロキシが伝えるので、所有者には登録しない
            fukurou.register(server)
            return server
        }

        /** 1 台ぶんの run ディレクトリと記録係を用意する。 */
        private fun create(
            fukurou: Fukurou,
            definition: ServerDefinition,
            suite: SuiteInfo?,
            planned: List<PlannedTest>,
            proxy: ServerInstance?,
            shortLabel: String,
        ): ServerInstance {
            val candidate = ResultIds.runId(definition.type.id, definition.type.minecraftVersion.id, definition.label)
            val runId = synchronized(takenIds) {
                ResultIds.uniqueRunId(candidate, takenIds).also { takenIds += it }
            }
            val layout = ArtifactLayout(fukurou.config.outDir, runId)
            layout.prepare()
            // run id は実行ごとに同じなので、前の JVM（keepWork や強制終了）が残したクラッシュレポートやログを
            // この run のものとして回収しないよう、作業ディレクトリも最初に空にする
            SessionDirs(fukurou.config.workDir, runId).delete()
            val harness = HarnessLog(layout.harnessLogFile)
            if (runId != candidate) harness.warn("result id $candidate is already used in this JVM; writing $runId")
            val recorder = RunRecorder(
                runId = runId,
                label = definition.label,
                minecraft = MinecraftInfo(version = definition.type.minecraftVersion.id, server = definition.type.id),
                fukurou = RunRecorder.loadFukurouInfo(),
                suite = suite ?: suiteInfo(definition, source = null, sha256 = null),
                selection = SelectionInfo(fukurou.config.selectionTests, fukurou.config.selectionTags),
                writer = ResultWriter(layout.resultFile),
                warn = harness::warn,
            )
            // ジョブが途中で消えても「計画はできたが走らなかった」と分かるよう、ここで最初の result.json を書く
            recorder.runPlanned(planned)
            return ServerInstance(fukurou, definition, runId, layout, harness, recorder, proxy, shortLabel)
        }

        /**
         * result.suite（§6.3）。Isolation.None は契約の enum に無いので reset・settle 0・arena false で表す。
         */
        fun suiteInfo(definition: ServerDefinition, source: String?, sha256: String?): SuiteInfo =
            when (val isolation = definition.isolation) {
                is Isolation.Reset -> SuiteInfo(
                    source = source,
                    sha256 = sha256,
                    isolation = IsolationMode.RESET,
                    settle = isolation.settle.inWholeMilliseconds / MILLIS_PER_SECOND,
                    gamemode = isolation.gamemode.id,
                    arena = isolation.arena?.let { ArenaInfo.Area(it.size, it.height) } ?: ArenaInfo.Disabled,
                )
                Isolation.FreshServer -> SuiteInfo(source = source, sha256 = sha256, isolation = IsolationMode.FRESH_SERVER, arena = ArenaInfo.Disabled)
                Isolation.None -> SuiteInfo(source = source, sha256 = sha256, isolation = IsolationMode.RESET, settle = 0.0, arena = ArenaInfo.Disabled)
            }
    }
}
