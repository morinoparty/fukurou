package party.morino.fukurou.engine.agent

/**
 * 参加してから今までにクライアントから届いたもの（1.21.4 以降のクライアントが送る）。
 *
 * @property loaded 読み込み画面を閉じた（閉じるのと同じ tick に送られる）
 * @property ticks 終わった tick の数。キーボードの割り当て（T でチャット欄を開くなど）は tick の中で処理される
 */
internal data class ClientSignals(val loaded: Boolean, val ticks: Long)
