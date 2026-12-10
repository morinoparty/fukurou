package party.morino.fukurou.server.velocity

import party.morino.fukurou.FukurouConfig
import party.morino.fukurou.engine.velocity.VelocityPlatform
import party.morino.fukurou.server.paper.Paper
import party.morino.fukurou.server.paper.PaperChannel
import party.morino.fukurou.spi.FukurouSpi
import party.morino.fukurou.spi.PlatformServices
import party.morino.fukurou.spi.ServerPlatform
import party.morino.fukurou.version.MinecraftVersion

/**
 * Velocity プロキシと、その後ろの Paper。後ろのサーバーは ServerSpec.backend(label) で宣言し、最初のものに参加する。
 *
 * @property backend 後ろのサーバーの種類（全バックエンドに共通）
 * @property version Velocity の版（"4.3.1"）。null なら channel に合うビルドがある最新の版
 * @property build 固定するビルド。version も要る
 * @property channel 受け入れる最も不安定なチャンネル
 */
public data class Velocity(
    override val backend: Paper,
    val version: String? = null,
    val build: Int? = null,
    val channel: PaperChannel = PaperChannel.Stable,
) : ProxyType {
    init {
        require(build == null || version != null) { "a Velocity build number needs a version" }
    }

    override val id: String get() = "velocity"

    /** クライアントの版（バックエンドと同じ）。 */
    override val minecraftVersion: MinecraftVersion get() = backend.minecraftVersion

    @FukurouSpi
    override fun createPlatform(services: PlatformServices): ServerPlatform = VelocityPlatform(this, services)

    public companion object {
        /**
         * Paper.fromProperties の Paper を後ろに置く。Velocity の版は fukurou.velocityVersion、チャンネルは Paper と同じ。
         *
         * @param defaultVersion fukurou.minecraftVersion が無いときの Minecraft の版
         */
        public fun fromProperties(config: FukurouConfig, defaultVersion: String? = null): Velocity {
            val backend = Paper.fromProperties(config, defaultVersion)
            val version = config.properties["fukurou.velocityVersion"]?.trim()?.takeIf { it.isNotEmpty() }
            return Velocity(backend, version, channel = backend.channel)
        }
    }
}
