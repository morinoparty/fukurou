package party.morino.fukurou.engine.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.chat.ChatType
import net.kyori.adventure.chat.SignedMessage
import net.kyori.adventure.dialog.DialogLike
import net.kyori.adventure.identity.Identity
import net.kyori.adventure.inventory.Book
import net.kyori.adventure.inventory.BookLike
import net.kyori.adventure.key.Key
import net.kyori.adventure.pointer.Pointers
import net.kyori.adventure.resource.ResourcePackInfoLike
import net.kyori.adventure.resource.ResourcePackRequest
import net.kyori.adventure.resource.ResourcePackRequestLike
import net.kyori.adventure.sound.Sound
import net.kyori.adventure.sound.SoundStop
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentLike
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import net.kyori.adventure.title.Title
import net.kyori.adventure.title.TitlePart
import party.morino.fukurou.engine.audience.AudienceDispatcher
import party.morino.fukurou.engine.audience.OfflineUuid
import party.morino.fukurou.engine.audience.PlayerPointers
import party.morino.fukurou.engine.client.ClientProcess
import party.morino.fukurou.engine.log.LogWindow
import party.morino.fukurou.engine.log.WindowedLogView
import party.morino.fukurou.engine.step.StepRunner
import party.morino.fukurou.engine.test.TestRun
import party.morino.fukurou.engine.x11.HeldInput
import party.morino.fukurou.engine.x11.KeycodeResolver
import party.morino.fukurou.engine.x11.MinecraftWindow
import party.morino.fukurou.engine.x11.VirtualDisplay
import party.morino.fukurou.error.ClientDiedException
import party.morino.fukurou.error.FukurouException
import party.morino.fukurou.error.HarnessTimeoutException
import party.morino.fukurou.error.InputException
import party.morino.fukurou.error.ServerUnavailableException
import party.morino.fukurou.error.UnsupportedCapabilityException
import party.morino.fukurou.log.LogMark
import party.morino.fukurou.log.LogMatch
import party.morino.fukurou.log.LogView
import party.morino.fukurou.player.Chord
import party.morino.fukurou.player.KeySym
import party.morino.fukurou.player.MouseButton
import party.morino.fukurou.player.Perspective
import party.morino.fukurou.player.Player
import party.morino.fukurou.player.PlayerProfile
import party.morino.fukurou.player.Screenshot
import party.morino.fukurou.result.model.test.ScreenshotInfo
import party.morino.fukurou.result.output.ArtifactLayout
import party.morino.fukurou.result.output.ResultIds
import party.morino.fukurou.spi.capability.AudienceCommands
import party.morino.fukurou.spi.capability.CommandEcho
import party.morino.fukurou.spi.capability.PlayerCommands
import party.morino.fukurou.spi.model.CommandCall
import party.morino.fukurou.state.PlayerSnapshot
import party.morino.fukurou.world.GameMode
import party.morino.fukurou.world.Location
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.io.path.fileSize
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * 参加済みのプレイヤー（Player の実装）。
 *
 * 専用の仮想ディスプレイとクライアントを持つ。クライアントを起動し直しても同じインスタンスのまま中身を付け替えるので、
 * テストが持っている参照は古くならない。入力（キー・文字・チャット・撮影）はプレイヤーごとの Mutex で直列にし、
 * 2 つのレーンからの打鍵が混ざらないようにする。
 *
 * @property server 参加したサーバー（ネットワークではプロキシ）
 * @property profile 参加前の宣言
 * @property client クライアントのプロセス
 * @property display 専用の仮想ディスプレイ
 */
internal class PlayerSession(
    override val server: ServerInstance,
    override val profile: PlayerProfile,
    val client: ClientProcess,
    val display: VirtualDisplay,
) : Player {
    /** プレイヤー名。 */
    override val name: String get() = profile.name

    /** オフラインモードの UUID。 */
    override val uuid: UUID = OfflineUuid.of(profile.name)

    /** Adventure の pointers。 */
    private val pointers: Pointers = PlayerPointers.of(profile.name, uuid, profile.locale)

    /** 入力を直列にするロック。 */
    private val input = Mutex()

    /** 押したままのキーとボタン（テストの終わりに releaseHeldInput が離す）。 */
    private val held = HeldInput()

    /** 最後に送ったキーかクリック。処理されたと分かったら null。 */
    @Volatile
    private var lastInput: InputMark? = null

    /** インストール（portablemc --dry）を 1 回にするロック。 */
    private val installLock = Mutex()

    /** インストール済みか。 */
    @Volatile
    private var installed = false

    /** ハーネスが送った F5 の回数。 */
    val perspective: PerspectiveCounter = PerspectiveCounter()

    /** クライアントのウィンドウ。キー入力が必要になった時点で探す（起動し直すと探し直す）。 */
    @Volatile
    private var window: MinecraftWindow? = null

    /** 今のセッションでの起動回数（ログの回収名の k）。 */
    @Volatile
    var launches: Int = 0

    /** クライアントを起動中か。 */
    @Volatile
    var running: Boolean = false
        private set

    /** leave でサーバーから抜けているか。 */
    @Volatile
    var away: Boolean = false
        private set

    /** 最後に居場所が 1 台に決まったサーバー。 */
    @Volatile
    private var lastServer: ServerInstance = server.entry

    /** 今の起動の latest.log の窓。起動し直すと付け替える。 */
    @Volatile
    var logWindow: LogWindow = LogWindow(client.latestLog)
        private set

    /** 今の起動の latest.log の artifact 内のパス（logRanges のキー）。 */
    @Volatile
    var clientLogPath: String = ArtifactLayout.sessionClientLog(0, profile.name, 1)
        private set

    /** クライアントの latest.log（テストごとの窓）。 */
    override val log: LogView = WindowedLogView(
        window = { logWindow },
        source = "${profile.name}'s client log",
        artifactPath = { clientLogPath },
        liveness = server::checkLiveness,
        // tearDown など記録しないスコープではテストの期限を使わない
        deadline = { StepRunner.deadlineOf(server) },
    )

    // --- 起動と停止 -----------------------------------------------------------------

    /** クライアント本体とアセットをダウンロードしておく（起動はしない）。2 回目以降は何もしない。 */
    suspend fun ensureInstalled() {
        installLock.withLock {
            if (installed) return
            server.log("$name: installing the client")
            client.install(server.definition.installTimeout)
            installed = true
        }
    }

    /** 専用ディスプレイを起動し、その上でクライアントを起動してサーバーへ参加させる。 */
    suspend fun launch(address: InetSocketAddress) {
        // 前の起動のディスプレイ番号が再利用されうるので、キーマップを読み直させる
        val displayName = display.start()
        KEYCODES.invalidate(displayName)
        server.log("$name: display $displayName")
        client.start(displayName, address)
        launches++
        running = true
        window = null
        // 新しいクライアントは何も押していない
        held.clear()
        perspective.reset()
    }

    /** JoinCoordinator から: 参加を確認した。この起動の latest.log を窓にする。 */
    fun joined() {
        clientLogPath = ArtifactLayout.sessionClientLog(server.sessionIndex, name, launches)
        logWindow = LogWindow(client.latestLog)
        away = false
        lastServer = server.entry
    }

    /** クライアントとディスプレイを止める。 */
    suspend fun shutdown() {
        if (!running && !client.isAlive && !display.isAlive) return
        val displayName = runCatching { display.display }.getOrNull()
        try {
            client.stop(CLIENT_GRACE)
        } finally {
            display.stop(DISPLAY_GRACE)
            displayName?.let(KEYCODES::invalidate)
            window = null
            // 止めたクライアントのキーは押されていない
            held.clear()
            running = false
        }
    }

    /** クライアントが死んでいれば ClientDiedException。leave で止めたものは死亡と数えない。 */
    fun checkAlive() {
        if (!away) client.checkAlive()
    }

    /** 起動し直すべき理由（クライアントの死亡か、leave したまま）。どちらでもなければ null。 */
    fun deathReason(): String? =
        if (away) "the player left and did not rejoin" else (runCatching { client.checkAlive() }.exceptionOrNull() as? ClientDiedException)?.message

    /**
     * クライアントを止めてログを回収し、起動し直して参加を待つ。
     */
    suspend fun relaunch() {
        shutdown()
        server.collectClientLog(this)
        server.dirty.remove(name)
        JoinCoordinator.join(server, this)
    }

    // --- サーバー間の移動（ネットワーク） ------------------------------------------------------

    /** 今居るサーバー。移動の途中では最後に居た場所。 */
    override val currentServer: ServerInstance
        get() {
            // 1 台だけなら、ログを見るまでもない
            if (server.backends.isEmpty()) return server
            PlayerLocator.settled(server.playable) { it.hasPlayer(name) }?.let { lastServer = it }
            return lastServer
        }

    /** サーバー側の操作の宛先。呼ぶたびに決める。 */
    private fun here(): ServerInstance {
        requirePresent()
        return currentServer
    }

    /** leave した後の操作なら投げる。 */
    private fun requirePresent() {
        check(!away) { "$name left the server; call rejoin()" }
    }

    /** /server <label> を送り、移動が終わるまで待つ（switch_server）。 */
    override suspend fun switchTo(label: String, timeout: Duration): Unit = switchTo(server.backend(label), timeout, server::checkLiveness)

    /** switchTo の本体。liveness は移動を待つ間に確かめる生存。 */
    private suspend fun switchTo(target: ServerInstance, timeout: Duration, liveness: () -> Unit) {
        inputStep("switch_server", target.shortLabel) { run ->
            if (isOnlyOn(target)) return@inputStep
            // プロキシのコマンドはバックエンドのログに出ないので、sendCommand ではなく移動そのものを待つ
            typeChat(run, "/server ${target.shortLabel}")
            awaitArrival(target, timeout, liveness)
        }
    }

    /** 移動が終わるまで待つ（await_server）。 */
    override suspend fun awaitServer(label: String, timeout: Duration) {
        val target = server.backend(label)
        requirePresent()
        StepRunner.step(server, name, "await_server", label) { _, _ -> awaitArrival(target, timeout) }
    }

    /** target だけがプレイヤーを参加中と見なしているか。 */
    private fun isOnlyOn(target: ServerInstance): Boolean = PlayerLocator.settled(server.playable) { it.hasPlayer(name) } === target

    /** テストの前に居るべき場所（入口のサーバー）に居るか。1 台だけなら常に true。 */
    fun isAtEntry(): Boolean = server.backends.isEmpty() || isOnlyOn(server.entry)

    /** target に着くまで待つ。時間切れは AssertionError（プラグインが移さなかった、など）。 */
    private suspend fun awaitArrival(target: ServerInstance, timeout: Duration, liveness: () -> Unit = server::checkLiveness) {
        waitFor(timeout, { isOnlyOn(target) }, liveness) {
            AssertionError("$name did not reach ${target.shortLabel} within $timeout; $name is on ${currentServer.shortLabel}")
        }
        awaitClientReady(target, liveness)
    }

    /**
     * target に居るクライアントが入力を受け付けるまで待つ。参加・再参加・サーバーの移動のどれもここを通る。
     *
     * 参加の行はクライアントの読み込み画面より先に出て、その間の入力は失われる。読み込み画面を閉じたクライアントが送る
     * パケットをエージェントで待つ。それを送らない 1.21.3 以前とエージェントの無いサーバーでは、決まった時間だけ待つ。
     */
    suspend fun awaitClientReady(target: ServerInstance, liveness: () -> Unit) {
        lastInput = null
        if (target.agentAccess.clientSignals(name) == null) {
            delay(CLIENT_LOAD)
            return
        }
        val deadline = TimeSource.Monotonic.markNow() + CLIENT_LOAD_TIMEOUT
        while (true) {
            // 居なくなった（すぐにキックされた・移された）なら、待つものは無い
            val signals = target.agentAccess.clientSignals(name)
                ?: return server.warn("$name left ${target.shortLabel} before the client finished loading")
            if (signals.loaded) return
            liveness()
            if (deadline.hasPassedNow()) {
                throw HarnessTimeoutException("$name's client did not finish loading the world on ${target.resultId} within $CLIENT_LOAD_TIMEOUT")
            }
            delay(SIGNAL_POLL)
        }
    }

    /** 今までに送ったキーとクリックの位置を覚える。入力を送った直後に呼ぶ。 */
    private suspend fun markInput() {
        val here = currentServer
        lastInput = InputMark(here, here.agentAccess.clientSignals(name)?.ticks, TimeSource.Monotonic.markNow())
    }

    /**
     * 最後のキーかクリックをクライアントが処理し終えるまで待つ（済んでいれば待たない）。
     *
     * 文字は入力欄にフォーカスがあるときにしか届かず、フォーカスはクリックを処理するか、T の次の tick で
     * チャット欄を開くまで移らない。描画が詰まると 1 フレームが 1 秒を超えるので、時間ではなくクライアントの tick を数える。
     */
    private suspend fun awaitInputProcessed() {
        val mark = lastInput ?: return
        lastInput = null
        var ticks = mark.ticks
        while (true) {
            // 数えられない（古い版・エージェントなし・途中でサーバーを離れた）なら、決まった時間だけ待つ
            val signals = if (ticks == null) null else mark.server.agentAccess.clientSignals(name)
            if (ticks == null || signals == null) return delay(INPUT_SETTLE - mark.at.elapsedNow())
            // 参加し直すと 0 から数え直しになる
            if (signals.ticks < ticks) ticks = signals.ticks
            if (signals.ticks - ticks >= INPUT_TICKS) return
            server.checkLiveness()
            if (mark.at.elapsedNow() > INPUT_TIMEOUT) {
                throw InputException("$name's client did not process the last key press or click within $INPUT_TIMEOUT")
            }
            delay(SIGNAL_POLL)
        }
    }

    /** 条件が成り立つまで、サーバーとクライアントの生存（liveness）を確かめながら待つ。 */
    private suspend fun waitFor(
        timeout: Duration,
        condition: () -> Boolean,
        liveness: () -> Unit = server::checkLiveness,
        failure: () -> Throwable,
    ) {
        val deadline = TimeSource.Monotonic.markNow() + timeout
        while (!runInterruptible(Dispatchers.IO) { condition() }) {
            if (deadline.hasPassedNow()) throw failure()
            liveness()
            delay(LOCATION_POLL)
        }
    }

    /** クライアントを止め、居たサーバーのログに退出が出るまで待つ（leave）。 */
    override suspend fun leave() {
        val from = here()
        StepRunner.step(server, name, "leave", from.shortLabel) { _, _ ->
            input.withLock {
                // 止めたクライアントを死亡と数えないよう、止める前に印を付ける
                away = true
                shutdown()
            }
            waitFor(LEAVE_TIMEOUT, { !from.hasPlayer(name) }) {
                HarnessTimeoutException("${from.resultId} did not log that $name left within $LEAVE_TIMEOUT")
            }
        }
    }

    /** クライアントを起動し直し、入口のサーバーに参加する（rejoin）。 */
    override suspend fun rejoin() {
        check(away) { "$name has not left the server; call leave() first" }
        StepRunner.step(server, name, "rejoin", server.entry.shortLabel) { _, _ ->
            server.relaunchDuringTest(this)
        }
    }

    /**
     * テストの前に入口のサーバーへ戻す（テストの外なので harness.log にだけ残る）。
     *
     * @return 戻れず、クライアントを起動し直すべき理由。入口に居れば null
     * @throws ServerUnavailableException サーバーが終わっている（起動し直しても戻れない）
     */
    suspend fun returnToEntry(): String? {
        if (isAtEntry()) return null
        return try {
            // ほかのプレイヤーのクライアントの死亡は、その人の番に扱う
            switchTo(server.entry, RETURN_TIMEOUT) {
                server.checkServersAlive()
                checkAlive()
            }
            null
        } catch (error: ServerUnavailableException) {
            throw error
        } catch (error: AssertionError) {
            error.message
        } catch (error: FukurouException) {
            // クライアントの死亡、入力の失敗、ウィンドウが見つからない、など
            error.message
        }
    }

    /** ウィンドウ。最初の呼び出し（と起動し直した後）は現れるまで待つ。 */
    private suspend fun window(timeout: Duration = server.definition.joinTimeout): MinecraftWindow =
        window ?: MinecraftWindow.waitFor(display.display, KEYCODES, timeout).also { window = it }

    // --- 入力（xdotool） -------------------------------------------------------------

    /** 入力のステップ。記録し、プレイヤーの入力のロックを取ってから本体を実行する。 */
    private suspend fun <T> inputStep(action: String, label: String, body: suspend (TestRun?) -> T): T {
        requirePresent()
        return StepRunner.step(server, name, action, label, inputPlayer = name) { run, _ -> input.withLock { body(run) } }
    }

    /** キーを 1 回押す（press_key）。 */
    override suspend fun pressKey(key: KeySym) {
        inputStep(ACTION_PRESS_KEY, key.keysym) { run ->
            // passed で終わらなければ画面が開いたままかもしれない
            run?.touched?.add(name)
            window().pressKey(key)
            markInput()
            if (key == KeySym.F5) perspective.pressed()
        }
    }

    /** キーを同時に押す（press_key、label は "F3+d"）。 */
    override suspend fun pressChord(chord: Chord) {
        inputStep(ACTION_PRESS_KEY, chord.toString()) { run ->
            run?.touched?.add(name)
            window().pressChord(chord)
            markInput()
        }
    }

    /** 最後のキーかクリックが処理されるのを待ち、文字列を入力する（type_text）。 */
    override suspend fun typeText(text: String) {
        inputStep("type_text", text) { run ->
            run?.touched?.add(name)
            val current = window()
            awaitInputProcessed()
            current.typeText(text)
        }
    }

    /** T でチャット欄を開き、開くのを待って入力し、Return で送る（chat）。 */
    override suspend fun chat(text: String) {
        inputStep("chat", text) { run -> typeChat(run, text) }
    }

    /** チャット欄を開いて text を送る。呼び出し側が入力のロックを持っている前提。 */
    private suspend fun typeChat(run: TestRun?, text: String) {
        // 最後まで送れれば画面は残らない。途中で失敗するとチャット欄が開いたままなので、その間だけ touched にする
        val alreadyTouched = run?.touched?.contains(name) ?: true
        run?.touched?.add(name)
        val current = window()
        current.pressKey(KeySym.T)
        // チャット欄が開く前に入力すると、先頭の文字か全体が失われる。開いたかを確かめずに送り直すと 2 回実行されうる
        markInput()
        awaitInputProcessed()
        current.typeText(text)
        current.pressKey(KeySym.ENTER)
        if (!alreadyTouched) run?.touched?.remove(name)
    }

    /** チャット欄からコマンドを送り、種類の CommandEcho が返すサーバーログの行を待つ。 */
    override suspend fun sendCommand(command: String, timeout: Duration): LogMatch {
        val stripped = command.removePrefix("/")
        val current = here()
        val echo = current.capability(CommandEcho::class) ?: throw UnsupportedCapabilityException(current.type.id, "CommandEcho")
        // 送信前に印を付け、同じテストの前のコマンドの行に一致しないようにする
        val mark = current.mark()
        chat("/$stripped")
        return current.awaitLog(echo.issuedCommand(name, stripped), timeout, mark)
    }

    /** F5 を必要な回数押して視点を合わせる（1 回 1 ステップ）。 */
    override suspend fun perspective(perspective: Perspective) {
        repeat(this.perspective.pressesTo(perspective)) { pressKey(KeySym.F5) }
    }

    // --- 押したままの入力とマウス（v3 設計 §2.2） ----------------------------------------

    /** キーを押したままにする（press_key、label は "w down"）。テストの終わりまでに離さなければ releaseHeldInput が離す。 */
    override suspend fun keyDown(key: KeySym) {
        inputStep(ACTION_PRESS_KEY, "${key.keysym} down") { run ->
            // 押したままのキーは画面や移動の状態を残すので、passed で終わらなければ起動し直す
            run?.touched?.add(name)
            val current = window()
            // 送信に失敗しても押されているかもしれないので、送る前に記録する（ウィンドウが無ければ何も押していない）
            held.keyPressed(key)
            current.keyDown(key)
        }
    }

    /** 押したままのキーを離す（press_key、label は "w up"）。 */
    override suspend fun keyUp(key: KeySym) {
        inputStep(ACTION_PRESS_KEY, "${key.keysym} up") { _ ->
            window().keyUp(key)
            // 離せたときだけ記録から消す（失敗したものはテストの終わりにもう一度離す）
            held.keyReleased(key)
        }
    }

    /** キーを duration の間押し続ける（hold_key、label は "w 2s"）。待ちはステップの期限で打ち切られ、必ず離す。 */
    override suspend fun holdKey(key: KeySym, duration: Duration) {
        require(duration.isPositive()) { "holdKey duration must be positive (got $duration)" }
        heldStep(ACTION_HOLD_KEY, "${key.keysym} ${StepRunner.seconds(duration)}s", duration,
            press = { current ->
                held.keyPressed(key)
                current.keyDown(key)
            },
            release = { current ->
                current.keyUp(key)
                held.keyReleased(key)
            },
        )
    }

    /**
     * keys を順に押し（press_key "w down"）、block を実行し、最後に逆の順で離す（press_key "w up"）。
     * block の間は入力のロックを持たないので、block から同じプレイヤーへ入力できる（歩きながらジャンプなど）。
     * 離すのは例外・取り消しでも NonCancellable で行い、離せなかったキーはテストの終わりに releaseHeldInput が離す。
     */
    override suspend fun <T> holding(keys: List<KeySym>, block: suspend () -> T): T {
        require(keys.isNotEmpty()) { "holding needs at least one key" }
        val pressed = mutableListOf<KeySym>()
        return HeldInput.releasingAfter(release = { HeldInput.releaseEach(pressed.asReversed()) { keyUp(it) } }) {
            for (key in keys) {
                // 押し始めたものは送信に失敗しても離す対象にする
                pressed += key
                keyDown(key)
            }
            block()
        }
    }

    /** マウスをウィンドウの座標へ動かす（mouse_move、label は "640,360"）。 */
    override suspend fun mouseMove(x: Int, y: Int) {
        // 引数の誤りはステップを記録する前に知らせる
        MinecraftWindow.checkPoint(x, y)
        inputStep(ACTION_MOUSE_MOVE, "$x,$y") { _ -> window().mouseMove(x, y) }
    }

    /** 今のカーソルの位置でクリックする（click、label は "left"）。 */
    override suspend fun click(button: MouseButton) {
        inputStep(ACTION_CLICK, button.label) { run ->
            // クリックで画面が開くことがある
            run?.touched?.add(name)
            window().click(button)
            markInput()
        }
    }

    /** (x, y) へ動かしてクリックする（mouse_move と click の 2 ステップ）。 */
    override suspend fun click(x: Int, y: Int, button: MouseButton) {
        MinecraftWindow.checkPoint(x, y)
        mouseMove(x, y)
        click(button)
    }

    /** ボタンを duration の間押し続ける（hold_mouse、label は "left 1.5s"）。待ちはステップの期限で打ち切られ、必ず離す。 */
    override suspend fun holdMouse(button: MouseButton, duration: Duration) {
        require(duration.isPositive()) { "holdMouse duration must be positive (got $duration)" }
        heldStep(ACTION_HOLD_MOUSE, "${button.label} ${StepRunner.seconds(duration)}s", duration,
            press = { current ->
                held.buttonPressed(button)
                current.mouseDown(button)
            },
            release = { current ->
                current.mouseUp(button)
                held.buttonReleased(button)
            },
        )
    }

    /** ホイールを回す（scroll、label は "3"）。正で下、負で上。 */
    override suspend fun scroll(steps: Int) {
        require(steps != 0) { "scroll steps must not be 0" }
        inputStep(ACTION_SCROLL, steps.toString()) { _ -> window().scroll(steps) }
    }

    /** ホットバーのスロット（0〜8）を数字キーで選ぶ（press_key、label は "1"〜"9"）。 */
    override suspend fun selectHotbar(slot: Int) {
        require(slot in 0 until HOTBAR_KEYS.size) { "hotbar slot must be 0..${HOTBAR_KEYS.size - 1} (got $slot)" }
        pressKey(HOTBAR_KEYS[slot])
    }

    /**
     * テストの終わりに、押したままのキーとボタンを離す（finishTest から）。ステップにはせず、投げない。
     *
     * ウィンドウがまだ無い・入力のロックが取れない（置き去りのレーンが持っている）・xdotool が失敗したときは、
     * 押したままかもしれないので dirty にし、次のテストの前にクライアントを起動し直させる。
     */
    suspend fun releaseHeldInput() {
        val problem = held.releaseAtEnd(window, input, RELEASE_TIMEOUT) ?: return
        server.warn("$name: could not release held keys or buttons: $problem")
        server.dirty.putIfAbsent(name, DIRTY_HELD_INPUT_REASON)
    }

    /**
     * 押し続けるステップ（hold_key / hold_mouse）。press → delay(duration) → release。
     * 押すときと離すときだけ入力のロックを取り、待ちの間は持たない。離すのは例外・取り消し・期限でも NonCancellable で行う。
     */
    private suspend fun heldStep(
        action: String,
        label: String,
        duration: Duration,
        press: suspend (MinecraftWindow) -> Unit,
        release: suspend (MinecraftWindow) -> Unit,
    ) {
        requirePresent()
        StepRunner.step(server, name, action, label, inputPlayer = name) { run, _ ->
            run?.touched?.add(name)
            var current: MinecraftWindow? = null
            // 離すのは NonCancellable なので、置き去りのレーンがロックを持ち続けても止まらないよう RELEASE_TIMEOUT で打ち切る。
            // 打ち切ったら記録が残り、テストの終わりの releaseHeldInput がもう一度離す（だめなら dirty）
            val releaseOnce: suspend () -> Unit = {
                current?.let { found ->
                    // 取り消しの例外にすると呼び出し元の取り消しと区別できないので、入力の失敗にする
                    withTimeoutOrNull(RELEASE_TIMEOUT) { input.withLock { release(found) } }
                        ?: throw InputException("$name: could not take the input lock to release $label within $RELEASE_TIMEOUT")
                }
            }
            HeldInput.releasingAfter(release = releaseOnce) {
                input.withLock {
                    val found = window()
                    current = found
                    press(found)
                }
                // ステップの withTimeout がテストの期限で打ち切る
                delay(duration)
            }
        }
    }

    /**
     * テストの前にチャットの HUD を消し（F3+D）、視点を一人称へ戻す。ベストエフォートで記録しない。
     */
    suspend fun normalizeView() {
        try {
            input.withLock {
                val current = window()
                current.pressChord(KeySym.F3 + KeySym.D)
                repeat(perspective.pressesToFirstPerson()) { current.pressKey(KeySym.F5) }
            }
        } catch (error: FukurouException) {
            // 画面を開いたまま押した F5 は数え損なうので確実ではない。失敗しても警告に留める
            server.warn("$name: could not normalize the view: ${error.message}")
        }
        perspective.reset()
    }

    // --- スクリーンショット -------------------------------------------------------------

    /** F2 で撮影し、tests/<id>/screenshots/<player>/<name>.png に保存する（screenshot）。 */
    override suspend fun screenshot(name: String): Screenshot {
        // ファイル名とビューアのパスになるので、テストの id と同じ規則に限る
        require(ResultIds.TEST_ID.matches(name)) { "screenshot name '$name' must match ${ResultIds.TEST_ID.pattern}" }
        require(name != FAILURE_SCREENSHOT) { "'$FAILURE_SCREENSHOT' is reserved for the screenshot taken when a test fails" }
        requirePresent()
        return StepRunner.step(server, this.name, "screenshot", name, inputPlayer = this.name, screenshotOf = { it.artifactPath }) { run, stepId ->
            checkNotNull(run) { "screenshot($name) needs a running test; call it inside server.test { } or a JUnit test" }
            // eventually / awaitUntil の試行（stepId が null）では撮り直しを許し、そのブロックのステップに結びつける
            val owner = StepRunner.claimScreenshot(run, this.name, name, stepId)
            input.withLock { capture(run, name, owner, server.definition.joinTimeout) }
        }
    }

    /**
     * 失敗時の撮影。ウィンドウは短い時間（10 秒）だけ待ち、ステップにはしない。
     *
     * @param stepId 失敗したステップの仮 id
     */
    suspend fun captureFailure(run: TestRun, stepId: Long?, windowTimeout: Duration) {
        input.withLock { capture(run, FAILURE_SCREENSHOT, stepId, windowTimeout) }
    }

    /** 撮影して保存し、screenshotTaken を送る。呼び出し側が入力のロックを持っている前提。 */
    private suspend fun capture(run: TestRun, shotName: String, stepId: Long?, windowTimeout: Duration): Screenshot {
        val directory = client.screenshotsDir
        val before = pngs(directory)
        window(windowTimeout).pressKey(KeySym.F2)
        val png = waitForNewPng(directory, before)
        val relative = server.layout.screenshot(run.testId, name, shotName)
        val destination = server.layout.path(relative)
        val (width, height) = runInterruptible(Dispatchers.IO) {
            Files.createDirectories(destination.parent)
            Files.copy(png, destination, StandardCopyOption.REPLACE_EXISTING)
            PngHeader.size(destination)
        }
        server.log("$name: saved $relative (${width}x$height)")
        server.observer.screenshotTaken(run.testId, ScreenshotInfo(name, shotName, relative, width, height), stepId)
        return Screenshot(name, shotName, destination, relative, width, height).also { it.origin = server }
    }

    /** 新しい PNG が現れ、書き込みが終わる（サイズが変わらなくなる）まで待つ。 */
    private suspend fun waitForNewPng(directory: Path, before: Set<Path>): Path {
        val deadline = TimeSource.Monotonic.markNow() + SCREENSHOT_TIMEOUT
        while (deadline.hasNotPassedNow()) {
            val candidate = (pngs(directory) - before).maxOrNull()
            if (candidate != null) {
                val size = runInterruptible(Dispatchers.IO) { candidate.fileSize() }
                delay(SCREENSHOT_STABLE)
                val stable = runInterruptible(Dispatchers.IO) {
                    size > 0 && candidate.fileSize() == size && PngHeader.isPng(PngHeader.readHeader(candidate))
                }
                if (stable) return candidate
            }
            delay(SCREENSHOT_POLL)
        }
        throw InputException("$name: no new screenshot was written after pressing F2")
    }

    /** ディレクトリの PNG。 */
    private suspend fun pngs(directory: Path): Set<Path> = runInterruptible(Dispatchers.IO) {
        if (directory.isDirectory()) directory.listDirectoryEntries("*.png").toSet() else emptySet()
    }

    // --- サーバー側の操作 -------------------------------------------------------------

    /** PlayerCommands の能力。 */
    private fun commands(): PlayerCommands =
        server.entry.capability(PlayerCommands::class) ?: throw UnsupportedCapabilityException(server.entry.type.id, "PlayerCommands")

    /** 指定の位置へテレポートする。 */
    override suspend fun teleport(location: Location) {
        here().executeCalls(commands().teleport(name, location))
    }

    /** 座標を指定してテレポートする。 */
    override suspend fun teleport(x: Double, y: Double, z: Double, yaw: Float?, pitch: Float?, world: Key) {
        teleport(Location(x, y, z, yaw, pitch, world))
    }

    /** ゲームモードを変える。 */
    override suspend fun gamemode(mode: GameMode) {
        here().executeCalls(commands().gamemode(name, mode))
    }

    /** op にする。 */
    override suspend fun op() {
        here().executeCalls(commands().op(name))
    }

    /** op を外す。 */
    override suspend fun deop() {
        here().executeCalls(commands().deop(name))
    }

    /** アイテムを与える。 */
    override suspend fun give(item: Key, count: Int) {
        here().executeCalls(commands().give(name, item, count))
    }

    /** 位置を変えずに向きを変える（サーバー側の回転）。 */
    override suspend fun look(yaw: Float, pitch: Float) {
        here().executeCalls(commands().rotate(name, yaw, pitch))
    }

    /** サーバーから見た状態（エージェント）。 */
    override suspend fun state(): PlayerSnapshot = here().agentAccess.player(name)

    // --- クライアントログの照合 -----------------------------------------------------------

    /** クライアントログの現在の末尾。 */
    override fun mark(): LogMark = log.mark()

    /** \[CHAT\] の行で pattern に一致するものが出るまで待つ（wait_for_log）。 */
    override suspend fun awaitChat(pattern: Regex, timeout: Duration, after: LogMark?): LogMatch {
        val full = chatPattern(pattern)
        return StepRunner.step(server, name, "wait_for_log", full.pattern) { _, _ -> log.await(full, timeout, after) }
    }

    /** Component をプレーンテキストにして \[CHAT\] の行と照合する。 */
    override suspend fun awaitChat(message: Component, timeout: Duration, after: LogMark?): LogMatch = awaitChat(literal(message), timeout, after)

    /** \[CHAT\] の行で pattern に一致するものがあれば LogAssertionError（assert_no_log）。 */
    override fun assertNoChat(pattern: Regex, after: LogMark?) {
        val full = chatPattern(pattern)
        StepRunner.instant(server, name, "assert_no_log", full.pattern) { log.assertAbsent(full, after) }
    }

    /** Component をプレーンテキストにしたチャットの行があれば LogAssertionError。 */
    override fun assertNoChat(message: Component, after: LogMark?) {
        assertNoChat(literal(message), after)
    }

    /** チャットの行に限る正規表現（選択肢を含むパターンでも全体に \[CHAT\] が掛かるよう囲む）。 */
    private fun chatPattern(pattern: Regex): Regex = Regex("""\[CHAT\].*(?:${pattern.pattern})""", pattern.options)

    /** Component のプレーンテキストに一致する正規表現。 */
    private fun literal(message: Component): Regex = Regex(Regex.escape(PlainTextComponentSerializer.plainText().serialize(message)))

    // --- Adventure（§1.9） ------------------------------------------------------------

    /** 種類の AudienceCommands で計画し、送って記録する。 */
    private fun audience(method: String, plan: (AudienceCommands) -> List<CommandCall>) {
        AudienceDispatcher.dispatch(here(), method, plan)
    }

    /** 対応するコマンドが無い操作。Adventure の契約（何もしない）と違い、黙って捨てずに投げる。 */
    private fun unsupported(method: String): Nothing = AudienceDispatcher.unsupported(server, method)

    /** identity() は UUID だけを持つ。 */
    override fun identity(): Identity = Identity.identity(uuid)

    /** NAME / UUID / DISPLAY_NAME / LOCALE。 */
    override fun pointers(): Pointers = pointers

    /** tellraw。 */
    override fun sendMessage(message: Component) {
        audience("sendMessage") { it.message(name, message) }
    }

    /** tellraw。 */
    override fun sendMessage(message: ComponentLike) {
        sendMessage(message.asComponent())
    }

    /** 署名やチャットの種類はチャットのセッションが必要なので送れない。 */
    override fun sendMessage(message: Component, boundChatType: ChatType.Bound): Unit = unsupported("sendMessage(Component, ChatType.Bound)")

    /** 同上。 */
    override fun sendMessage(message: ComponentLike, boundChatType: ChatType.Bound): Unit = unsupported("sendMessage(ComponentLike, ChatType.Bound)")

    /** 同上。 */
    override fun sendMessage(signedMessage: SignedMessage, boundChatType: ChatType.Bound): Unit = unsupported("sendMessage(SignedMessage, ChatType.Bound)")

    /** 同上。 */
    override fun deleteMessage(signedMessage: SignedMessage): Unit = unsupported("deleteMessage(SignedMessage)")

    /** 同上。 */
    override fun deleteMessage(signature: SignedMessage.Signature): Unit = unsupported("deleteMessage(SignedMessage.Signature)")

    /** title actionbar。 */
    override fun sendActionBar(message: Component) {
        audience("sendActionBar") { it.actionBar(name, message) }
    }

    /** title actionbar。 */
    override fun sendActionBar(message: ComponentLike) {
        sendActionBar(message.asComponent())
    }

    /** タブリストのヘッダーはバニラのコマンドが無い。 */
    override fun sendPlayerListHeader(header: Component): Unit = unsupported("sendPlayerListHeader")

    /** 同上。 */
    override fun sendPlayerListHeader(header: ComponentLike): Unit = unsupported("sendPlayerListHeader")

    /** 同上。 */
    override fun sendPlayerListFooter(footer: Component): Unit = unsupported("sendPlayerListFooter")

    /** 同上。 */
    override fun sendPlayerListFooter(footer: ComponentLike): Unit = unsupported("sendPlayerListFooter")

    /** 同上。 */
    override fun sendPlayerListHeaderAndFooter(header: Component, footer: Component): Unit = unsupported("sendPlayerListHeaderAndFooter")

    /** 同上。 */
    override fun sendPlayerListHeaderAndFooter(header: ComponentLike, footer: ComponentLike): Unit = unsupported("sendPlayerListHeaderAndFooter")

    /** times（あれば）→ subtitle → title の順に送る。title が表示のきっかけなので最後にする。 */
    override fun showTitle(title: Title) {
        audience("showTitle") { commands ->
            val times = title.times()?.let { commands.titlePart(name, TitlePart.TIMES, it) }.orEmpty()
            times + commands.titlePart(name, TitlePart.SUBTITLE, title.subtitle()) + commands.titlePart(name, TitlePart.TITLE, title.title())
        }
    }

    /** title times / subtitle / title。 */
    override fun <T : Any> sendTitlePart(part: TitlePart<T>, value: T) {
        audience("sendTitlePart") { it.titlePart(name, part, value) }
    }

    /** title clear。 */
    override fun clearTitle() {
        audience("clearTitle") { it.clearTitle(name) }
    }

    /** title reset。 */
    override fun resetTitle() {
        audience("resetTitle") { it.resetTitle(name) }
    }

    /** bossbar add / set。 */
    override fun showBossBar(bar: BossBar) {
        here().bossBars.show(bar, name)
    }

    /** bossbar set players / remove。 */
    override fun hideBossBar(bar: BossBar) {
        here().bossBars.hide(bar, name)
    }

    /** プレイヤーの位置で鳴らす。 */
    override fun playSound(sound: Sound) {
        audience("playSound") { it.playSound(name, sound, null) }
    }

    /** 座標を指定して鳴らす。 */
    override fun playSound(sound: Sound, x: Double, y: Double, z: Double) {
        audience("playSound") { it.playSound(name, sound, Triple(x, y, z)) }
    }

    /** 自分以外の発音源はコマンドで指定できない。 */
    override fun playSound(sound: Sound, emitter: Sound.Emitter) {
        if (emitter === Sound.Emitter.self()) playSound(sound) else unsupported("playSound(Sound, Sound.Emitter)")
    }

    /** stopsound。 */
    override fun stopSound(sound: Sound) {
        stopSound(sound.asStop())
    }

    /** stopsound。 */
    override fun stopSound(stop: SoundStop) {
        audience("stopSound") { it.stopSound(name, stop) }
    }

    /** 本を開かせるバニラのコマンドは無い。 */
    override fun openBook(book: Book.Builder): Unit = unsupported("openBook")

    /** 同上。 */
    override fun openBook(book: BookLike): Unit = unsupported("openBook")

    /** 同上。 */
    override fun openBook(book: Book): Unit = unsupported("openBook")

    /** リソースパックは設定の段階が必要。 */
    override fun sendResourcePacks(first: ResourcePackInfoLike, vararg others: ResourcePackInfoLike): Unit = unsupported("sendResourcePacks")

    /** 同上。 */
    override fun sendResourcePacks(request: ResourcePackRequestLike): Unit = unsupported("sendResourcePacks")

    /** 同上。 */
    override fun sendResourcePacks(request: ResourcePackRequest): Unit = unsupported("sendResourcePacks")

    /** 同上。 */
    override fun removeResourcePacks(request: ResourcePackRequestLike): Unit = unsupported("removeResourcePacks")

    /** 同上。 */
    override fun removeResourcePacks(request: ResourcePackRequest): Unit = unsupported("removeResourcePacks")

    /** 同上。 */
    override fun removeResourcePacks(first: ResourcePackInfoLike, vararg others: ResourcePackInfoLike): Unit = unsupported("removeResourcePacks")

    /** 同上。 */
    override fun removeResourcePacks(ids: Iterable<UUID>): Unit = unsupported("removeResourcePacks")

    /** 同上。 */
    override fun removeResourcePacks(id: UUID, vararg others: UUID): Unit = unsupported("removeResourcePacks")

    /** 同上。 */
    override fun clearResourcePacks(): Unit = unsupported("clearResourcePacks")

    /** ダイアログはコマンドの計画に渡せない（DialogLike の中身が見えない）。 */
    override fun showDialog(dialog: DialogLike): Unit = unsupported("showDialog")

    /** 同上。 */
    override fun closeDialog(): Unit = unsupported("closeDialog")

    /** 表示用。 */
    override fun toString(): String = "Player($name on ${server.resultId})"

    /**
     * 送った入力の位置。
     *
     * @property server 送ったときに居たサーバー
     * @property ticks 送った直後までに終わっていたクライアントの tick。数えられなければ null
     * @property at 送った時刻
     */
    private class InputMark(val server: ServerInstance, val ticks: Long?, val at: TimeSource.Monotonic.ValueTimeMark)

    /** 生成と定数。 */
    companion object {
        /** キーコードの表（ディスプレイごとにキャッシュし、ディスプレイを起動し直したら読み直す）。 */
        val KEYCODES: KeycodeResolver = KeycodeResolver.xmodmap()

        /** 失敗時の撮影の名前（予約）。 */
        const val FAILURE_SCREENSHOT: String = "failure"

        /** press_key の action。 */
        private const val ACTION_PRESS_KEY = "press_key"

        /** hold_key の action。 */
        private const val ACTION_HOLD_KEY = "hold_key"

        /** mouse_move の action。 */
        private const val ACTION_MOUSE_MOVE = "mouse_move"

        /** click の action。 */
        private const val ACTION_CLICK = "click"

        /** hold_mouse の action。 */
        private const val ACTION_HOLD_MOUSE = "hold_mouse"

        /** scroll の action。 */
        private const val ACTION_SCROLL = "scroll"

        /** ホットバーのスロット 0〜8 を選ぶ数字キー。 */
        private val HOTBAR_KEYS: List<KeySym> = listOf(
            KeySym.DIGIT_1, KeySym.DIGIT_2, KeySym.DIGIT_3, KeySym.DIGIT_4, KeySym.DIGIT_5,
            KeySym.DIGIT_6, KeySym.DIGIT_7, KeySym.DIGIT_8, KeySym.DIGIT_9,
        )

        /** テストの終わりに押したままの入力を離す待ちの上限（xdotool 2 回分）。 */
        private val RELEASE_TIMEOUT: Duration = 30.seconds

        /** 押したままの入力を離せなかったプレイヤーを起動し直す理由。 */
        const val DIRTY_HELD_INPUT_REASON: String = "keys or mouse buttons held by the previous test could not be released"

        /** クライアントの tick を数えられないときに、キーとクリックが処理されるまで待つ時間。 */
        private val INPUT_SETTLE: Duration = 500.milliseconds

        /**
         * 入力の後に数えるクライアントの tick。クライアントは 1 フレームに 1 回入力を読み、最大 10 tick を進める。
         * 入力の直前に始まったフレームの 10 tick と、数え始めに届く途中だった 1 tick の後の tick は、必ず入力を読んだ後のもの。
         */
        private const val INPUT_TICKS = 12

        /** クライアントが入力を処理するまで待つ上限。 */
        private val INPUT_TIMEOUT: Duration = 60.seconds

        /** クライアントの状態を確かめる間隔。 */
        private val SIGNAL_POLL: Duration = 50.milliseconds

        /** クライアントが読み込み画面を閉じるまで待つ上限。クライアント自身は 30 秒で諦めて閉じる。 */
        private val CLIENT_LOAD_TIMEOUT: Duration = 60.seconds

        /** 撮影の待ちの上限。 */
        private val SCREENSHOT_TIMEOUT: Duration = 15.seconds

        /** 撮影の待ちの間隔。 */
        private val SCREENSHOT_POLL: Duration = 250.milliseconds

        /** 書き込みが終わったと見なすまでサイズが変わらない時間。 */
        private val SCREENSHOT_STABLE: Duration = 500.milliseconds

        /** 居場所を確かめる間隔。 */
        private val LOCATION_POLL: Duration = 250.milliseconds

        /** クライアントが読み込みの終わりを知らせないときの、参加の行から読み込み画面が閉じるまでの待ち。待たないと /server の文字が欠けた（26.3 の本物のクライアントで確認）。 */
        private val CLIENT_LOAD: Duration = 3.seconds

        /** クライアントを止めてから、サーバーが退出をログに書くまでの待ちの上限。 */
        private val LEAVE_TIMEOUT: Duration = 60.seconds

        /** テストの前に入口へ戻す待ちの上限。過ぎたらクライアントを起動し直す。 */
        private val RETURN_TIMEOUT: Duration = 20.seconds

        /** クライアントを止める猶予。 */
        private val CLIENT_GRACE: Duration = 10.seconds

        /** Xvfb を止める猶予。 */
        private val DISPLAY_GRACE: Duration = 5.seconds

        /** プレイヤーのクライアントとディスプレイを作る（起動はしない）。 */
        fun create(server: ServerInstance, profile: PlayerProfile, portablemc: Path): PlayerSession {
            val dirs = server.dirs
            val client = ClientProcess(
                player = profile.name,
                version = server.type.minecraftVersion,
                portablemc = portablemc,
                // バージョンやアセットのキャッシュは全プレイヤーで共有し、設定・ログはプレイヤーごとに分ける
                mainDir = dirs.minecraftCache,
                clientDir = dirs.clientDir(profile.name),
                heap = server.definition.clientHeap,
                launchLog = dirs.launchLog(profile.name),
                language = profile.minecraftLanguage,
            )
            return PlayerSession(server, profile, client, VirtualDisplay(dirs.xvfbLog(profile.name)))
        }
    }
}
