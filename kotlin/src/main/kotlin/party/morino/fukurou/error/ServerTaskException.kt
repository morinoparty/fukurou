package party.morino.fukurou.error

/**
 * エージェントで実行したタスク（execute）か `server.run { }` のブロックがサーバーの上で例外を投げた。テストの failed として記録する。
 *
 * @property task タスク名（`server.run { }` では "run"）
 * @property remoteType サーバーで投げられた例外のクラス名
 * @property remoteStackTrace サーバーでのスタックトレース
 */
public class ServerTaskException(
    public val task: String,
    public val remoteType: String?,
    message: String,
    public val remoteStackTrace: String?,
    cause: Throwable? = null,
) : RuntimeException("task '$task' failed on the server: ${remoteType ?: "error"}: $message", cause)

/** サーバーでのスタックトレースを、IDE と JUnit の報告にそのまま出すための cause。自分のスタックトレースは持たない。 */
internal class RemoteStackTrace(stackTrace: String) : Throwable("on the server:\n$stackTrace", null, false, false)

/**
 * エージェントへの要求が受け付けられなかった（プレイヤーやワールドが無い、引数の誤り、未知のイベントの種類など）。
 * テストの failed として記録する。
 *
 * @property type エージェントの error.type（not_found / bad_request など）
 */
public class AgentRequestException(public val type: String, message: String) : RuntimeException(message)
