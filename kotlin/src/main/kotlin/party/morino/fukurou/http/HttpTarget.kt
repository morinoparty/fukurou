package party.morino.fukurou.http

import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * プラグインがサーバーの中で開く HTTP サーバー（GameServer.http(portName)）。宛先は 127.0.0.1 のこのポートだけ。
 *
 * どの要求も 1 ステップ（on "server"、action "http"、label "GET api /health"）として記録する。4xx / 5xx は例外にせず、
 * リダイレクトも追わない。つながらない・切れた・時間切れは [HttpConnectionError]（eventually が再試行する）。
 *
 * URL と本文は result.json に残る。ヘッダーは残さないので、資格情報はヘッダーに入れる。
 * 本文に資格情報が入る API では GameServer.http(portName, recordBodies = false) にすると、本文だけを残さない。
 */
public interface HttpTarget {
    /** ServerSpec.port が決めた番号。 */
    public val port: Int

    /** http://127.0.0.1:<port>。 */
    public val baseUri: URI

    /** GET を送る。path は "/" で始まる（クエリを含めてよい）。 */
    public suspend fun get(path: String, headers: Map<String, String> = emptyMap()): HttpReply

    /** POST を送る。headers に Content-Type が無ければ application/json を付ける。 */
    public suspend fun post(path: String, body: String, headers: Map<String, String> = emptyMap()): HttpReply

    /**
     * 任意のメソッドで送る。本文は UTF-8 で送る。
     *
     * @throws HttpConnectionError timeout までに応答を受け取り終えなかった
     */
    public suspend fun request(
        method: String,
        path: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        timeout: Duration = 10.seconds,
    ): HttpReply
}
