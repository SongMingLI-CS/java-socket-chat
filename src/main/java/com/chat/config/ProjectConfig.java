package com.chat.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * 全局配置中心（ProjectConfig）。
 *
 * <p>统一收敛所有可配置项（数据库连接、端口、限流、安全策略、日志级别），
 * 取代此前散落在源码中的硬编码常量。查找优先级从高到低：</p>
 *
 * <ol>
 *     <li><b>JVM 系统属性</b>：{@code -Dchat.db.password=xxx}，便于容器/CI 注入；</li>
 *     <li><b>环境变量</b>：{@code CHAT_DB_PASSWORD}（键名大写，{@code .} 换成 {@code _}）；</li>
 *     <li><b>本地配置文件</b>：{@code config/chat.properties}（可用 {@code -Dchat.config=} 覆盖）；</li>
 *     <li><b>内置默认值</b>：代码中给出的安全默认。</li>
 * </ol>
 *
 * <p><b>安全约定：</b>数据库口令等敏感项<b>不再</b>允许以字面量形式出现在源码中。
 * 若既未通过系统属性/环境变量提供，也未在本地配置文件中提供，则
 * {@link #requirePassword()} 会抛出带有明确指引的异常，而不是静默使用弱口令。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public final class ProjectConfig {

    private static final Logger LOGGER = Logger.getLogger(ProjectConfig.class.getName());

    /** 默认配置文件名。 */
    private static final String DEFAULT_CONFIG_FILE = "config/chat.properties";

    /** 兼容旧命名的配置文件（同样会被加载）。 */
    private static final String LEGACY_CONFIG_FILE = "config/db.properties";

    /** 配置文件内容（优先级最低）。 */
    private static final Properties FILE_PROPS = new Properties();

    /** 记录每个键的来源，便于启动时打印诊断信息。 */
    private static final Map<String, String> SOURCES = new LinkedHashMap<>();

    static {
        if (!Boolean.getBoolean("chat.config.disableFiles")) {
            loadFromFile(System.getProperty("chat.config"));
            loadFromFile(System.getenv("CHAT_CONFIG_PATH"));
            loadFromFile(DEFAULT_CONFIG_FILE);
            loadFromFile(LEGACY_CONFIG_FILE);
        }
    }

    private ProjectConfig() {
    }

    /**
     * 从指定路径加载 properties 文件（存在才加载）。
     *
     * @param path 文件路径，可为 {@code null}
     */
    private static void loadFromFile(String path) {
        if (path == null || path.trim().isEmpty()) {
            return;
        }
        Path file = Paths.get(path);
        if (!Files.isRegularFile(file)) {
            return;
        }
        try (Reader reader = new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8)) {
            Properties props = new Properties();
            props.load(reader);
            for (String name : props.stringPropertyNames()) {
                if (!FILE_PROPS.containsKey(name)) {
                    FILE_PROPS.setProperty(name, props.getProperty(name));
                    SOURCES.put(name, "file:" + path);
                }
            }
            LOGGER.info("已加载配置文件: " + file.toAbsolutePath());
        } catch (IOException e) {
            LOGGER.warning("配置文件加载失败: " + path + " -> " + e.getMessage());
        }
    }

    /**
     * 从 classpath 加载配置（打包运行时使用，如内置 {@code chat.properties}）。
     *
     * @param resource classpath 资源名
     */
    public static void loadFromClasspath(String resource) {
        if (resource == null || resource.trim().isEmpty()) {
            return;
        }
        try (InputStream in = ProjectConfig.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                return;
            }
            Properties props = new Properties();
            props.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            for (String name : props.stringPropertyNames()) {
                if (!FILE_PROPS.containsKey(name)) {
                    FILE_PROPS.setProperty(name, props.getProperty(name));
                    SOURCES.put(name, "classpath:" + resource);
                }
            }
            LOGGER.info("已加载 classpath 配置: " + resource);
        } catch (IOException e) {
            LOGGER.warning("classpath 配置加载失败: " + resource + " -> " + e.getMessage());
        }
    }

    /**
     * 读取配置项，不存在时返回 {@code null}。
     *
     * @param key 配置键，如 {@code chat.db.url}
     * @return 配置值或 {@code null}
     */
    public static String get(String key) {
        String value = System.getProperty(key);
        if (isPresent(value)) {
            return value.trim();
        }
        value = System.getenv(toEnvKey(key));
        if (isPresent(value)) {
            return value.trim();
        }
        value = FILE_PROPS.getProperty(key);
        if (isPresent(value)) {
            return value.trim();
        }
        return null;
    }

    /**
     * 读取配置项，缺失时返回默认值。
     *
     * @param key          配置键
     * @param defaultValue 默认值
     * @return 配置值或默认值
     */
    public static String get(String key, String defaultValue) {
        String value = get(key);
        return value == null ? defaultValue : value;
    }

    /**
     * 读取整型配置。
     *
     * @param key          配置键
     * @param defaultValue 缺失或非法时的默认值
     * @return 整型配置值
     */
    public static int getInt(String key, int defaultValue) {
        String value = get(key);
        if (value == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            LOGGER.warning("配置项 " + key + " 不是合法整数，使用默认值 " + defaultValue);
            return defaultValue;
        }
    }

    /**
     * 读取布尔配置。
     *
     * @param key          配置键
     * @param defaultValue 缺失时的默认值
     * @return 布尔配置值
     */
    public static boolean getBoolean(String key, boolean defaultValue) {
        String value = get(key);
        if (value == null) return defaultValue;
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        // A typo in verifyOnly must never turn a non-writing start into a migration.
        throw new IllegalArgumentException("invalid boolean setting " + key);
    }

    /**
     * 读取字符串数组配置（英文逗号分隔，自动去空白与空项）。
     *
     * @param key 配置键
     * @return 非空的字符串列表（可能为空列表）
     */
    public static List<String> getList(String key) {
        List<String> result = new ArrayList<>();
        String value = get(key);
        if (value == null) {
            return result;
        }
        for (String part : value.split(",")) {
            String item = part.trim();
            if (!item.isEmpty()) {
                result.add(item);
            }
        }
        return result;
    }

    /**
     * 将配置键转换为环境变量名：{@code chat.db.password} → {@code CHAT_DB_PASSWORD}。
     *
     * @param key 配置键
     * @return 环境变量名
     */
    public static String toEnvKey(String key) {
        return key.toUpperCase(java.util.Locale.ROOT).replace('.', '_').replace('-', '_');
    }

    private static boolean isPresent(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /* ==================== 便捷访问器 ==================== */

    /** Reject ambiguous endpoints and switches before a serving process touches a database. */
    public static void validateServer() {
        getBoolean("chat.db.verifyOnly", false);
        getBoolean("chat.maintenance.archiveEnabled", false);
        if (!friendsOnly() && allowedOrigins().stream().anyMatch(origin -> origin.startsWith("https://")))
            throw new IllegalArgumentException("legacy policy requires a local-only origin");
        if (trustedProxy()) {
            if (allowedOrigins().stream().anyMatch(v -> !v.startsWith("https://"))
                    || getBoolean("chat.server.socket.enabled", true)
                    || !get("chat.security.proxySecret", "").matches("[A-Za-z0-9_-]{43,128}"))
                throw new IllegalArgumentException("trusted proxy requires HTTPS-only origins, disabled TCP and a private credential");
        } else if (get("chat.security.proxySecret") != null) {
            throw new IllegalArgumentException("proxy credential without enabled proxy");
        }
        int archiveInterval = Integer.parseInt(get("chat.maintenance.archiveIntervalSeconds", "3600"));
        if (archiveInterval < 5 || archiveInterval > 86400)
            throw new IllegalArgumentException("invalid archive interval");
        getBoolean("chat.server.stopOnEof", false);
        java.util.Set<Integer> used = new java.util.HashSet<>();
        requirePort("chat.server.ws.port", 18089, used);
        if (httpServerEnabled()) requirePort("chat.server.http.port", 8090, used);
        if (getBoolean("chat.server.socket.enabled", true)) requirePort("chat.server.socket.port", 18088, used);
        if (get("chat.security.allowedOrigins") != null && getList("chat.security.allowedOrigins").isEmpty())
            throw new IllegalArgumentException("empty origin list");
        for (String value : allowedOrigins()) {
            java.net.URI uri = java.net.URI.create(value);
            // Browsers use an exact origin: no path, wildcards, user info, query or fragment.
            if (uri.getHost() == null || uri.getRawUserInfo() != null || !uri.getRawPath().isEmpty()
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || uri.getPort() == 0 || uri.getPort() > 65535
                    || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())
                    && ("localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost()))))
                throw new IllegalArgumentException("invalid origin");
        }
        int minimum = getInt("chat.security.passwordMinLength", 6);
        if (minimum < 1 || minimum > 64) throw new IllegalArgumentException("invalid registration minimum");
    }

    private static void requirePort(String setting, int fallback, java.util.Set<Integer> used) {
        int port = Integer.parseInt(get(setting, Integer.toString(fallback)));
        if (port < 1 || port > 65535 || !used.add(port)) throw new IllegalArgumentException("invalid or duplicate port");
    }

    public static boolean trustedProxy() {
        return getBoolean("chat.security.trustedProxy", false);
    }

    /** Strict by default. An old, isolated local demonstration can explicitly opt out. */
    public static boolean friendsOnly() {
        return getBoolean("chat.security.friendsOnly", true);
    }

    /** @return JDBC 连接串 */
    public static String dbUrl() {
        return get("chat.db.url",
                "jdbc:mysql://localhost:3306/chat_system?useUnicode=true&characterEncoding=utf8"
                        + "&useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true");
    }

    /** @return 数据库用户名 */
    public static String dbUser() {
        return get("chat.db.user", "root");
    }

    /**
     * 获取数据库口令（可能为 {@code null}）。
     *
     * @return 口令，未配置时返回 {@code null}
     */
    public static String dbPasswordOrNull() {
        return get("chat.db.password");
    }

    /**
     * 获取数据库口令；未配置时抛出带修复指引的异常。
     *
     * @return 数据库口令
     * @throws IllegalStateException 未配置口令时抛出
     */
    public static String requirePassword() {
        String password = dbPasswordOrNull();
        if (password == null) {
            throw new IllegalStateException(
                    "未配置数据库口令。请任选一种方式提供：\n"
                            + "  1) 复制 config/chat.properties.example 为 config/chat.properties 并填写 chat.db.password\n"
                            + "  2) 设置环境变量 CHAT_DB_PASSWORD");
        }
        return password;
    }

    /** @return 连接池最大连接数 */
    public static int dbPoolMaxSize() {
        return Math.max(1, getInt("chat.db.pool.maxSize", 10));
    }

    /** @return 借连接最长等待毫秒数 */
    public static long dbPoolBorrowTimeoutMs() {
        return Math.max(100L, getInt("chat.db.pool.borrowTimeoutMs", 5000));
    }

    /** @return Socket 协议监听端口 */
    public static int socketPort() {
        return getInt("chat.server.socket.port", 18088);
    }

    /** @return WebSocket 监听端口 */
    public static int webSocketPort() {
        return getInt("chat.server.ws.port", 18089);
    }

    /** @return 内置静态资源服务端口 */
    public static int httpPort() {
        return getInt("chat.server.http.port", 8090);
    }

    /** @return 前端资源根目录 */
    public static String webRoot() {
        return get("chat.server.web.root", "web");
    }

    /** @return 是否启用内置静态资源服务 */
    public static boolean httpServerEnabled() {
        return getBoolean("chat.server.http.enabled", true);
    }

    /** @return Socket 读空闲超时秒数（10–3600 秒） */
    public static int socketReadTimeoutSeconds() {
        return Math.min(3600, Math.max(10, getInt("chat.server.socket.readTimeoutSeconds", 120)));
    }

    /** @return 心跳间隔秒数 */
    public static int heartbeatIntervalSeconds() {
        return Math.max(5, getInt("chat.server.heartbeatIntervalSeconds", 25));
    }

    /** @return 限流窗口内最大消息数 */
    public static int rateLimitMaxMessages() {
        return Math.max(1, getInt("chat.server.rateLimit.maxMessagesPerWindow", 60));
    }

    /** @return 限流窗口秒数 */
    public static int rateLimitWindowSeconds() {
        return Math.max(1, getInt("chat.server.rateLimit.windowSeconds", 10));
    }

    /** @return 登录令牌有效期（小时） */
    public static int tokenTtlHours() {
        return Math.max(1, getInt("chat.security.tokenTtlHours", 168));
    }

    /** @return 允许的 WebSocket Origin 白名单（未配置时仅允许本机 HTTP 入口） */
    public static List<String> allowedOrigins() {
        List<String> configured = getList("chat.security.allowedOrigins");
        if (configured.isEmpty()) return List.of("http://localhost:" + httpPort(), "http://127.0.0.1:" + httpPort());
        return configured;
    }

    /** @return 密码最小长度 */
    public static int passwordMinLength() {
        return Math.max(1, getInt("chat.security.passwordMinLength", 6));
    }

    /** @return 日志级别名称 */
    public static String logLevel() {
        return get("chat.log.level", "INFO");
    }

    /**
     * 生成配置来源诊断信息（启动时打印，便于排查「为什么读到的不是我要的值」）。
     * 敏感值自动脱敏。
     *
     * @return 多行文本
     */
    public static String describe() {
        StringBuilder sb = new StringBuilder("配置来源：\n");
        if (SOURCES.isEmpty()) {
            sb.append("  (未发现配置文件，以下若为环境变量/系统属性则单独列出)\n");
        }
        for (Map.Entry<String, String> entry : SOURCES.entrySet()) {
            sb.append("  ").append(entry.getKey())
                    .append(" = ").append(mask(entry.getKey(), get(entry.getKey())))
                    .append("  [").append(entry.getValue()).append("]\n");
        }
        for (String key : new String[]{"chat.db.url", "chat.db.user", "chat.db.password"}) {
            String envKey = toEnvKey(key);
            if (System.getenv(envKey) != null) {
                sb.append("  ").append(key).append(" = ").append(mask(key, get(key)))
                        .append("  [env:").append(envKey).append("]\n");
            }
            if (System.getProperty(key) != null) {
                sb.append("  ").append(key).append(" = ").append(mask(key, get(key)))
                        .append("  [sysprop]\n");
            }
        }
        return sb.toString();
    }

    /**
     * 对敏感键做脱敏处理，保证日志中不出现明文口令。
     *
     * @param key   配置键
     * @param value 原始值
     * @return 可安全打印的文本
     */
    public static String mask(String key, String value) {
        if (value == null) {
            return "(未设置)";
        }
        if (key != null) key = key.toLowerCase(java.util.Locale.ROOT);
        boolean sensitive = key != null && (key.contains("password") || key.contains("url") || key.contains("db.user") || key.contains("secret")
                || key.contains("token") || key.contains("key"));
        if (!sensitive) {
            return value;
        }
        return value.isEmpty() ? "(空)" : "******(" + value.length() + " chars)";
    }
}
