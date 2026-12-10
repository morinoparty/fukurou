package party.morino.fukurou.agent;

import com.google.gson.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.util.Base64;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 直列化して送られたブロック（op run）を復元して呼び、戻り値を直列化する。 */
final class RunBlock {
    /** UnsupportedClassVersionError のメッセージの、クラスの版（最初に出るもの）。 */
    private static final Pattern CLASS_VERSION = Pattern.compile("class file version (\\d+)");

    /** クラスファイルの版と Java の版の差（65 = Java 21）。 */
    private static final int CLASS_VERSION_OFFSET = 44;

    private RunBlock() {}

    /**
     * ブロックを復元して呼ぶ。
     *
     * @param block 直列化した Callable
     * @param loader ブロックと捕まえた値のクラスを読むクラスローダー
     * @return {@code {"value":<base64>|null,"unit":<boolean>}}
     * @throws Exception 復元の失敗、またはブロックが投げたもの（{@link #failed} で応答にする）
     */
    static JsonObject run(byte[] block, ClassLoader loader) throws Exception {
        Callable<?> callable;
        try (ObjectInputStream input = new LoaderObjectInputStream(new ByteArrayInputStream(block), loader)) {
            callable = (Callable<?>) input.readObject();
        }
        Object value = callable.call();
        // kotlin.Unit は Serializable ではないので印だけを返す。クラスはブロックのローダーのものなので名前で見分ける
        boolean unit = value != null && value.getClass().getName().equals("kotlin.Unit");
        JsonObject json = new JsonObject();
        json.addProperty("value", value == null || unit ? null : serialize(value));
        json.addProperty("unit", unit);
        return json;
    }

    /** 戻り値を直列化して base64 にする。 */
    private static String serialize(Object value) throws AgentException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
            output.writeObject(value);
        } catch (IOException | RuntimeException e) {
            throw new AgentException(
                    ErrorType.TASK_FAILED,
                    "cannot send the returned " + value.getClass().getName() + " to the test (" + e
                            + "); return only the values the test needs, such as strings, numbers, lists and UUIDs",
                    e);
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    /** ブロックの失敗を task_failed にする。メッセージは投げられたもののまま（テストの側で AssertionError のメッセージになる）。 */
    static AgentException failed(Throwable cause) {
        String message = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getName();
        if (cause instanceof UnsupportedClassVersionError) {
            Matcher version = CLASS_VERSION.matcher(message);
            String needed = version.find() ? "Java " + (Integer.parseInt(version.group(1)) - CLASS_VERSION_OFFSET) : "a newer Java";
            message = "the test classes are compiled for " + needed + ", but the server runs on Java " + Runtime.version().feature()
                    + "; set fukurou.serverJava=current (" + message + ")";
        }
        return new AgentException(ErrorType.TASK_FAILED, message, cause);
    }

    /** クラスを loader で引く ObjectInputStream。 */
    private static final class LoaderObjectInputStream extends ObjectInputStream {
        private final ClassLoader loader;

        LoaderObjectInputStream(InputStream input, ClassLoader loader) throws IOException {
            super(input);
            this.loader = loader;
        }

        @Override
        protected Class<?> resolveClass(ObjectStreamClass type) throws IOException, ClassNotFoundException {
            try {
                return Class.forName(type.getName(), false, loader);
            } catch (ClassNotFoundException e) {
                // プリミティブの Class（int など）
                return super.resolveClass(type);
            }
        }
    }
}
