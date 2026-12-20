package com.chat.dao;

import com.chat.db.Store;
import com.chat.entity.ConversationState;
import com.chat.util.ErrorCode;
import com.chat.util.ValidationException;
import java.sql.*;
import java.util.*;

import static com.chat.db.Store.*;

public final class ConversationStateDao {
    public Map<String, ConversationState> findByUser(String me) {
        return read(c -> {
            Map<String, ConversationState> result = new HashMap<>();
            try (PreparedStatement p = prepare(c, "SELECT * FROM conversation_pref WHERE user_id=? AND is_group=0", me);
                 ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    ConversationState state = new ConversationState(me, r.getString("peer_id"));
                    state.setPinned(r.getBoolean("pinned"));
                    state.setHidden(r.getBoolean("hidden"));
                    result.put(state.getPeerId(), state);
                }
            }
            return result;
        });
    }

    public boolean apply(String me, String peer, Boolean pin, Boolean hide) {
        return apply(me, peer, false, pin, hide, null);
    }

    public boolean apply(String me, String peer, boolean group, Boolean pin, Boolean hide, Boolean mute) {
        String id = MessageDao.peer(peer, group);
        return Store.transaction(c -> {
            if (group) MessageDao.requireMember(c, me, id);
            else if (scalar(c, "SELECT 1 FROM users WHERE qq_id=? FOR SHARE", id) == null) {
                throw new ValidationException(ErrorCode.NOT_FOUND, "找不到会话对象");
            }
            update(c, "INSERT INTO conversation_pref(user_id,is_group,peer_id,pinned,hidden,muted) "
                    + "VALUES(?,?,?,COALESCE(?,0),COALESCE(?,0),COALESCE(?,0)) ON DUPLICATE KEY UPDATE "
                    + "pinned=COALESCE(?,pinned),hidden=COALESCE(?,hidden),muted=COALESCE(?,muted)",
                    me, group, id, pin, hide, mute, pin, hide, mute);
            return true;
        });
    }

    public int delete(String me, String peer) {
        return read(c -> update(c, "DELETE FROM conversation_pref WHERE user_id=? AND peer_id=? AND is_group=0",
                me, peer));
    }
}
