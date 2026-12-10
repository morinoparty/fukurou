package party.morino.fukurou.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PluginDescriptorTest {
    @Test
    @DisplayName("the version has no leading v, because Paper prints one in front of it")
    void versionWithoutPrefix() throws Exception {
        // リリースのビルドは VERSION=v3.0.0 で動く。既定の dev では常に通るので、直すときは VERSION を付けて動かす
        try (InputStream file = getClass().getResourceAsStream("/plugin.yml")) {
            assertNotNull(file);
            String descriptor = new String(file.readAllBytes(), StandardCharsets.UTF_8);
            assertFalse(descriptor.matches("(?s).*\\nversion: *[\"']?v\\d.*"), descriptor);
        }
    }
}
