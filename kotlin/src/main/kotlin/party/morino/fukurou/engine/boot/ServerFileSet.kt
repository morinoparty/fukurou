package party.morino.fukurou.engine.boot

import party.morino.fukurou.error.SetupException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively
import kotlin.io.path.deleteRecursively
import kotlin.io.path.isDirectory

/** 起動前にサーバーのディレクトリへ置くファイル（ServerSpec.serverFiles と ServerSpec.file）。 */
internal object ServerFileSet {
    /**
     * ディレクトリ（宣言順）→ ファイル（宣言順）の順に重ねて target に作り直す。後のものが勝つ。
     *
     * @return provision に渡すディレクトリ。何も宣言していなければ null
     */
    @OptIn(ExperimentalPathApi::class)
    fun write(target: Path, directories: List<Path>, files: List<Pair<String, String>>): Path? {
        // 重ねるものが無ければ、写さずにそのまま渡す
        if (files.isEmpty() && directories.size <= 1) return directories.firstOrNull()
        if (Files.exists(target)) target.deleteRecursively()
        Files.createDirectories(target)
        for (directory in directories) {
            if (!directory.isDirectory()) throw SetupException("server files directory $directory does not exist")
            // リンクは中身を写す。リンクのまま残すと、下の書き込みがリンク先（利用者のファイル）を書き換える
            directory.copyToRecursively(target, followLinks = true, overwrite = true)
        }
        for ((path, content) in files) {
            val file = target.resolve(path)
            Files.createDirectories(file.parent)
            Files.writeString(file, content)
        }
        return target
    }

    /** path がサーバーのディレクトリの中の相対パスであることを確かめる。 */
    fun checkPath(path: String) {
        val parsed = try {
            Path.of(path)
        } catch (error: InvalidPathException) {
            throw SetupException("invalid server file path '$path': ${error.message}", error)
        }
        if (path.isBlank() || parsed.isAbsolute || parsed.any { it.toString() == ".." }) {
            throw SetupException("server file path '$path' must be relative to the server directory and must not contain '..'")
        }
    }
}
