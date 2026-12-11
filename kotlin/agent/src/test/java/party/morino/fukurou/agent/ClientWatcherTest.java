package party.morino.fukurou.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.gson.JsonParser;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ClientWatcherTest {
    @Test
    @DisplayName("counts the client's ticks, remembers that it loaded, and passes every packet on")
    void countsPackets() {
        // String を読み込みの終わり、Integer を tick の終わりのパケットに見立てる
        ClientWatcher.Signals signals = new ClientWatcher.Signals(String.class, Integer.class);
        EmbeddedChannel channel = new EmbeddedChannel(signals);
        channel.writeInbound(1, 2L);
        assertEquals(JsonParser.parseString("{\"loaded\":false,\"ticks\":1}"), signals.toJson());
        channel.writeInbound("loaded", 3);
        assertEquals(JsonParser.parseString("{\"loaded\":true,\"ticks\":2}"), signals.toJson());
        assertEquals(java.util.List.of(1, 2L, "loaded", 3), java.util.List.copyOf(channel.inboundMessages()));
    }
}
