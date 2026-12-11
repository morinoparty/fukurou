package party.morino.fukurou.http

/** 応答を受け取れなかった（接続の拒否・切断・時間切れ）。テストの failed として記録し、eventually は再試行する。 */
public class HttpConnectionError(message: String, cause: Throwable? = null) : AssertionError(message, cause)
