package com.chat.db;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SchemaMigrator} 的纯函数部分单元测试。
 *
 * <p>迁移器一旦出问题，后果是「表结构没建全」或「脚本重复执行」，
 * 因此 SQL 切分与 URL 解析这两处最易出错的逻辑必须有独立测试。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
class SchemaMigratorTest {

    @Test
    @DisplayName("按分号切分语句，并正确忽略字符串与注释里的分号")
    void splitSqlHandlesQuotesAndComments() {
        String script = "-- 建表脚本\n"
                + "CREATE TABLE t (a VARCHAR(10) COMMENT '含;分号');\n"
                + "# 井号注释\n"
                + "INSERT INTO t VALUES ('a;b');\n"
                + "/* 块注释 ; 不应切分 */\n"
                + "SELECT 1;\n";
        List<String> statements = SchemaMigrator.splitSql(script);
        assertEquals(3, statements.size(), "应切出 3 条语句: " + statements);
        assertTrue(statements.get(0).startsWith("CREATE TABLE t"));
        assertTrue(statements.get(0).contains("'含;分号'"), "字符串内的分号必须保留");
        assertTrue(statements.get(1).contains("'a;b'"));
        assertEquals("SELECT 1", statements.get(2));
    }

    @Test
    @DisplayName("反引号标识符内的分号不会被当作语句边界")
    void splitSqlHandlesBackticks() {
        List<String> statements = SchemaMigrator.splitSql("SELECT `od;d` FROM t; SELECT 2;");
        assertEquals(2, statements.size(), "结果: " + statements);
    }

    @Test
    @DisplayName("空脚本与 null 返回空列表；尾部分号不会产生空语句")
    void splitSqlEdgeCases() {
        assertTrue(SchemaMigrator.splitSql(null).isEmpty());
        assertTrue(SchemaMigrator.splitSql("").isEmpty());
        assertTrue(SchemaMigrator.splitSql("   \n  ").isEmpty());
        assertEquals(1, SchemaMigrator.splitSql("SELECT 1;;;").size());
    }

    @Test
    @DisplayName("字符串内的转义反斜杠不会破坏引号匹配")
    void splitSqlHandlesEscapedQuote() {
        List<String> statements = SchemaMigrator.splitSql("INSERT INTO t VALUES ('a\\';b'); SELECT 3;");
        assertEquals(2, statements.size(), "结果: " + statements);
        assertTrue(statements.get(0).contains("a\\';b"));
    }

    @Test
    @DisplayName("从 JDBC URL 解析库名")
    void databaseNameParsing() {
        assertEquals("chat_system",
                SchemaMigrator.databaseName("jdbc:mysql://localhost:3306/chat_system?useSSL=false"));
        assertEquals("chat_system", SchemaMigrator.databaseName("jdbc:mysql://localhost:3306/chat_system"));
        assertNull(SchemaMigrator.databaseName("jdbc:mysql://localhost:3306/"));
        assertNull(SchemaMigrator.databaseName("jdbc:mysql://localhost:3306"));
        assertNull(SchemaMigrator.databaseName(null));
    }

    @Test
    @DisplayName("服务器级 URL 去掉库名但保留主机端口")
    void serverUrlParsing() {
        String serverUrl = SchemaMigrator.serverUrl(
                "jdbc:mysql://db.example.com:3307/chat_system?useSSL=true");
        assertTrue(serverUrl.startsWith("jdbc:mysql://db.example.com:3307/"), serverUrl);
        assertTrue(!serverUrl.contains("chat_system"), "不应包含库名: " + serverUrl);
    }

    @Test
    @DisplayName("SHA-256 摘要稳定且对内容敏感")
    void sha256Behaviour() {
        String a = SchemaMigrator.sha256("CREATE TABLE t (id INT);");
        assertEquals(64, a.length());
        assertEquals(a, SchemaMigrator.sha256("CREATE TABLE t (id INT);"));
        assertNotEquals(a, SchemaMigrator.sha256("CREATE TABLE t (id BIGINT);"));
    }
}
