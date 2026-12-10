package party.morino.fukurou.engine.agent

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import party.morino.fukurou.error.ServerTaskException
import party.morino.fukurou.server.ServerBlock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.NotSerializableException
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.ObjectStreamClass
import java.util.Base64

/** `server.run { }` のブロックと戻り値の直列化（op run の block / value）。 */
internal object BlockCodec {
    /** テストの JVM のクラスパス（絶対パス。無いものは除く）。エージェントはここからテストのクラスを読む。 */
    val classpath: List<String> by lazy {
        System.getProperty("java.class.path").split(File.pathSeparator)
            .filter { it.isNotEmpty() }
            .map { File(it).absoluteFile }
            .filter { it.exists() }
            .map { it.path }
    }

    /**
     * ブロックを直列化して base64 にする。
     *
     * @throws IllegalArgumentException 捕まえた値（テストクラスの this を含む）を直列化できない
     */
    fun encode(block: ServerBlock<*>): String {
        val bytes = ByteArrayOutputStream()
        try {
            ObjectOutputStream(bytes).use { it.writeObject(block) }
        } catch (error: IOException) {
            val what = if (error is NotSerializableException) "${error.message} is not Serializable" else error.toString()
            throw IllegalArgumentException(
                "the block in ${writtenIn(block)} cannot be sent to the server: it uses a value from outside that cannot be serialized ($what). " +
                    "Copy what the block needs into a local val first (for example val name = alice.name); " +
                    "using a property or method of the test class captures the test class itself",
                error,
            )
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray())
    }

    /**
     * run の result を戻り値にする。
     *
     * @param loader 戻り値のクラスを引くクラスローダー（ブロックのもの）
     * @throws ServerTaskException 戻り値のクラスをテストの JVM で読めない
     */
    fun decode(result: JsonElement, loader: ClassLoader): Any? {
        val fields = result as? JsonObject
        if ((fields?.get("unit") as? JsonPrimitive)?.content == "true") return Unit
        val value = fields?.get("value")?.takeUnless { it is JsonNull } as? JsonPrimitive ?: return null
        val bytes = ByteArrayInputStream(Base64.getDecoder().decode(value.content))
        return try {
            LoaderObjectInputStream(bytes, loader).use { it.readObject() }
        } catch (error: Exception) {
            throw unreadable(error)
        } catch (error: LinkageError) {
            throw unreadable(error)
        }
    }

    /** ブロックを書いたクラスの単純名。ラムダには名前が無いので、ラムダのクラス名の前半（書いたクラス）から取る。 */
    fun writtenIn(block: ServerBlock<*>): String {
        val type = block.javaClass
        val writer = Class.forName(type.name.substringBefore("\$\$Lambda"), false, type.classLoader)
        // suspend のラムダ（eventually など）の中に書いたブロックは、そのラムダのクラスが書いたクラスになるので外側をたどる
        return generateSequence(writer) { it.enclosingClass }.first { !it.isAnonymousClass && !it.isLocalClass }.simpleName
    }

    private fun unreadable(error: Throwable): ServerTaskException = ServerTaskException(
        AgentAccess.OP_RUN,
        error.javaClass.name,
        "the value returned by the block cannot be read in the test JVM (${error.message}); " +
            "return only the values the test needs, such as strings, numbers, lists and UUIDs",
        null,
        error,
    )

    /** クラスを loader で引く ObjectInputStream。 */
    private class LoaderObjectInputStream(input: ByteArrayInputStream, private val loader: ClassLoader) : ObjectInputStream(input) {
        override fun resolveClass(type: ObjectStreamClass): Class<*> = try {
            Class.forName(type.name, false, loader)
        } catch (_: ClassNotFoundException) {
            // プリミティブの Class（int など）
            super.resolveClass(type)
        }
    }
}
