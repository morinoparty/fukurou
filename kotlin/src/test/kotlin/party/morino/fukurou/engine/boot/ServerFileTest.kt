package party.morino.fukurou.engine.boot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import party.morino.fukurou.error.SetupException
import party.morino.fukurou.server.ServerSpec
import party.morino.fukurou.server.paper.Paper
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class ServerFileTest {
    @TempDir
    lateinit var temp: Path

    private val target: Path get() = temp.resolve("server-files")

    private fun directory(name: String, vararg files: Pair<String, String>): Path {
        val root = temp.resolve(name).createDirectories()
        for ((path, text) in files) root.resolve(path).also { it.parent.createDirectories() }.writeText(text)
        return root
    }

    @Test
    @DisplayName("Files are laid over the directories and the later one wins")
    fun order() {
        val first = directory("a", "x.yml" to "a", "y.yml" to "a", "z.yml" to "a")
        val second = directory("b", "y.yml" to "b", "z.yml" to "b")
        val merged = ServerFileSet.write(
            target,
            listOf(first, second),
            listOf("z.yml" to "old", "z.yml" to "file", "plugins/P/config.yml" to "port: 1\n"),
        )!!
        assertEquals(listOf("a", "b", "file"), listOf("x.yml", "y.yml", "z.yml").map { merged.resolve(it).readText() })
        assertEquals("port: 1\n", merged.resolve("plugins/P/config.yml").readText())
        // 元のディレクトリは変えない
        assertEquals("b", second.resolve("z.yml").readText())
    }

    @Test
    @DisplayName("Every session writes the files again without leftovers")
    fun rewritten() {
        ServerFileSet.write(target, emptyList(), listOf("old.yml" to "old"))
        target.resolve("old.yml").writeText("changed")
        val merged = ServerFileSet.write(target, emptyList(), listOf("new.yml" to "new"))!!
        assertFalse(merged.resolve("old.yml").exists())
        assertEquals("new", merged.resolve("new.yml").readText())
    }

    @Test
    @DisplayName("Without files, a single directory is passed on as it is")
    fun unchanged() {
        val only = directory("a", "x.yml" to "a")
        assertEquals(only, ServerFileSet.write(target, listOf(only), emptyList()))
        assertNull(ServerFileSet.write(target, emptyList(), emptyList()))
        assertFalse(target.exists())
    }

    @Test
    @DisplayName("A file never writes through a symbolic link of a directory")
    fun symbolicLink() {
        val original = directory("repo", "config.yml" to "mine").resolve("config.yml")
        val linked = directory("a")
        linked.resolve("config.yml").createSymbolicLinkPointingTo(original)
        val merged = ServerFileSet.write(target, listOf(linked), listOf("config.yml" to "test"))!!
        assertEquals("test", merged.resolve("config.yml").readText())
        assertEquals("mine", original.readText())
        assertFalse(Files.isSymbolicLink(merged.resolve("config.yml")))
    }

    @Test
    @DisplayName("Absolute paths, '..' and a missing directory are SetupException")
    fun rejected() {
        val spec = ServerSpec(Paper("1.21.11"))
        for (path in listOf("", "/etc/passwd", "../x", "plugins/../../x")) {
            assertThrows<SetupException>(path) { spec.file(path, "") }
        }
        spec.file("plugins/a..b/config.yml", "")
        assertThrows<SetupException> { ServerFileSet.write(target, listOf(temp.resolve("none")), listOf("a" to "")) }
    }
}
