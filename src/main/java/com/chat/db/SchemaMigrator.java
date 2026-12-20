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

import com.chat.config.ProjectConfig;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.Map;
import java.util.HashMap;

/** MySQL DDL may commit independently. Validate metadata before recording each step. */
public final class SchemaMigrator {

    private static final Logger LOGGER = Logger.getLogger(SchemaMigrator.class.getName());

    /** 迁移脚本所在 classpath 目录。 */
    public static final String MIGRATION_DIR = "db/migration";

    /** 版本记录表名。 */
    private static final String VERSION_TABLE = "schema_version";

    /** 迁移脚本文件名模式：{@code V1__初始化.sql}。 */
    private static final Pattern FILE_PATTERN = Pattern.compile("^V(\\d+)__(.+)\\.sql$", Pattern.CASE_INSENSITIVE);

    /** Messages contain only fixed diagnostic labels, manifest versions and expected schema identifiers. */
    public static final class CheckFailure extends SQLException {
        private static final long serialVersionUID = 1L;
        private CheckFailure(String reason) { super(reason); }
        private CheckFailure(String reason, SQLException cause) { super(reason, cause); }
    }

    private SchemaMigrator() {
    }

    private static final List<Integer> VERSIONS = Arrays.asList(1, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18);

    public static int bootstrapAndMigrate() throws SQLException {
        return migrate(false);
    }

    public static int migrate(boolean verifyOnly) throws SQLException {
        return migrate(verifyOnly, false);
    }

    public static int migrate(boolean verifyOnly, boolean auditData) throws SQLException {
        List<Migration> scripts = loadMigrations();
        List<Integer> versions = new ArrayList<>();
        for (Migration script : scripts) versions.add(script.version);
        if (!versions.equals(VERSIONS)) throw new CheckFailure("migration set mismatch");
        // Dedicated physical connection releases its named lock even when DDL implicitly commits.
        try (Connection conn = open(ProjectConfig.dbUrl())) {
            String lock = "chat:" + sha256(conn.getCatalog()).substring(0, 48);
            if (!"1".equals(Store.scalar(conn, "SELECT GET_LOCK(?,5)", lock)))
                throw new CheckFailure("another migration is in progress");
            try {
                if (!verifyOnly) ensureVersionTable(conn);
                verifyManifest(conn, scripts, verifyOnly);
                int count = verifyOnly ? 0 : applyPending(conn, scripts);
                verifyManifest(conn, scripts, true);
                if (auditData) verifyData(conn);
                return count;
            } finally {
                Store.scalar(conn, "SELECT RELEASE_LOCK(?)", lock);
            }
        }
    }

    private static Connection open(String url) throws SQLException {
        java.util.Properties p = new java.util.Properties();
        p.setProperty("user", ProjectConfig.dbUser());
        p.setProperty("password", ProjectConfig.requirePassword());
        p.setProperty("connectTimeout", "5000");
        p.setProperty("socketTimeout", "60000");
        return DriverManager.getConnection(url, p);
    }

    private static void verifyManifest(Connection c, List<Migration> scripts, boolean complete) throws SQLException {
        int index = 0;
        try (Statement st = c.createStatement();
             ResultSet r = st.executeQuery("SELECT version,checksum FROM schema_version ORDER BY version")) {
            while (r.next()) {
                if (index >= scripts.size() || r.getInt(1) != scripts.get(index).version)
                    throw new CheckFailure("unknown or noncontiguous migration history");
                Migration script = scripts.get(index++);
                String checksum = r.getString(2);
                // Git on Windows may use CRLF. Only the two byte-exact line-ending variants are accepted.
                String lf = script.sql.replace("\r\n", "\n");
                if (!sha256(lf).equals(checksum) && !sha256(lf.replace("\n", "\r\n")).equals(checksum))
                    throw new CheckFailure("unverified migration V" + script.version);
            }
        }
        if (complete && index != scripts.size()) throw new CheckFailure("pending migration");
        if (index != 0) {
            int version = scripts.get(index - 1).version;
            checkShape(c, version);
            if (version >= 12) checkSequence(c);
        }
    }

    // Explicit maintenance check. All queries share one view of hot and archived rows.
    // Avoid a full-table scan on each normal application start.
    private static void verifyData(Connection c) throws SQLException {
        c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        c.setReadOnly(true);
        c.setAutoCommit(false);
        try {
            if (Store.scalar(c, "SELECT 1 FROM messages h JOIN messages_archive a USING(msg_id) LIMIT 1") != null)
                throw new CheckFailure("hot and archive overlap");
            for (String table : List.of("messages", "messages_archive")) {
                String sql = "SELECT 1 FROM " + table + " m LEFT JOIN message_request r ON r.msg_id=m.msg_id "
                        + "WHERE (m.client_msg_id IS NOT NULL AND r.msg_id IS NULL) OR "
                        + "(r.msg_id IS NOT NULL AND (m.client_msg_id IS NULL OR BINARY m.from_id<>BINARY r.from_id "
                        + "OR BINARY m.client_msg_id<>r.client_key OR BINARY m.to_id<>BINARY r.to_id "
                        + "OR BINARY m.msg_type<>BINARY r.msg_type OR m.send_time<>r.saved_at)) LIMIT 1";
                if (Store.scalar(c, sql) != null) throw new CheckFailure("message receipt mismatch " + table);
            }
            if (Store.scalar(c, "SELECT 1 FROM message_request r LEFT JOIN messages h USING(msg_id) "
                    + "LEFT JOIN messages_archive a USING(msg_id) "
                    + "WHERE h.msg_id IS NULL AND a.msg_id IS NULL LIMIT 1") != null)
                throw new CheckFailure("orphan message receipt");
            if (Store.scalar(c, "SELECT 1 FROM friends f LEFT JOIN friends other ON f.user_id=other.friend_id "
                    + "AND f.friend_id=other.user_id WHERE other.user_id IS NULL OR f.user_id=f.friend_id LIMIT 1") != null)
                throw new CheckFailure("unpaired friend relation");
            if (Store.scalar(c, "SELECT 1 FROM chat_groups g LEFT JOIN group_members m ON m.group_id=g.group_id "
                    + "AND m.qq_id=g.owner_id WHERE m.qq_id IS NULL LIMIT 1") != null)
                throw new CheckFailure("missing group owner membership");
            if (Store.scalar(c, "SELECT 1 FROM group_read gr LEFT JOIN group_members gm USING(group_id,qq_id) "
                    + "WHERE gm.qq_id IS NULL LIMIT 1") != null)
                throw new CheckFailure("orphan read cursor");
            if (Store.scalar(c, "SELECT 1 FROM group_read gr LEFT JOIN messages h ON h.msg_id=gr.last_msg_id "
                    + "LEFT JOIN messages_archive a ON a.msg_id=gr.last_msg_id WHERE gr.last_msg_id<>0 AND "
                    + "(COALESCE(h.msg_type,a.msg_type,'')<>'GROUP_CHAT' OR "
                    + "COALESCE(h.to_id,a.to_id,'')<>CAST(gr.group_id AS CHAR CHARACTER SET utf8mb4) "
                    + "COLLATE utf8mb4_unicode_ci) LIMIT 1") != null)
                throw new CheckFailure("invalid group read position");
            if (Store.scalar(c, "SELECT 1 FROM group_creation gc LEFT JOIN chat_groups g ON g.group_id=gc.group_id "
                    + "WHERE g.group_id IS NULL OR gc.owner_id<>g.owner_id LIMIT 1") != null)
                throw new CheckFailure("invalid group creation receipt");
            checkMemberships(c);
        } finally {
            c.rollback();
            c.setAutoCommit(true);
            c.setReadOnly(false);
        }
    }

    // Explicit offline audit. A missing receipt must not silently widen a membership window.
    private static void checkMemberships(Connection c) throws SQLException {
        if (Store.scalar(c, "SELECT 1 FROM group_members m LEFT JOIN group_changes x ON x.change_id=m.membership_id "
                + "WHERE m.visible_after_msg_id<0 OR m.membership_id<0 "
                + "OR (m.membership_id=0 AND m.visible_after_msg_id<>0) "
                + "OR (m.membership_id<>0 AND (x.change_id IS NULL OR x.action<>'invite' OR x.target_id<>m.qq_id "
                + "OR x.group_id<>m.group_id OR x.boundary_id<>m.visible_after_msg_id)) LIMIT 1") != null)
            throw new CheckFailure("inconsistent membership window");
        // One ordered traversal per group. Gaps in AUTO_INCREMENT are legal after a rollback.
        if (Store.scalar(c, "WITH ordered AS (SELECT x.*,LAG(change_id,1,0) OVER w AS previous_id,"
                + "LAG(boundary_id,1,0) OVER w AS previous_boundary FROM group_changes x "
                + "WINDOW w AS (PARTITION BY group_id ORDER BY change_id)) "
                + "SELECT 1 FROM ordered x LEFT JOIN chat_groups g USING(group_id) "
                + "LEFT JOIN messages h ON h.msg_id=x.boundary_id LEFT JOIN messages_archive a ON a.msg_id=x.boundary_id "
                + "WHERE g.group_id IS NULL OR x.target_id=g.owner_id OR x.action NOT IN ('invite','remove','leave') "
                + "OR x.actor_id<>IF(x.action='leave',x.target_id,g.owner_id) OR x.boundary_id<0 "
                + "OR x.prior_revision<>x.previous_id OR x.boundary_id<x.previous_boundary "
                + "OR (x.boundary_id<>0 AND (COALESCE(h.msg_type,a.msg_type,'')<>'GROUP_CHAT' OR "
                + "COALESCE(h.to_id,a.to_id,'')<>CAST(x.group_id AS CHAR CHARACTER SET utf8mb4) "
                + "COLLATE utf8mb4_unicode_ci)) LIMIT 1") != null)
            throw new CheckFailure("invalid membership receipt");
        if (Store.scalar(c, "WITH cycles AS (SELECT x.*,LEAD(action) OVER "
                + "(PARTITION BY group_id,target_id ORDER BY change_id) AS next_action FROM group_changes x) "
                + "SELECT 1 FROM cycles x LEFT JOIN group_members m "
                + "ON m.group_id=x.group_id AND m.qq_id=x.target_id WHERE "
                + "((x.action='invite')=(x.next_action='invite')) OR (x.next_action IS NULL AND "
                + "((x.action='invite' AND (m.membership_id IS NULL OR m.membership_id<>x.change_id)) OR "
                + "(x.action<>'invite' AND m.qq_id IS NOT NULL))) LIMIT 1") != null)
            throw new CheckFailure("membership does not match latest change");
        if (Store.scalar(c, "SELECT 1 FROM group_read r JOIN group_members m USING(group_id,qq_id) "
                + "WHERE r.last_msg_id<>0 AND r.last_msg_id<=m.visible_after_msg_id LIMIT 1") != null)
            throw new CheckFailure("read position predates membership");
    }

    private static void checkSequence(Connection c) throws SQLException {
        // MySQL caches statistics per session for up to a day by default.
        try (Statement statement = c.createStatement()) {
            statement.execute("SET SESSION information_schema_stats_expiry=0");
        }
        // A fresh, never-written InnoDB table may report a null counter. Validate
        // the column separately, then compare only when there are archived IDs.
        if (Store.scalar(c, "SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() "
                + "AND table_name='messages' AND column_name='msg_id' AND extra LIKE '%auto_increment%'") == null
                || Store.scalar(c, "SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() "
                + "AND table_name='messages' AND COALESCE(auto_increment,1) <= "
                + "(SELECT MAX(msg_id) FROM messages_archive)") != null)
            throw new CheckFailure("check restored message sequence");
    }

    private static void checkShape(Connection c, int version) throws SQLException {
        Map<String,String> types = new HashMap<>();
        try (Statement st = c.createStatement();
             ResultSet r = st.executeQuery("SELECT table_name,column_name,data_type,character_maximum_length "
                     + "FROM information_schema.columns WHERE table_schema=DATABASE()")) {
            while (r.next()) {
                String type = r.getString(3);
                if (type.equals("varchar") || type.equals("binary") || type.equals("varbinary")) type += r.getString(4);
                types.put(r.getString(1) + "." + r.getString(2), type);
            }
        }
        require(types, "users.qq_id", "varchar20");
        require(types, "users.password", "varchar100");
        require(types, "users.nickname", "varchar50");
        require(types, "users.avatar_url", "varchar255");
        require(types, "users.signature", "varchar255");
        require(types, "users.status", "tinyint");
        require(types, "friends.user_id", "varchar20");
        require(types, "friends.friend_id", "varchar20");
        requireIndex(c, "users", "PRIMARY", "qq_id");
        requireUnique(c, "friends", "uk_user_friend", "user_id,friend_id");
        if (version >= 5) {
            require(types, "messages.msg_id", "bigint");
            require(types, "messages.client_msg_id", "varchar64");
            require(types, "messages.content", "text");
        }
        if (version >= 6) {
            for (String table : List.of("messages", "messages_archive")) {
                require(types, table + ".msg_id", "bigint");
                require(types, table + ".from_id", "varchar20");
                require(types, table + ".to_id", "varchar20");
                require(types, table + ".msg_type", "varchar32");
                require(types, table + ".content", "text");
                require(types, table + ".client_msg_id", "varchar64");
                require(types, table + ".send_time", "datetime");
                require(types, table + ".is_read", "tinyint");
                requireIndex(c, table, "PRIMARY", "msg_id");
            }
        }
        if (version >= 7) {
            require(types, "friend_requests.status", "tinyint");
            require(types, "friend_requests.id", "bigint");
            require(types, "friend_requests.from_id", "varchar20");
            require(types, "friend_requests.to_id", "varchar20");
            require(types, "friend_requests.created_at", "datetime");
            require(types, "friend_requests.updated_at", "datetime");
            requireIndex(c, "friend_requests", "PRIMARY", "id");
        }
        if (version >= 8) require(types, "conv_state.peer_id", "varchar20");
        if (version >= 9) {
            require(types, "group_members.group_id", "bigint");
            require(types, "chat_groups.name", "varchar50");
            require(types, "chat_groups.owner_id", "varchar20");
            require(types, "chat_groups.group_id", "bigint");
            require(types, "chat_groups.created_at", "datetime");
            require(types, "group_members.qq_id", "varchar20");
            require(types, "group_members.joined_at", "datetime");
            requireIndex(c, "chat_groups", "PRIMARY", "group_id");
            requireIndex(c, "group_members", "PRIMARY", "group_id,qq_id");
        }
        if (version >= 10) require(types, "user_tokens.qq_id", "varchar20");
        if (version >= 11) {
            require(types, "login_sessions.digest", "binary32");
            require(types, "login_sessions.expire_at", "datetime");
            require(types, "login_sessions.qq_id", "varchar20");
            require(types, "conversation_pref.is_group", "tinyint");
            require(types, "conversation_pref.user_id", "varchar20");
            require(types, "conversation_pref.peer_id", "varchar20");
            require(types, "conversation_pref.pinned", "tinyint");
            require(types, "conversation_pref.hidden", "tinyint");
            require(types, "group_creation.owner_id", "varchar20");
            require(types, "group_creation.request_name", "varchar50");
            require(types, "group_creation.invited", "text");
            require(types, "group_creation.group_id", "bigint");
            requireUnique(c, "group_creation", "group_id", "group_id");
            require(types, "conversation_pref.muted", "tinyint");
            require(types, "group_read.last_msg_id", "bigint");
            require(types, "group_creation.request_key", "varbinary256");
            requireIndex(c, "conversation_pref", "PRIMARY", "user_id,is_group,peer_id");
            requireIndex(c, "group_read", "PRIMARY", "group_id,qq_id");
            requireIndex(c, "login_sessions", "PRIMARY", "digest");
            requireIndex(c, "group_creation", "PRIMARY", "owner_id,request_key");
        }
        if (version >= 12) {
            require(types, "message_request.client_key", "varbinary256");
            require(types, "message_request.from_id", "varchar20");
            require(types, "message_request.msg_type", "varchar32");
            require(types, "message_request.to_id", "varchar20");
            require(types, "message_request.msg_id", "bigint");
            require(types, "message_request.saved_at", "datetime");
            require(types, "message_request.format_version", "smallint");
            require(types, "conversation_guard.conversation_key", "varbinary64");
            requireIndex(c, "message_request", "PRIMARY", "from_id,client_key");
            requireUnique(c, "message_request", "msg_id", "msg_id");
            requireIndex(c, "conversation_guard", "PRIMARY", "conversation_key");
        }
        if (version >= 13) checkNewIndexes(c);
        if (version >= 14) require(types, "friend_requests.note", "varchar120");
        if (version >= 15) {
            for (String column : List.of("change_id","group_id","prior_revision","boundary_id"))
                require(types, "group_changes." + column, "bigint");
            require(types, "group_changes.actor_id", "varchar20");
            require(types, "group_changes.target_id", "varchar20");
            require(types, "group_changes.action", "varchar12");
            require(types, "group_changes.request_key", "varbinary256");
            require(types, "group_changes.changed_at", "datetime");
            requireIndex(c, "group_changes", "PRIMARY", "change_id");
            requireUnique(c, "group_changes", "uk_change_request", "actor_id,request_key");
            requireIndex(c, "group_changes", "idx_change_revision", "group_id,change_id");
            requireIndex(c, "group_changes", "idx_change_target", "group_id,target_id,change_id");
            if (!"9".equals(Store.scalar(c, "SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE() AND table_name='group_changes' AND is_nullable='NO' "
                    + "AND (column_name<>'change_id' OR extra='auto_increment')")))
                throw new CheckFailure("invalid membership receipt columns");
        }
        if (version >= 16) {
            requireIndex(c, "messages_archive", "idx_arch_receiver", "to_id,msg_id");
            require(types, "group_members.visible_after_msg_id", "bigint");
            require(types, "group_members.membership_id", "bigint");
            if (!"2".equals(Store.scalar(c, "SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE() AND table_name='group_members' AND is_nullable='NO' "
                    + "AND column_name IN ('visible_after_msg_id','membership_id') AND column_default='0'")))
                throw new CheckFailure("invalid membership defaults");
        }
        if (version >= 17) checkInboxIndexes(c, "messages");
        if (version >= 18) checkInboxIndexes(c, "messages_archive");
    }

    private static void checkInboxIndexes(Connection c, String table) throws SQLException {
        requireIndex(c, table, "idx_inbox", "msg_type,to_id,is_read,from_id,msg_id");
        requireIndex(c, table, "idx_outbox", "msg_type,from_id,to_id,msg_id");
        // These are query hints, not uniqueness constraints. Invisible indexes cannot be forced.
        if (!"9".equals(Store.scalar(c, "SELECT COUNT(*) FROM information_schema.statistics "
                + "WHERE table_schema=DATABASE() AND table_name=? AND index_name IN ('idx_inbox','idx_outbox') "
                + "AND non_unique=1 AND is_visible='YES' AND index_type='BTREE' AND collation='A'", table)))
            throw new CheckFailure("unusable inbox index: " + table);
    }

    private static void require(Map<String,String> types, String key, String expected) throws SQLException {
        if (!expected.equals(types.get(key))) throw new CheckFailure("unexpected schema: " + key);
    }

    private static String index(Connection c, String table, String name) throws SQLException {
        return Store.scalar(c, "SELECT GROUP_CONCAT(IF(sub_part IS NULL,column_name,'prefix') ORDER BY seq_in_index) FROM information_schema.statistics "
                + "WHERE table_schema=DATABASE() AND table_name=? AND index_name=?", table, name);
    }

    private static void requireIndex(Connection c, String table, String name, String expected) throws SQLException {
        if (!expected.equals(index(c, table, name))) throw new CheckFailure("unexpected index: " + table + "." + name);
    }

    private static void requireUnique(Connection c, String table, String name, String expected) throws SQLException {
        requireIndex(c, table, name, expected);
        if (!"0".equals(Store.scalar(c, "SELECT MAX(non_unique) FROM information_schema.statistics "
                + "WHERE table_schema=DATABASE() AND table_name=? AND index_name=?", table, name))) {
            throw new CheckFailure("unique index required: " + table + "." + name);
        }
    }

    private static void checkNewIndexes(Connection c) throws SQLException {
        requireIndex(c, "messages", "idx_message_lookup", "from_id,client_msg_id");
        requireIndex(c, "messages", "idx_kind_peer", "msg_type,to_id,msg_id");
        if (index(c, "messages", "uk_client_msg") != null) throw new CheckFailure("unexpected legacy index");
    }

    // MySQL 8 commits ALTER before the version insert. Resume only verified complete shapes.
    private static boolean alreadyApplied(Connection c, int version) throws SQLException {
        // Explicit high archive IDs after a restore must not collide with a new hot message.
        if (version == 12) checkSequence(c);
        if (version == 12 && Store.scalar(c, "SELECT 1 FROM messages m JOIN messages_archive a "
                + "ON a.msg_id=m.msg_id LIMIT 1") != null) throw new CheckFailure("reconcile archive before upgrade");
        if (version == 13 && index(c, "messages", "uk_client_msg") == null) {
            checkNewIndexes(c);
            return true;
        }
        if (version == 17 || version == 18) {
            String table = version == 17 ? "messages" : "messages_archive";
            if (index(c, table, "idx_inbox") == null && index(c, table, "idx_outbox") == null) return false;
            checkInboxIndexes(c, table);
            return true;
        }
        if (version == 16 && Store.scalar(c, "SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() "
                + "AND table_name='group_members' AND column_name IN ('visible_after_msg_id','membership_id')") != null) {
            checkShape(c, 16);
            return true;
        }
        if (version == 14 && Store.scalar(c, "SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() "
                + "AND table_name='friend_requests' AND column_name='note'") != null) {
            checkShape(c, 14);
            return true;
        }
        return false;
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
    public static void initializeDatabase() throws SQLException {
        String url = ProjectConfig.dbUrl();
        String database = databaseName(url);
        if (database == null || !database.matches("[a-zA-Z0-9_]{1,64}")) throw new CheckFailure("invalid database name");
        try (Connection conn = open(serverUrl(url)); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("CREATE DATABASE IF NOT EXISTS `" + database
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
    }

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
        int q = url.indexOf('?');
        return prefix + hostPort + "/" + (q >= 0 ? url.substring(q) : "");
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
                + "checksum VARCHAR(64) DEFAULT NULL COMMENT '迁移脚本 SHA-256（缺失须核对）',"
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
                // verifyManifest already checked all applied bytes before any pending writes.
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
     * 执行单个迁移并核实结构后登记版本。MySQL DDL 可能隐式提交，不能靠 rollback 撤回。
     *
     * @param conn      数据库连接
     * @param migration 迁移脚本
     * @throws SQLException 执行失败时抛出
     */
    private static void applyOne(Connection conn, Migration migration) throws SQLException {
        boolean originalAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            if (!alreadyApplied(conn, migration.version)) {
                try (Statement stmt = conn.createStatement()) {
                    for (String sql : splitSql(migration.getSql())) stmt.execute(sql);
                }
            }
            checkShape(conn, migration.version);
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
            if (e instanceof CheckFailure) throw e;
            throw new CheckFailure("apply V" + migration.version, e);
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
