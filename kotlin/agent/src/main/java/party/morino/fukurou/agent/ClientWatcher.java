package party.morino.fukurou.agent;

import com.google.gson.JsonObject;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

/**
 * クライアントが読み込み画面を閉じたことと、終えた tick の数を、届いたパケットから覚える。見るだけで何も変えない。
 *
 * <p>Paper の PlayerClientLoadedWorldEvent と ClientTickEndEvent は使わない。前者はサーバーが 60 tick で諦めたときにも起き、
 * その後に本物のパケットが届いても起きない（遅いクライアントでは合図にならない）。後者はメインスレッドで処理されるので、
 * サーバーが詰まると、前に届いていた tick を後のものと数えてしまう。
 */
final class ClientWatcher implements Listener {
    private static final String PACKETS = "net.minecraft.network.protocol.game.";

    private final Plugin plugin;

    /** 読み込み画面を閉じたクライアントが 1 回送るパケット（1.21.4 から）。無い版では null。 */
    private final Class<?> loadedPacket;

    /** クライアントが tick の終わりごとに送るパケット（1.21.2 から）。無い版では null。 */
    private final Class<?> tickPacket;

    private final Map<String, Signals> players = new ConcurrentHashMap<>();

    ClientWatcher(Plugin plugin) {
        this.plugin = plugin;
        this.loadedPacket = packet("ServerboundPlayerLoadedPacket");
        this.tickPacket = packet("ServerboundClientTickEndPacket");
    }

    /** op client の result。数えられない版か、プレイヤーが居なければ空。 */
    JsonObject signals(String name) {
        Signals signals = players.get(name);
        return signals == null ? new JsonObject() : signals.toJson();
    }

    /** クライアントが最初のチャンクを受け取る（＝ 読み込みを終えられる）より前に呼ばれる。 */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        if (loadedPacket == null || tickPacket == null) return;
        Player player = event.getPlayer();
        Signals signals = new Signals(loadedPacket, tickPacket);
        try {
            channel(player).pipeline().addBefore("packet_handler", "fukurou_agent", signals);
            players.put(player.getName(), signals);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // サーバーの中の形が変わった版。fukurou は決まった時間の待ちに戻る
            players.remove(player.getName());
            plugin.getLogger().log(Level.WARNING, "cannot watch the client of " + player.getName() + "; fukurou waits a fixed time instead", e);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        players.remove(event.getPlayer().getName());
    }

    /** CraftPlayer → ServerPlayer → ServerGamePacketListenerImpl → Connection → Channel。 */
    private static Channel channel(Player player) throws ReflectiveOperationException {
        Object handle = player.getClass().getMethod("getHandle").invoke(player);
        return (Channel) field(field(field(handle, "connection"), "connection"), "channel");
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (!field.getName().equals(name)) continue;
                field.setAccessible(true);
                return field.get(target);
            }
        }
        throw new NoSuchFieldException(target.getClass().getName() + "." + name);
    }

    private static Class<?> packet(String name) {
        try {
            return Class.forName(PACKETS + name, false, Bukkit.getServer().getClass().getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    /** 1 回の参加で届いたもの。接続のスレッドが書き、エージェントのワーカーが読む。 */
    static final class Signals extends ChannelInboundHandlerAdapter {
        private final Class<?> loadedPacket;
        private final Class<?> tickPacket;
        private final AtomicLong ticks = new AtomicLong();
        private volatile boolean loaded;

        Signals(Class<?> loadedPacket, Class<?> tickPacket) {
            this.loadedPacket = loadedPacket;
            this.tickPacket = tickPacket;
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object message) throws Exception {
            if (tickPacket.isInstance(message)) {
                ticks.incrementAndGet();
            } else if (loadedPacket.isInstance(message)) {
                loaded = true;
            }
            super.channelRead(context, message);
        }

        JsonObject toJson() {
            JsonObject json = new JsonObject();
            json.addProperty("loaded", loaded);
            json.addProperty("ticks", ticks.get());
            return json;
        }
    }
}
