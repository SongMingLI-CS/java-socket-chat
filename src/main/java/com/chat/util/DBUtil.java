package com.chat.util;

import com.chat.db.ConnectionPool;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 数据库工具类（DBUtil）。
 *
 * <p>对上层提供「获取连接 / 释放资源」的统一入口，底层连接由
 * {@link ConnectionPool} 复用，而不是每次调用都新建物理连接。</p>
 *
 * <h2>连接从哪来？</h2>
 * <p>连接串、用户名、口令全部来自 {@link com.chat.config.ProjectConfig}，优先级为
 * 「JVM 系统属性 → 环境变量 → config/chat.properties → 内置默认值」。
 * <b>本类不再包含任何硬编码口令</b>——历史上明文口令写在源码中的做法已被移除，
 * 避免密钥通过版本库、构建产物或反编译泄露。</p>
 *
 * <h2>为什么 close(Connection) 仍然保留？</h2>
 * <p>{@link ConnectionPool} 借出的连接是被动态代理包装过的，其
 * {@code close()} 语义是「归还连接池」。因此本类与所有 DAO 里原有的
 * {@code try-with-resources} 写法仍然正确：资源会被及时归还，
 * 只是不会真的断掉 TCP 连接。</p>
 *
 * <h2>使用示例</h2>
 * <pre>{@code
 * try (Connection conn = DBUtil.getConnection();
 *      PreparedStatement ps = conn.prepareStatement("SELECT * FROM users WHERE qq_id = ?")) {
 *     ps.setString(1, qqId);
 *     try (ResultSet rs = ps.executeQuery()) {
 *         while (rs.next()) { ... }
 *     }
 * } catch (SQLException e) {
 *     // 处理异常
 * }
 * }</pre>
 *
 * @author java-socket-chat
 * @since 1.0.0
 */
public final class DBUtil {

    /** 私有构造器，禁止实例化。 */
    private DBUtil() {
    }

    /**
     * 从连接池获取一个可用连接。
     *
     * @return 池化连接（其 {@code close()} 表示归还连接池）
     * @throws SQLException 池已关闭、口令未配置、等待超时或连接失败时抛出
     */
    public static Connection getConnection() throws SQLException {
        return ConnectionPool.getInstance().getConnection();
    }

    /**
     * 数据库连通性自检，返回可读文本。
     *
     * @return {@code "OK"} 或错误说明
     */
    public static String healthCheck() {
        return ConnectionPool.getInstance().healthCheck();
    }

    /**
     * 数据库是否可用（供启动阶段决定是否继续）。
     *
     * @return 可用返回 {@code true}
     */
    public static boolean isAvailable() {
        return "OK".equals(healthCheck());
    }

    /**
     * 释放 {@link ResultSet}。
     *
     * @param rs 结果集，可为 {@code null}
     */
    public static void close(ResultSet rs) {
        if (rs != null) {
            try {
                rs.close();
            } catch (SQLException e) {
                // 关闭异常通常无需向上抛出，记录日志即可
            }
        }
    }

    /**
     * 释放 {@link Statement}（含其子类 {@link java.sql.PreparedStatement}）。
     *
     * @param stmt 语句对象，可为 {@code null}
     */
    public static void close(Statement stmt) {
        if (stmt != null) {
            try {
                stmt.close();
            } catch (SQLException e) {
                // 忽略关闭异常
            }
        }
    }

    /**
     * 释放 {@link Connection}。
     *
     * <p>对池化连接而言，此操作等价于「归还连接池」。</p>
     *
     * @param conn 连接对象，可为 {@code null}
     */
    public static void close(Connection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException e) {
                // 忽略关闭异常
            }
        }
    }

    /**
     * 一次性释放结果集、语句与连接（按「先结果集、再语句、后连接」的顺序）。
     *
     * @param rs   结果集，可为 {@code null}
     * @param stmt 语句对象，可为 {@code null}
     * @param conn 连接对象，可为 {@code null}
     */
    public static void close(ResultSet rs, Statement stmt, Connection conn) {
        close(rs);
        close(stmt);
        close(conn);
    }

    /**
     * 关闭连接池（JVM 退出前调用，释放所有物理连接）。
     */
    public static void shutdownPool() {
        ConnectionPool.getInstance().shutdown();
    }
}
