package com.chat.db;

import com.chat.util.DBUtil;
import java.sql.*;
import java.util.logging.Logger;

/** One borrowed connection per operation. Never represent SQL failure as an empty result. */
public final class Store {
    private static final Logger LOG = Logger.getLogger(Store.class.getName());

    private Store() {}

    public static final class Unavailable extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public final boolean uncertain;
        public Unavailable(SQLException cause, boolean uncertain) {
            super("Storage unavailable", cause);
            this.uncertain = uncertain;
            LOG.warning("storage state=" + cause.getSQLState() + " vendor=" + cause.getErrorCode()
                    + " outcomeUnknown=" + uncertain);
        }
    }

    @FunctionalInterface
    public interface Work<T> {
        T apply(Connection connection) throws SQLException;
    }

    public static <T> T read(Work<T> work) {
        try (Connection c = DBUtil.getConnection()) {
            return work.apply(c);
        } catch (SQLException e) {
            throw new Unavailable(e, false);
        }
    }

    public static <T> T transaction(Work<T> work) {
        boolean committing = false;
        try (Connection c = DBUtil.getConnection()) {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setAutoCommit(false);
            try {
                T value = work.apply(c);
                committing = true;
                c.commit();
                return value;
            } catch (SQLException | RuntimeException e) {
                try { c.rollback(); } catch (SQLException suppressed) { e.addSuppressed(suppressed); }
                throw e;
            }
        } catch (SQLException e) {
            throw new Unavailable(e, committing);
        }
    }

    public static PreparedStatement prepare(Connection c, String sql, Object... values) throws SQLException {
        PreparedStatement p = c.prepareStatement(sql);
        try {
            for (int i = 0; i < values.length; i++) p.setObject(i + 1, values[i]);
            return p;
        } catch (SQLException e) {
            p.close();
            throw e;
        }
    }

    public static int update(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement p = prepare(c, sql, values)) {
            return p.executeUpdate();
        }
    }

    public static String scalar(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement p = prepare(c, sql, values); ResultSet r = p.executeQuery()) {
            return r.next() ? r.getString(1) : null;
        }
    }
}
