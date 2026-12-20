package com.chat.dao;

import com.chat.db.Store;
import com.chat.entity.UserToken;
import com.chat.util.PasswordUtil;
import java.sql.*;
import java.time.LocalDateTime;
import static com.chat.db.Store.*;

/** Only SHA-256 digests of high-entropy bearer tokens are persisted. */
public final class UserTokenDao {
    public boolean save(UserToken token) {
        return Store.transaction(c -> insert(c, token));
    }

    private boolean insert(Connection c, UserToken t) throws SQLException {
        return update(c, "INSERT INTO login_sessions(digest,qq_id,expire_at) VALUES(?,?,?)",
                PasswordUtil.digest(t.getToken()), t.getQqId(), Timestamp.valueOf(t.getExpireAt())) == 1;
    }

    public UserToken findByToken(String raw) {
        if (raw == null) return null;
        return read(c -> {
            try (PreparedStatement p = prepare(c, "SELECT qq_id,expire_at FROM login_sessions WHERE digest=?",
                    PasswordUtil.digest(raw)); ResultSet r = p.executeQuery()) {
                return r.next() ? new UserToken(raw, r.getString(1), r.getTimestamp(2).toLocalDateTime()) : null;
            }
        });
    }

    /** A concurrent resume or logout can claim the old token at most once. */
    public boolean rotate(String old, UserToken next) {
        return transaction(c -> {
            if (update(c, "DELETE FROM login_sessions WHERE digest=? AND qq_id=? AND expire_at>?",
                    PasswordUtil.digest(old), next.getQqId(), Timestamp.valueOf(LocalDateTime.now())) != 1) return false;
            return insert(c, next);
        });
    }

    public boolean touch(String raw, LocalDateTime expiry) {
        return transaction(c -> update(c, "UPDATE login_sessions SET expire_at=? WHERE digest=?",
                Timestamp.valueOf(expiry), PasswordUtil.digest(raw)) == 1);
    }

    public int deleteByToken(String raw) {
        return transaction(c -> update(c, "DELETE FROM login_sessions WHERE digest=?", PasswordUtil.digest(raw)));
    }

    public int deleteByUser(String user) {
        return transaction(c -> update(c, "DELETE FROM login_sessions WHERE qq_id=?", user));
    }

    public int deleteExpired() {
        return transaction(c -> update(c, "DELETE FROM login_sessions WHERE expire_at<=? LIMIT 1000",
                Timestamp.valueOf(LocalDateTime.now())));
    }
}
