package com.chat.db;

import com.chat.util.ClasspathResources;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 版本化数据库迁移器（SchemaMigrator）。
 *
 * <p>取代「让使用者手动去 MySQL 里粘贴 {@code schema.sql}」的做法：启动时自动
 * 比对 {@code schema_version} 表与 classpath 下 {@code db/migration/V*.sql}
 * 脚本，把尚未应用的脚本按版本号升序执行，并在同一事务内写入版本记录。</p>
 *
 * <h2>设计要点</h2>
 * <ul>
 *     <li><b>只前进不后退</b>：已记录的版本永不重复执行，脚本本身全部写成
 *         {@code CREATE TABLE IF NOT EXISTS} 等幂等形式；</li>
 *     <li><b>校验和防篡改</b>：脚本的 SHA-256 存入 {@code schema_version.checksum}，
 *         内容被改动而版本号未变时会明确报错；历史遗留行（checksum 为
 *         {@code NULL}）按约定跳过校验，保证向后兼容；</li>
 *     <li><b>库不存在时自动创建</b>：连接串指定的库若尚未创建，会先连接到
 *         服务器级 URL 执行 {@code CREATE DATABASE IF NOT EXISTS}；</li>
 *     <li><b>失败即回滚</b>：单个脚本的语句在一个事务里执行，任一句失败则整个
 *         脚本回滚，不会留下半截结构。</li>
 * </ul>
 *
 * <p><b>绝不</b>删除表、删除列或清空数据：迁移器的职责是补齐结构，
 * 破坏性变更必须由人工评审后以显式脚本形式提交。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
public final class SchemaMigrator {

    private static final Logger LOGGER = Logger.getLogger(SchemaMigrator.class.getName());

    /** 迁移脚本所在 classpath 目录。 */
    public static final String MIGRATION_DIR = "db/migration";

    /** 版本记录表名。 */
    private static final String VERSION_TABLE = "schema_version";

    /** 迁移脚本文件名模式：{@code V1__初始化.sql}。 */
    private static final Pattern FILE_PATTERN = Pattern.compile("^V(\\d+)__(.+)\\.sql$", Pattern.CASE_INSENSITIVE);

    private SchemaMigrator() {
    }

    /**
     * 启动入口：确保数据库与版本表存在，然后应用所有未执行的迁移。
     *
     * @return 本次实际执行的迁移脚本数量
     * @throws SQLException 数据库不可用或迁移失败时抛出
     */
    public static int bootstrapAndMigrate() throws SQLException {
        ensureDatabaseExists();
        try (Connection conn = ConnectionPool.getInstance().getConnection()) {
            ensureVersionTable(conn);
            return applyPending(conn, loadMigrations());
        }
    }

    /**
     * 查询当前数据库已应用到的最新版本号。
     *
     * @return 最新版本号；无记录时返回 {@code 0}
     * @throws SQLException 数据库访问失败时抛出
     */
    public static int currentVersion() throws SQLException {
        try (Connection conn = ConnectionPool.getInstance().getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COALESCE(MAX(version), 0) AS v FROM " + VERSION_TABLE);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt("v") : 0;
        }
    }

    /**
     * 从 classpath 装载全部迁移脚本，按版本号升序返回。
     *
     * @return 迁移脚本列表
     */
    public static List<Migration> loadMigrations() {
        List<Migration> migrations = new ArrayList<>();
        for (String resource : ClasspathResources.listRecursively(MIGRATION_DIR, ".sql")) {
            String fileName = resource.substring(resource.lastIndexOf('/') + 1);
            Matcher matcher = FILE_PATTERN.matcher(fileName);
            if (!matcher.matches()) {
                LOGGER.fine("跳过不符合命名规范的迁移脚本: " + resource);
                continue;
            }
            int version = Integer.parseInt(matcher.group(1));
            String sql = readResource(resource);
            migrations.add(new Migration(version, matcher.group(2), resource, sql, sha256(sql)));
        }
        migrations.sort(Comparator.comparingInt(m -> m.version));
        return migrations;
    }

    /**
     * 读取 classpath 文本资源（UTF-8）。
     *
     * @param resource classpath 资源路径
     * @return 文本内容
     */
    private static String readResource(String resource) {
        try (InputStream in = SchemaMigrator.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("迁移脚本不存在: " + resource);
            }
            StringBuilder sb = new StringBuilder();
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                char[] buffer = new char[4096];
                int read;
                while ((read = reader.read(buffer)) != -1) {
                    sb.append(buffer, 0, read);
                }
            }
            return sb.toString();
        } catch (IOException e) {
            throw new IllegalStateException("读取迁移脚本失败: " + resource, e);
        }
    }

    /**
     * 计算文本的 SHA-256 十六进制摘要。
     *
     * @param text 文本
     * @return 64 位十六进制摘要
     */
    public static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
        }
    }

    /* ==================== 建库与版本表 ==================== */

    /**
     * 若连接串中指定的数据库尚不存在，则先创建它。
     *
     * <p>实现方式：把 JDBC URL 的库名部分去掉得到「服务器级 URL」，
     * 以该 URL 连接后执行 {@code CREATE DATABASE IF NOT EXISTS}。</p>
     *
     * @throws SQLException 连接或建库失败时抛出
     */
    static void ensureDatabaseExists() throws SQLException {
        String url = com.chat.config.ProjectConfig.dbUrl();
        String database = databaseName(url);
        if (database == null) {
            return;
        }
        String serverUrl = serverUrl(url);
        try (Connection conn = java.sql.DriverManager.getConnection(
                serverUrl, com.chat.config.ProjectConfig.dbUser(),
                com.chat.config.ProjectConfig.requirePassword());
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("CREATE DATABASE IF NOT EXISTS `" + database
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        } catch (SQLException e) {
            LOGGER.fine("自动建库跳过（可能是权限不足或库已存在）: " + e.getMessage());
        }
    }

    /**
     * 从 JDBC URL 中解析出库名。
     *
     * @param url 形如 {@code jdbc:mysql://host:3306/db?params}
     * @return 库名；无法解析时返回 {@code null}
     */
    static String databaseName(String url) {
        if (url == null) {
            return null;
        }
        String rest = url;
        int index = rest.indexOf("//");
        if (index >= 0) {
            rest = rest.substring(index + 2);
        }
        int slash = rest.indexOf('/');
        if (slash < 0) {
            return null;
        }
        String tail = rest.substring(slash + 1);
        int question = tail.indexOf('?');
        if (question >= 0) {
            tail = tail.substring(0, question);
        }
        tail = tail.trim();
        return tail.isEmpty() ? null : tail;
    }

    /**
     * 由 JDBC URL 推导出服务器级 URL（去掉库名）。
     *
     * @param url 业务 URL
     * @return 服务器级 URL
     */
    static String serverUrl(String url) {
        int slash = url.indexOf("//");
        String prefix = slash >= 0 ? url.substring(0, slash + 2) : "jdbc:mysql://";
        String rest = slash >= 0 ? url.substring(slash + 2) : url;
        int dbSlash = rest.indexOf('/');
        String hostPort = dbSlash >= 0 ? rest.substring(0, dbSlash) : rest;
        int question = hostPort.indexOf('?');
        if (question >= 0) {
            hostPort = hostPort.substring(0, question);
        }
        return prefix + hostPort + "/?useUnicode=true&characterEncoding=utf8&useSSL=false"
                + "&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true";
    }

    /**
     * 确保版本记录表存在。
     *
     * @param conn 数据库连接
     * @throws SQLException 建表失败时抛出
     */
    static void ensureVersionTable(Connection conn) throws SQLException {
        String ddl = "CREATE TABLE IF NOT EXISTS " + VERSION_TABLE + " ("
                + "version INT NOT NULL COMMENT '迁移版本号',"
                + "description VARCHAR(255) NOT NULL COMMENT '迁移描述',"
                + "checksum VARCHAR(64) DEFAULT NULL COMMENT '迁移脚本 SHA-256（旧行留空则跳过校验）',"
                + "applied_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '应用时间',"
                + "PRIMARY KEY (version)"
                + ") ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci"
                + " COMMENT = '数据库结构迁移版本表'";
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(ddl);
        }
    }

    /* ==================== 迁移执行 ==================== */

    /**
     * 依序执行尚未应用的迁移脚本。
     *
     * @param conn       数据库连接
     * @param migrations 已按版本升序排列的脚本
     * @return 实际执行的脚本数量
     * @throws SQLException 执行失败或校验不通过时抛出
     */
    static int applyPending(Connection conn, List<Migration> migrations) throws SQLException {
        List<Migration> pending = new ArrayList<>();
        for (Migration migration : migrations) {
            String appliedChecksum = appliedChecksum(conn, migration.getVersion());
            if (appliedChecksum != null) {
                // 历史遗留行 checksum 为 NULL：跳过校验，保证老库可平滑接入
                if (!appliedChecksum.isEmpty() && !appliedChecksum.equals(migration.getChecksum())) {
                    throw new SQLException("迁移脚本内容与已应用版本不一致（版本 " + migration.getVersion()
                            + "，" + migration.getResource() + "）。请勿修改已发布的迁移脚本，"
                            + "如需变更请新增更高版本号的脚本。");
                }
                continue;
            }
            pending.add(migration);
        }
        if (pending.isEmpty()) {
            LOGGER.info("数据库结构已是最新，无需迁移（共 " + migrations.size() + " 个脚本）");
            return 0;
        }
        int applied = 0;
        for (Migration migration : pending) {
            applyOne(conn, migration);
            applied++;
        }
        LOGGER.info("数据库迁移完成，本次应用 " + applied + " 个脚本");
        return applied;
    }

    /**
     * 查询某个版本是否已应用。
     *
     * @param conn    数据库连接
     * @param version 版本号
     * @return 未应用返回 {@code null}；已应用返回其 checksum（空串表示历史遗留行）
     * @throws SQLException 查询失败时抛出
     */
    private static String appliedChecksum(Connection conn, int version) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT checksum FROM " + VERSION_TABLE + " WHERE version = ?")) {
            ps.setInt(1, version);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String checksum = rs.getString("checksum");
                return checksum == null ? "" : checksum;
            }
        }
    }

    /**
     * 执行单个迁移脚本并记录版本（同一事务，失败整体回滚）。
     *
     * @param conn      数据库连接
     * @param migration 迁移脚本
     * @throws SQLException 执行失败时抛出
     */
    private static void applyOne(Connection conn, Migration migration) throws SQLException {
        boolean originalAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            try (Statement stmt = conn.createStatement()) {
                for (String sql : splitSql(migration.getSql())) {
                    stmt.execute(sql);
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO " + VERSION_TABLE + " (version, description, checksum) VALUES (?, ?, ?)")) {
                ps.setInt(1, migration.getVersion());
                ps.setString(2, migration.getDescription());
                ps.setString(3, migration.getChecksum());
                ps.executeUpdate();
            }
            conn.commit();
            LOGGER.info("已应用迁移 V" + migration.getVersion() + "__" + migration.getDescription());
        } catch (SQLException e) {
            conn.rollback();
            throw new SQLException("迁移脚本执行失败: " + migration.getResource() + " -> " + e.getMessage(), e);
        } finally {
            conn.setAutoCommit(originalAutoCommit);
        }
    }

    /* ==================== SQL 切分 ==================== */

    /**
     * 把脚本切成一条条可独立执行的 SQL 语句。
     *
     * <p>以分号作为语句边界，同时正确跳过以下上下文中的分号：单引号字符串、
     * 双引号与反引号标识符、{@code --} 与 {@code #} 行注释、块注释。
     * 迁移脚本不使用存储过程/触发器，因此无需处理 {@code DELIMITER}。</p>
     *
     * @param script 脚本内容
     * @return 非空的语句列表（已去除注释与空白）
     */
    public static List<String> splitSql(String script) {
        List<String> statements = new ArrayList<>();
        if (script == null || script.isEmpty()) {
            return statements;
        }
        StringBuilder current = new StringBuilder();
        int length = script.length();
        int index = 0;
        char quote = 0;
        while (index < length) {
            char c = script.charAt(index);
            if (quote != 0) {
                current.append(c);
                if (c == '\\' && quote == '\'' && index + 1 < length) {
                    // 处理字符串内的转义字符
                    current.append(script.charAt(index + 1));
                    index += 2;
                    continue;
                }
                if (c == quote) {
                    quote = 0;
                }
                index++;
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                quote = c;
                current.append(c);
                index++;
                continue;
            }
            if (c == '-' && index + 1 < length && script.charAt(index + 1) == '-') {
                index = skipToLineEnd(script, index);
                continue;
            }
            if (c == '#') {
                index = skipToLineEnd(script, index);
                continue;
            }
            if (c == '/' && index + 1 < length && script.charAt(index + 1) == '*') {
                int end = script.indexOf("*/", index + 2);
                index = end < 0 ? length : end + 2;
                continue;
            }
            if (c == ';') {
                addStatement(statements, current);
                index++;
                continue;
            }
            current.append(c);
            index++;
        }
        addStatement(statements, current);
        return statements;
    }

    /**
     * 跳过一行注释，返回该行行尾之后的位置。
     */
    private static int skipToLineEnd(String script, int from) {
        int newline = script.indexOf('\n', from);
        return newline < 0 ? script.length() : newline + 1;
    }

    /**
     * 把累积的语句去空白后加入结果集（空语句丢弃）。
     */
    private static void addStatement(List<String> statements, StringBuilder buffer) {
        String sql = buffer.toString().trim();
        buffer.setLength(0);
        if (!sql.isEmpty()) {
            statements.add(sql);
        }
    }

    /**
     * 一个迁移脚本的元数据。
     */
    public static final class Migration {

        private final int version;
        private final String description;
        private final String resource;
        private final String sql;
        private final String checksum;

        Migration(int version, String description, String resource, String sql, String checksum) {
            this.version = version;
            this.description = description;
            this.resource = resource;
            this.sql = sql;
            this.checksum = checksum;
        }

        /** @return 版本号 */
        public int getVersion() {
            return version;
        }

        /** @return 迁移描述（取自文件名 {@code __} 之后的部分） */
        public String getDescription() {
            return description;
        }

        /** @return classpath 资源路径 */
        public String getResource() {
            return resource;
        }

        /** @return 脚本内容 */
        public String getSql() {
            return sql;
        }

        /** @return 脚本内容的 SHA-256 */
        public String getChecksum() {
            return checksum;
        }

        @Override
        public String toString() {
            return "V" + version + "__" + description + " (" + resource + ")";
        }
    }
}

