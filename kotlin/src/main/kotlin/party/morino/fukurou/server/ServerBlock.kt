package party.morino.fukurou.server

import java.io.Serializable
import java.util.concurrent.Callable

/**
 * [GameServer.run] でサーバーのメインスレッドへ送るブロック。ふつうはラムダで書く。
 *
 * Java の直列化で送るので、外の値はコピーで渡る。捕まえてよいのは Serializable な値だけで、戻り値も Serializable か Unit か null に限る。
 */
public fun interface ServerBlock<out R> : Callable<@UnsafeVariance R>, Serializable
