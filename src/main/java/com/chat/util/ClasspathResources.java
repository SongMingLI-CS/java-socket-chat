package com.chat.util;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * classpath 资源枚举工具（ClasspathResources）。
 *
 * <p>同时支持两种部署形态，解决了原 {@code MessageRouter} 只能扫描
 * 「目录形式 classpath」、打包成可执行 jar 后一个处理器都注册不上的问题：</p>
 *
 * <ul>
 *     <li><b>file 协议</b>（IDE / {@code mvn exec} 运行）：递归遍历目录；</li>
 *     <li><b>jar 协议</b>（{@code java -jar} 运行）：遍历 jar 内条目。</li>
 * </ul>
 *
 * <p>本类只做「列出资源名」这一件事，不理解业务语义，因此可被
 * 数据库迁移脚本扫描、注解路由扫描等场景复用。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public final class ClasspathResources {

    private ClasspathResources() {
    }

    /**
     * 列出 classpath 下某个目录（或包路径）中的全部资源名。
     *
     * <p>返回的是相对 classpath 根的路径，使用 {@code /} 分隔，例如
     * {@code db/migration/V1__baseline.sql}。子目录中的资源<b>不会</b>被包含，
     * 需要递归时请调用 {@link #listRecursively(String, String)}。</p>
     *
     * @param directory 目录名，如 {@code db/migration} 或 {@code com/chat/server/handler}
     * @return 资源名列表（去重，顺序不保证）
     */
    public static List<String> list(String directory) {
        return listRecursively(directory, null);
    }

    /**
     * 递归列出 classpath 下某个目录中的全部资源名。
     *
     * @param directory 目录名
     * @param suffix    只保留以该后缀结尾的资源（{@code null} 表示不过滤，如 {@code ".class"}、{@code ".sql"}）
     * @return 资源名列表（去重）
     */
    public static List<String> listRecursively(String directory, String suffix) {
        Set<String> result = new LinkedHashSet<>();
        String normalized = normalize(directory);
        ClassLoader loader = classLoader();
        try {
            Enumeration<URL> resources = loader.getResources(normalized);
            while (resources.hasMoreElements()) {
                URL url = resources.nextElement();
                if ("file".equals(url.getProtocol())) {
                    collectFromDirectory(url, normalized, suffix, result);
                } else if ("jar".equals(url.getProtocol())) {
                    collectFromJar(url, normalized, suffix, result);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("枚举 classpath 目录失败: " + directory, e);
        }
        List<String> list = new ArrayList<>(result);
        Collections.sort(list);
        return list;
    }

    /**
     * 递归列出 classpath 下某个目录中的全部 {@code .class} 文件所对应的全限定类名。
     *
     * @param packageName 包名，如 {@code com.chat.server.handler}
     * @return 全限定类名列表（不含 {@code .class} 后缀）
     */
    public static List<String> listClassNames(String packageName) {
        String path = normalize(packageName);
        List<String> classFiles = listRecursively(path, ".class");
        List<String> names = new ArrayList<>(classFiles.size());
        for (String file : classFiles) {
            String name = file.substring(0, file.length() - ".class".length()).replace('/', '.');
            names.add(name);
        }
        return names;
    }

    /* ==================== 内部实现 ==================== */

    private static void collectFromDirectory(URL url, String normalizedDir, String suffix, Set<String> out)
            throws IOException {
        Path root = Paths.get(toLocalPath(url.getFile()));
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile).forEach(file -> {
                String relative = root.relativize(file).toString().replace(File.separatorChar, '/');
                String full = normalizedDir.isEmpty() ? relative : normalizedDir + "/" + relative;
                if (matches(full, suffix)) {
                    out.add(full);
                }
            });
        }
    }

    /**
     * 把 {@link URL#getFile()} 的返回值转换为当前平台可用的本地路径。
     *
     * <p><b>为什么需要这一步？</b>在 Windows 上 {@code file:} URL 形如
     * {@code /D:/project/target/classes/pkg}，开头多出一个斜杠；
     * 直接交给 {@link Paths#get(String)} 会抛出
     * {@code InvalidPathException: Illegal char <:> at index 3}。
     * 该问题会让「扫描迁移脚本」与「扫描注解处理器」在 Windows 上双双失败，
     * 表现为服务启动即报错——属于典型的「只在某一平台炸」的缺陷。</p>
     *
     * @param urlFile URL 的文件部分
     * @return 本地文件系统路径
     */
    private static String toLocalPath(String urlFile) throws IOException {
        String decoded = URLDecoder.decode(urlFile, StandardCharsets.UTF_8.name());
        // Windows 盘符形式 /D:/path → D:/path
        if (decoded.length() > 3
                && decoded.charAt(0) == '/'
                && Character.isLetter(decoded.charAt(1))
                && decoded.charAt(2) == ':') {
            decoded = decoded.substring(1);
        }
        if (decoded.indexOf('\u0000') >= 0) {
            throw new IOException("非法路径（含空字符）: " + urlFile);
        }
        return decoded;
    }

    private static void collectFromJar(URL url, String normalizedDir, String suffix, Set<String> out)
            throws IOException {
        JarURLConnection connection = (JarURLConnection) url.openConnection();
        connection.setUseCaches(false);
        try (JarFile jarFile = connection.getJarFile()) {
            Enumeration<JarEntry> entries = jarFile.entries();
            String prefix = normalizedDir.isEmpty() ? "" : normalizedDir + "/";
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (!name.startsWith(prefix)) {
                    continue;
                }
                if (matches(name, suffix)) {
                    out.add(name);
                }
            }
        }
    }

    private static boolean matches(String name, String suffix) {
        return suffix == null || name.endsWith(suffix);
    }

    private static String normalize(String directory) {
        if (directory == null) {
            return "";
        }
        String value = directory.trim().replace('.', '/').replace('\\', '/');
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private static ClassLoader classLoader() {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        return loader != null ? loader : ClasspathResources.class.getClassLoader();
    }
}
