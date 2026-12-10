package party.morino.fukurou.engine.velocity

import party.morino.fukurou.engine.paper.PaperApi
import party.morino.fukurou.engine.paper.PaperBuildPicker
import party.morino.fukurou.engine.paper.PaperDirectory
import party.morino.fukurou.engine.plugin.JavaRequirement
import party.morino.fukurou.error.SetupException
import party.morino.fukurou.server.velocity.Velocity
import party.morino.fukurou.spi.Capabilities
import party.morino.fukurou.spi.CommandChannel
import party.morino.fukurou.spi.PlatformServices
import party.morino.fukurou.spi.PlatformSession
import party.morino.fukurou.spi.ResponseCheck
import party.morino.fukurou.spi.ServerPlatform
import party.morino.fukurou.spi.model.PlatformInfo
import party.morino.fukurou.spi.model.ProvisionRequest
import party.morino.fukurou.spi.model.Provisioned
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Locale
import kotlin.io.path.writeText

/**
 * Velocity の ServerPlatform。RCON が無いので、コマンド経路も能力も持たない（操作はバックエンドへ送る）。
 *
 * @property type Velocity の種類の値
 * @property services エンジンのサービス
 * @property api Velocity のダウンロード API（テストで差し替えられるようにする）
 */
internal class VelocityPlatform(
    override val type: Velocity,
    private val services: PlatformServices,
    private val api: PaperApi = PaperApi(projectUrl = PaperApi.VELOCITY_PROJECT_URL),
) : ServerPlatform {
    /** 最初に決めたビルド。セッションを作り直しても同じ jar を使う。 */
    @Volatile
    private var resolved: VelocityBuilds.Selected? = null

    /** プロキシの java の major 番号（result.java.server）。 */
    @Volatile
    private var javaMajor: Int? = null

    override suspend fun requiredJava(): Int? = api.minimumJava(selected().version)

    override suspend fun provision(request: ProvisionRequest): Provisioned {
        val forwarding = request.forwarding ?: throw SetupException("Velocity needs a forwarding secret")
        val (version, build) = selected()
        val download = build.serverDownload()
        val destination = services.cacheDir.resolve("velocity").resolve(version).resolve(build.id.toString()).resolve(download.name)
        val jar = services.download(download.url, destination, download.checksums.sha256)
        if (javaMajor == null) javaMajor = JavaRequirement.actualMajor(request.serverJava)
        val port = services.freePort()
        val directory = request.serverDir
        Files.createDirectories(directory)
        request.serverFiles?.let { PaperDirectory.copyServerFiles(it, directory) }
        directory.resolve(VelocityConfig.SECRET_FILE).writeText(forwarding.secret)
        directory.resolve("velocity.toml").writeText(VelocityConfig.render(LOOPBACK, port, request.maxPlayers, request.backends))
        // 使用統計を送らない
        val metrics = directory.resolve("plugins").resolve("bStats")
        Files.createDirectories(metrics)
        metrics.resolve("config.txt").writeText("enabled=false\n")
        return Provisioned(
            command = listOf(request.serverJava.toString(), "-Xmx${request.serverHeap}", "-jar", jar.toAbsolutePath().toString()),
            workingDir = directory,
            environment = emptyMap(),
            joinAddress = InetSocketAddress(LOOPBACK, port),
            channelEndpoint = null,
            bundlerLock = null,
        )
    }

    override val readyPattern: Regex = Regex("Done \\(")

    override suspend fun confirmReady(channel: CommandChannel?): Boolean = true

    override val portConflictPattern: Regex = Regex("Can't bind to")

    /** プロキシへの接続。バックエンドに参加できたかは、バックエンドのログで見る。 */
    override fun joinedPattern(player: String): Regex = Regex("\\[connected player] ${Regex.escape(player)} \\(.* has connected")

    override fun leftPattern(player: String): Regex = Regex("\\[connected player] ${Regex.escape(player)} \\(.* has disconnected")

    override fun openChannel(provisioned: Provisioned): CommandChannel? = null

    override val responseCheck: ResponseCheck = ResponseCheck { _, _ -> false }

    override fun bind(session: PlatformSession): Capabilities = Capabilities.EMPTY

    /** コマンド経路が無いので頼めない。エンジンが TERM を送ると、Velocity はシャットダウンフックで閉じる。 */
    override suspend fun requestStop(channel: CommandChannel?) {}

    override fun describe(provisioned: Provisioned): PlatformInfo {
        val build = resolved?.build
        return PlatformInfo(
            serverKind = type.id,
            version = type.minecraftVersion.id,
            build = build?.id,
            channel = build?.channel?.lowercase(Locale.ROOT),
            javaMajor = javaMajor,
        )
    }

    /** 使うビルド（最初の呼び出しで決める）。 */
    private suspend fun selected(): VelocityBuilds.Selected =
        resolved ?: VelocityBuilds(api).resolve(type).also {
            resolved = it
            services.log("Velocity ${it.version} build ${it.build.id} (${it.build.channel})")
            if (!PaperBuildPicker.channelAccepted(it.build.channel, type.channel)) {
                services.warn("Velocity ${it.version} build ${it.build.id} is ${it.build.channel}; using it because the build was pinned")
            }
        }

    private companion object {
        /** プロキシの待ち受けアドレス。 */
        const val LOOPBACK = "127.0.0.1"
    }
}
