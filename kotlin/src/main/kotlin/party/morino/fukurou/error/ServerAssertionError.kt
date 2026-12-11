package party.morino.fukurou.error

/**
 * `server.run { }` のブロックがサーバーの上で AssertionError を投げた。テストの failed として記録し、`eventually` は再試行する。
 *
 * @property remoteType サーバーで投げられたもののクラス名
 * @property remoteStackTrace サーバーでのスタックトレース
 */
public class ServerAssertionError(
    public val remoteType: String,
    message: String,
    public val remoteStackTrace: String,
) : AssertionError(message, RemoteStackTrace(remoteStackTrace))
