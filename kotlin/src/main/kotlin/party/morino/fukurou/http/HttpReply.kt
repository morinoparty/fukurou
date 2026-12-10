package party.morino.fukurou.http

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * HTTP の応答。
 *
 * @property status 状態コード
 * @property headers ヘッダー（同じ名前の値は届いた順）
 * @property text 本文。文字コードは Content-Type の charset、無ければ UTF-8
 */
public class HttpReply internal constructor(
    public val status: Int,
    public val headers: Map<String, List<String>>,
    public val text: String,
) {
    /** ヘッダーの最初の値。名前の大文字と小文字は区別しない。 */
    public fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    /** 本文を JSON として読む。JSON でなければ AssertionError。 */
    public fun json(): JsonElement =
        try {
            Json.parseToJsonElement(text)
        } catch (error: SerializationException) {
            throw AssertionError("the response (HTTP $status) is not JSON: ${text.take(BODY_PREVIEW)}", error)
        }

    private companion object {
        /** 例外のメッセージに載せる本文の文字数。 */
        private const val BODY_PREVIEW = 200
    }
}
