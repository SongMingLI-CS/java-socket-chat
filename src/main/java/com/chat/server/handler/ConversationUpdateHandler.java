package com.chat.server.handler;

import com.chat.dao.ConversationStateDao;
import com.chat.protocol.ChatMessage;
import com.chat.protocol.Json;
import com.chat.protocol.MessageType;
import com.chat.server.ChannelContext;
import com.chat.server.Reply;
import com.chat.server.SessionManager;
import com.chat.server.annotation.MessageHandler;
import com.chat.util.ErrorCode;
import com.google.gson.JsonObject;

import java.util.logging.Logger;

/**
 * 会话状态变更处理器（ConversationUpdateHandler）。
 *
 * <p>处理 {@code CONV_UPDATE_REQ}，支持四种动作：</p>
 * <ul>
 *     <li>{@code pin} / {@code unpin}：置顶 / 取消置顶；</li>
 *     <li>{@code hide}：删除会话（隐藏，不删消息）；</li>
 *     <li>{@code unhide}：恢复显示。</li>
 * </ul>
 *
 * <p>请求载荷：{@code {"peerId":"10002","action":"pin"}}</p>
 *
 * <p><b>为什么「删除会话」是隐藏而不是删消息？</b>聊天记录是双方的共同资产，
 * 单方面删除对方的历史既不合理也无法在分布式场景下一致。因此 UI 上的「删除会话」
 * 只写 {@code conv_state.hidden = 1}，仅影响当前用户的视图；当对方再发来新消息时，
 * 会话会重新出现在列表中（与主流 IM 行为一致）。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
@MessageHandler(type = MessageType.CONV_UPDATE_REQ)
public class ConversationUpdateHandler implements MessageProcessor {

    private static final Logger LOGGER = Logger.getLogger(ConversationUpdateHandler.class.getName());

    private final ConversationStateDao conversationStateDao = new ConversationStateDao();

    @Override
    public void handle(ChatMessage message, SessionManager sessionManager) {
        ChannelContext context = ChannelContext.current();
        if (context == null) {
            return;
        }
        String me = context.getCurrentUserId();
        if (me == null) {
            Reply.failure(context, MessageType.CONV_UPDATE_RESP, null, ErrorCode.UNAUTHENTICATED, null);
            return;
        }

        JsonObject request = Json.parseObject(message.getContentAsString());
        String peerId = Json.readString(request, "peerId", null);
        String action = Json.readString(request, "action", null);
        if (peerId == null || peerId.trim().isEmpty() || action == null) {
            Reply.failure(context, MessageType.CONV_UPDATE_RESP, me,
                    ErrorCode.VALIDATION_FAILED, "缺少会话对象或动作");
            return;
        }

        Boolean pinned = null;
        Boolean hidden = null;
        switch (action.trim().toLowerCase()) {
            case "pin":
                pinned = Boolean.TRUE;
                break;
            case "unpin":
                pinned = Boolean.FALSE;
                break;
            case "hide":
                hidden = Boolean.TRUE;
                break;
            case "unhide":
                hidden = Boolean.FALSE;
                break;
            default:
                Reply.failure(context, MessageType.CONV_UPDATE_RESP, me,
                        ErrorCode.VALIDATION_FAILED, "不支持的动作: " + action);
                return;
        }

        boolean updated = conversationStateDao.apply(me, peerId.trim(), pinned, hidden);
        if (!updated) {
            Reply.failure(context, MessageType.CONV_UPDATE_RESP, me,
                    ErrorCode.SERVICE_UNAVAILABLE, "操作失败，请稍后重试");
            return;
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("peerId", peerId.trim());
        payload.addProperty("action", action.trim().toLowerCase());
        Reply.success(context, MessageType.CONV_UPDATE_RESP, me, payload);
        LOGGER.fine("会话状态变更: " + me + "/" + peerId + " action=" + action);
    }
}
