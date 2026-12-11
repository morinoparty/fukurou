package party.morino.fukurou.agent;

import java.io.File;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;

/**
 * run のブロックのクラスを読むクラスローダー。サーバー（Bukkit・Adventure など）→ プラグイン → テストのクラスパスの順に探す。
 *
 * <p>プラグインのクラスはサーバーで動いているものと同一になり、サーバーとプラグインに無いもの（テストのクラス・JUnit など）だけを
 * テストのクラスパスから読む。
 */
final class CodeLoader extends URLClassLoader {
    private final List<ClassLoader> plugins;

    /**
     * @param classpath テストの JVM のクラスパス（ディレクトリと jar の絶対パス）
     * @param plugins 先に探すプラグインのクラスローダー
     * @param server サーバーのクラスローダー
     */
    CodeLoader(List<String> classpath, List<ClassLoader> plugins, ClassLoader server) {
        super("fukurou-run", urls(classpath), server);
        this.plugins = plugins;
        // Gradle のテストの JVM と同じく、テストのクラスの assert を有効にする
        setDefaultAssertionStatus(true);
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        for (ClassLoader plugin : plugins) {
            try {
                return plugin.loadClass(name);
            } catch (ClassNotFoundException e) {
                // 次を探す
            }
        }
        return super.findClass(name);
    }

    private static URL[] urls(List<String> classpath) {
        URL[] urls = new URL[classpath.size()];
        for (int i = 0; i < urls.length; i++) {
            try {
                // ディレクトリなら末尾に / が付く（URLClassLoader はそれでディレクトリと見分ける）
                urls[i] = new File(classpath.get(i)).toURI().toURL();
            } catch (MalformedURLException e) {
                throw new IllegalArgumentException("invalid classpath entry: " + classpath.get(i), e);
            }
        }
        return urls;
    }
}
