package party.morino.fukurou.engine.velocity

import party.morino.fukurou.engine.net.Http
import party.morino.fukurou.engine.paper.PaperApi
import party.morino.fukurou.engine.paper.PaperBuild
import party.morino.fukurou.error.SetupException
import party.morino.fukurou.server.velocity.Velocity
import java.util.Locale

/**
 * 使う Velocity の版とビルドを決める。
 *
 * @property api Velocity のプロジェクトを指すダウンロード API
 */
internal class VelocityBuilds(private val api: PaperApi) {
    /**
     * 決めたビルド。
     *
     * @property version Velocity の版
     * @property build ビルド
     */
    data class Selected(val version: String, val build: PaperBuild)

    /** 版が決まっていればその版から、無ければ新しい版から順に、チャンネルに合う最も新しいビルドを選ぶ。 */
    suspend fun resolve(type: Velocity): Selected {
        val channel = type.channel.name.lowercase(Locale.ROOT)
        val version = type.version
        if (version == null) {
            for (candidate in api.versionIds()) {
                api.newestAccepted(candidate, type.channel)?.let { return Selected(candidate, it) }
            }
            throw SetupException("Velocity has no build in channel $channel or a more stable one")
        }
        try {
            type.build?.let { return Selected(version, api.build(version, it)) }
            return Selected(
                version,
                api.newestAccepted(version, type.channel)
                    ?: throw SetupException("Velocity $version has no build in channel $channel or a more stable one; pass a build number to use it anyway"),
            )
        } catch (error: Http.NotFound) {
            throw SetupException("Velocity has no ${type.build?.let { "build $it for " }.orEmpty()}version $version", error)
        }
    }
}
