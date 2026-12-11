package party.morino.fukurou.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** op run のブロックの実行とクラスの探し方（v3 ネットワーク設計 §6）。 */
class RunBlockTest {
    /** 直列化できる Callable。 */
    interface Block extends Callable<Object>, Serializable {}

    /** クラスローダーを確かめるためのクラス。 */
    static final class Sample {}

    private static byte[] serialize(Object value) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
            output.writeObject(value);
        }
        return bytes.toByteArray();
    }

    private static JsonObject run(Block block) throws Exception {
        return RunBlock.run(serialize(block), RunBlockTest.class.getClassLoader());
    }

    @Test
    @DisplayName("calls the block with its captured values and serializes the result")
    void returnsValue() throws Exception {
        List<String> names = List.of("a", "b");
        JsonObject result = run(() -> names.size() + 1);
        byte[] value = Base64.getDecoder().decode(result.get("value").getAsString());
        assertEquals(3, new ObjectInputStream(new ByteArrayInputStream(value)).readObject());
        assertFalse(result.get("unit").getAsBoolean());
        assertTrue(run(() -> null).get("value").isJsonNull());
    }

    @Test
    @DisplayName("a result that is not Serializable is task_failed with advice")
    void unserializableResult() {
        AgentException failure = assertThrows(AgentException.class, () -> run(Sample::new));
        assertEquals(ErrorType.TASK_FAILED, failure.type);
        assertTrue(failure.getMessage().contains("return only the values the test needs"), failure.getMessage());
    }

    @Test
    @DisplayName("an assertion keeps its message and is marked; other exceptions are not")
    void failures() {
        AgentException assertion = RunBlock.failed(new AssertionError("expected 1"));
        assertEquals("expected 1", assertion.getMessage());
        assertTrue(error(assertion).get("assertion").getAsBoolean());
        assertFalse(error(RunBlock.failed(new IllegalStateException("boom"))).get("assertion").getAsBoolean());
        assertFalse(error(AgentException.badRequest("x")).get("assertion").getAsBoolean());
    }

    @Test
    @DisplayName("classes too new for the server's Java point at fukurou.serverJava")
    void classVersion() {
        String message = RunBlock.failed(new UnsupportedClassVersionError(
                        "a/B has been compiled by a more recent version of the Java Runtime (class file version 65.0), "
                                + "this version of the Java Runtime only recognizes class file versions up to 61.0"))
                .getMessage();
        assertTrue(message.startsWith("the test classes are compiled for Java 21, but the server runs on Java "), message);
        assertTrue(message.contains("fukurou.serverJava=current"), message);
    }

    @Test
    @DisplayName("classes come from the server, then the plugins, then the test classpath")
    void loaderOrder() throws Exception {
        URL classes = RunBlockTest.class.getProtectionDomain().getCodeSource().getLocation();
        List<String> classpath = List.of(new File(classes.toURI()).getPath());
        ClassLoader empty = ClassLoader.getPlatformClassLoader();
        String name = Sample.class.getName();
        try (URLClassLoader plugin = new URLClassLoader(new URL[] {classes}, empty);
                CodeLoader all = new CodeLoader(classpath, List.of(empty, plugin), RunBlockTest.class.getClassLoader());
                CodeLoader noServer = new CodeLoader(classpath, List.of(empty, plugin), empty);
                CodeLoader onlyClasspath = new CodeLoader(classpath, List.of(empty), empty)) {
            assertSame(Sample.class, all.loadClass(name));
            assertSame(plugin.loadClass(name), noServer.loadClass(name));
            assertSame(onlyClasspath, onlyClasspath.loadClass(name).getClassLoader());
            assertNotSame(Sample.class, onlyClasspath.loadClass(name));
            assertThrows(ClassNotFoundException.class, () -> onlyClasspath.loadClass("no.such.Type"));
        }
    }

    private static JsonObject error(AgentException failure) {
        return JsonParser.parseString(Protocol.error(1L, failure)).getAsJsonObject().getAsJsonObject("error");
    }
}
