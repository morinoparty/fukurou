package party.morino.fukurou.engine.paper

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import party.morino.fukurou.engine.net.Http
import party.morino.fukurou.error.SetupException
import party.morino.fukurou.server.paper.PaperChannel
import party.morino.fukurou.version.MinecraftVersion

/**
 * PaperMC のダウンロード API（fill v3）。Velocity も同じ形なので、projectUrl を変えて使う。
 *
 * @property http Paper が求める User-Agent を付ける HTTP
 * @property projectUrl プロジェクトの URL（テストで差し替えられるようにする）
 */
internal class PaperApi(
    private val http: Http = Http(),
    private val projectUrl: String = PROJECT_URL,
) {
    /**
     * 使うビルドを決める。build を指定したらチャンネルに関係なくそのビルド（しきい値を下回るかは呼び出し側で警告する）。
     * 指定が無ければ、threshold で許されるチャンネルのうち最も新しいビルド。
     */
    suspend fun resolve(version: MinecraftVersion, threshold: PaperChannel, build: Int?): PaperBuild {
        try {
            if (build != null) return build(version.id, build)
            return newestAccepted(version.id, threshold)
                ?: throw SetupException(PaperBuildPicker.noAcceptedBuildMessage(version, threshold))
        } catch (error: Http.NotFound) {
            // 存在しないバージョンやビルドの指定は入力の誤り
            val target = if (build != null) "build $build for $version" else "builds for $version"
            throw SetupException("Paper has no $target", error)
        }
    }

    /** 番号を指定したビルド。無ければ [Http.NotFound]。 */
    suspend fun build(version: String, build: Int): PaperBuild {
        val url = "$projectUrl/versions/$version/builds/$build"
        return decode(url, http.getJson(url), PaperBuild.serializer())
    }

    /**
     * ビルドがある全バージョン（新しい順）。
     * プロジェクトの versions は {"1.21": ["1.21.11", …]} のようにまとめてあるので平らにする。
     * pre-release も含むので [MinecraftVersion] にはしない。
     */
    suspend fun versionIds(): Set<String> {
        val project = http.getJson(projectUrl) as? JsonObject
            ?: throw SetupException("unexpected response from $projectUrl: not a JSON object")
        val groups = project["versions"] as? JsonObject
            ?: throw SetupException("unexpected response from $projectUrl: no versions object")
        return groups.values.flatMap { group ->
            (group as? JsonArray ?: throw SetupException("unexpected response from $projectUrl: a version group is not an array"))
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        }.toSet()
    }

    /** そのバージョンの最新ビルドのチャンネル。 */
    suspend fun latestChannel(version: String): String {
        val url = "$projectUrl/versions/$version/builds/latest"
        return decode(url, http.getJson(url), PaperBuild.serializer()).channel
    }

    /**
     * そのバージョンに、threshold で許されるチャンネルのビルドが 1 つでもあるか。
     *
     * 多くは最新ビルドのチャンネルだけで決まる（1 回の問い合わせ）。最新が許されなくても古いビルドが
     * 許されるチャンネルにあり得るので、そのときは [resolve] と同じ絞り込みで一覧を確かめる。
     */
    suspend fun hasAcceptedBuild(version: String, threshold: PaperChannel): Boolean {
        if (PaperBuildPicker.channelAccepted(latestChannel(version), threshold)) return true
        return newestAccepted(version, threshold) != null
    }

    /** そのバージョンで、threshold で許されるチャンネルの最も新しいビルド。無ければ null。 */
    suspend fun newestAccepted(version: String, threshold: PaperChannel): PaperBuild? {
        val url = "$projectUrl/versions/$version/builds?${PaperBuildPicker.channelQuery(threshold)}"
        return PaperBuildPicker.pick(decode(url, http.getJson(url), BUILD_LIST), threshold)
    }

    /** そのバージョンの起動に必要な Java の major 番号。応答に無ければ null。 */
    suspend fun minimumJava(version: String): Int? {
        val details = http.getJson("$projectUrl/versions/$version") as? JsonObject
        val java = (details?.get("version") as? JsonObject)?.get("java") as? JsonObject
        return ((java?.get("version") as? JsonObject)?.get("minimum") as? JsonPrimitive)?.intOrNull
    }

    /** JSON をモデルにする。形が違えば SetupException。 */
    private fun <T> decode(url: String, json: JsonElement, serializer: kotlinx.serialization.KSerializer<T>): T =
        try {
            Http.JSON.decodeFromJsonElement(serializer, json)
        } catch (error: SerializationException) {
            throw SetupException("unexpected response from $url: ${error.message}", error)
        } catch (error: IllegalArgumentException) {
            throw SetupException("unexpected response from $url: ${error.message}", error)
        }

    companion object {
        /** Paper のプロジェクトの URL。 */
        const val PROJECT_URL: String = "https://fill.papermc.io/v3/projects/paper"

        /** Velocity のプロジェクトの URL。 */
        const val VELOCITY_PROJECT_URL: String = "https://fill.papermc.io/v3/projects/velocity"

        /** ビルド一覧（配列）の読み手。 */
        private val BUILD_LIST = kotlinx.serialization.builtins.ListSerializer(PaperBuild.serializer())
    }
}
