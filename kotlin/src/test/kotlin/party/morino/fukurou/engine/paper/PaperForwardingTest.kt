package party.morino.fukurou.engine.paper

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import party.morino.fukurou.error.SetupException

class PaperForwardingTest {
    private val section = "proxies:\n  velocity:\n    enabled: true\n    online-mode: false\n    secret: s3cret\n"

    @Test
    @DisplayName("writes only the proxies section when there is no file")
    fun noFile() {
        assertEquals(section, PaperForwarding.merge(null, "s3cret"))
    }

    @Test
    @DisplayName("appends to a file without proxies, also when its last line has no newline")
    fun append() {
        assertEquals("messages:\n  use-display-name: true\n$section", PaperForwarding.merge("messages:\n  use-display-name: true", "s3cret"))
        // 入れ子の proxies: は別の項目
        assertTrue(PaperForwarding.merge("other:\n  proxies: 1\n", "s3cret").endsWith(section))
    }

    @Test
    @DisplayName("refuses a file that already configures proxies")
    fun conflict() {
        val error = assertThrows<SetupException> { PaperForwarding.merge("a: 1\nproxies:\n  velocity: {}\n", "s3cret") }
        assertTrue("config/paper-global.yml" in error.message.orEmpty(), error.message)
    }
}
