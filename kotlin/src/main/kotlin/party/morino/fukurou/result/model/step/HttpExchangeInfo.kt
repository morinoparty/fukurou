package party.morino.fukurou.result.model.step

import kotlinx.serialization.Serializable

/**
 * http ステップの要求と応答。ヘッダーは資格情報を含むので持たない。
 *
 * @property method メソッド
 * @property url クエリを含む URL
 * @property status 状態コード。応答が無ければ null
 * @property requestBody 要求の本文の先頭 4096 文字。本文が無いか、recordBodies = false なら null
 * @property responseBody 応答の本文の先頭 4096 文字。応答が無いか、recordBodies = false なら null
 */
@Serializable
public data class HttpExchangeInfo(
    val method: String,
    val url: String,
    val status: Int? = null,
    val requestBody: String? = null,
    val responseBody: String? = null,
)
