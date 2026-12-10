package party.morino.fukurou.http

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * HTTP の応答。
 *
 * @property status 状態コード
 * @property headers ヘッダー（同じ名前の値は届いた順）
 * @property text 本文。文字コードは Content-Type の charset、無ければ UTF-8
 * @property showBody 失敗のメッセージに本文を載せてよいか（GameServer.http の recordBodies）
 */
public class HttpReply internal constructor(
    public val status: Int,
    public val headers: Map<String, List<String>>,
    public val text: String,
    private val showBody: Boolean = true,
) {
    /** ヘッダーの最初の値。名前の大文字と小文字は区別しない。 */
    public fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    /** 本文を JSON として読む。JSON でなければ AssertionError。 */
    public fun json(): JsonElement =
        try {
            Json.parseToJsonElement(text).also(::requireStrict)
        } catch (error: SerializationException) {
            // 解析の例外のメッセージにも本文の一部が入り、harness.log と JUnit の報告に残るので、載せないなら原因にも付けない
            if (!showBody) throw AssertionError("the response (HTTP $status) is not JSON; its body is not shown because of recordBodies = false")
            throw AssertionError("the response (HTTP $status) is not JSON: ${text.take(BODY_PREVIEW)}", error)
        }

    /** parseToJsonElement は引用符の無い単語（HTML や OK）も値として読むので、JSON の値でなければ SerializationException。 */
    private fun requireStrict(element: JsonElement) {
        when (element) {
            is JsonObject -> element.values.forEach(::requireStrict)
            is JsonArray -> element.forEach(::requireStrict)
            is JsonPrimitive -> if (!element.isString && !BARE_VALUE.matches(element.content)) {
                throw SerializationException("unexpected token: ${element.content}")
            }
        }
    }

    private companion object {
        /** 引用符なしで書ける JSON の値。 */
        private val BARE_VALUE = Regex("""true|false|null|-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""")

        /** 例外のメッセージに載せる本文の文字数。 */
        private const val BODY_PREVIEW = 200
    }
}
