package party.morino.fukurou.engine.http

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import party.morino.fukurou.engine.step.StepRunner
import party.morino.fukurou.engine.test.StepHost
import party.morino.fukurou.http.HttpConnectionError
import party.morino.fukurou.http.HttpReply
import party.morino.fukurou.http.HttpTarget
import party.morino.fukurou.result.model.step.HttpExchangeInfo
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.Charset
import java.util.concurrent.CompletionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration

/**
 * 宣言したポート 1 つへの HTTP（HttpTarget の実装）。
 *
 * @property host ステップの記録先を探すサーバー
 * @property name ServerSpec.port に渡した名前
 * @property recordBodies 要求と応答の本文を result.json に残すか
 * @property checkServer サーバーのプロセスの生存確認（死んでいれば ServerUnavailableException）
 */
internal class HttpAccess(
    private val host: StepHost,
    private val name: String,
    override val port: Int,
    private val recordBodies: Boolean,
    private val checkServer: () -> Unit,
) : HttpTarget {
    override val baseUri: URI = URI.create("http://127.0.0.1:$port")

    override suspend fun get(path: String, headers: Map<String, String>): HttpReply = request("GET", path, null, headers)

    override suspend fun post(path: String, body: String, headers: Map<String, String>): HttpReply {
        val typed = headers.keys.any { it.equals(CONTENT_TYPE, ignoreCase = true) }
        return request("POST", path, body, if (typed) headers else headers + (CONTENT_TYPE to "application/json"))
    }

    override suspend fun request(
        method: String,
        path: String,
        body: String?,
        headers: Map<String, String>,
        timeout: Duration,
    ): HttpReply {
        require(path.startsWith("/")) { "path must start with '/', got '$path'" }
        require(timeout.isPositive()) { "timeout must be positive, got $timeout" }
        val request = HttpRequest.newBuilder(URI.create("$baseUri$path"))
            .method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
            .apply { headers.forEach { (key, value) -> addHeader(key, value) } }
            .build()
        // クエリには秘密が入りうるので、一覧とログに出る label には載せない
        val label = "$method $name ${path.substringBefore('?')}"
        return StepRunner.step(host, StepRunner.ON_SERVER, ACTION, label) { run, stepId ->
            fun record(reply: HttpReply?) {
                if (run == null || stepId == null) return
                val info = HttpExchangeInfo(
                    method = method,
                    url = request.uri().toString(),
                    status = reply?.status,
                    requestBody = body?.take(RECORDED_BODY).takeIf { recordBodies },
                    responseBody = reply?.text?.take(RECORDED_BODY).takeIf { recordBodies },
                )
                run.host.observer.httpExchanged(run.testId, info, stepId)
            }
            // 失敗や取り消しでも要求が残るよう先に記録し、応答が来たら置き換える
            record(null)
            val reply = try {
                withTimeoutOrNull(timeout) { send(request) } ?: throw HttpTimeoutException("no response within $timeout")
            } catch (error: IOException) {
                host.log("http: $label: $error")
                // サーバーが終わっているなら、接続の失敗ではなくサーバーの死亡として伝える（eventually も再試行しない）
                checkServer()
                throw HttpConnectionError("$label (port $port) failed: $error", error)
            }
            host.log("http: $label: ${reply.status}")
            record(reply)
            reply
        }
    }

    /** 送って本文まで受け取る。 */
    private suspend fun send(request: HttpRequest): HttpReply {
        val response = suspendCancellableCoroutine { continuation ->
            val future = client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray())
            // kotlinx の await は cancel(false) を呼ぶが、HttpClient は cancel(true) でなければ接続を閉じない
            continuation.invokeOnCancellation { future.cancel(true) }
            future.whenComplete { value, error ->
                when {
                    error == null -> continuation.resume(value)
                    else -> continuation.resumeWithException((error as? CompletionException)?.cause ?: error)
                }
            }
        }
        val headers = response.headers()
        val charset = charsetOf(headers.firstValue(CONTENT_TYPE).orElse(null))
        return HttpReply(response.statusCode(), headers.map(), String(response.body(), charset), recordBodies)
    }

    companion object {
        /** ステップのアクション名。 */
        private const val ACTION = "http"

        private const val CONTENT_TYPE = "Content-Type"

        /** result.json に残す本文の文字数。 */
        private const val RECORDED_BODY = 4096

        /** Content-Type の charset。 */
        private val CHARSET = Regex("""charset\s*=\s*"?([^\s;"]+)""", RegexOption.IGNORE_CASE)

        /** 全サーバーで共有する。手元のサーバーにしか送らないので、JVM のプロキシの設定は使わない。 */
        private val client: HttpClient by lazy {
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY)
                .build()
        }

        /** ヘッダーを足す。JDK の例外のメッセージには値（資格情報でありうる）が入り result.json に残るので、値を除いて投げ直す。 */
        private fun HttpRequest.Builder.addHeader(name: String, value: String) {
            try {
                header(name, value)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("header '$name' cannot be sent: the name is reserved, or the name or value has invalid characters")
            }
        }

        /** 本文の文字コード。指定が無いか知らない名前なら UTF-8。 */
        private fun charsetOf(contentType: String?): Charset {
            val name = contentType?.let { CHARSET.find(it) }?.groupValues?.get(1) ?: return Charsets.UTF_8
            return try {
                Charset.forName(name)
            } catch (_: IllegalArgumentException) {
                Charsets.UTF_8
            }
        }
    }
}
