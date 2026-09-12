/* ============================================================================
 * app.js —— 浏览器客户端（真实 WebSocket + 真实后端）
 *
 * 本文件替代此前完全缺失的前端逻辑。此前 web/ 目录下只有 index.html 与
 * style.css，页面能打开但<b>一行交互代码都没有</b>：点登录没有任何请求、
 * 聊天框也无法发送消息。现在它与 com.chat.websocket.ChatWebSocketServer 建立
 * 真实长连接，按 MessageType 枚举收发 JSON 文本帧。
 *
 * 架构：
 *   浏览器 (本文件)
 *     ↓ ws://host:18089  JSON 文本帧
 *   ChatWebSocketServer → JsonCodec → MessageRouter → Handler
 *     ↓
 *   DAO → MySQL (users / friends / messages / conv_state / ...)
 *
 * 设计要点：
 *   1. 所有业务数据来自服务端，前端不保存任何"本地假数据"；
 *   2. 乐观渲染：发送时先画本地气泡并用 clientMsgId 占位，
 *      收到 MSG_ACK 后替换为服务端 msgId，失败则标记发送失败；
 *   3. 断线自动重连（指数退避）+ 心跳；重连后主动拉取会话列表与历史，
 *      因此刷新页面或掉线都不会丢消息；
 *   4. 每个异步视图都有 loading / empty / error 三态。
 * ========================================================================== */
(function () {
    'use strict';

    /* ======================== 协议常量（与 MessageType 枚举一一对应） ======================== */

    var T = {
        REGISTER_REQ: 'REGISTER_REQ',
        REGISTER_RESP: 'REGISTER_RESP',
        LOGIN_REQ: 'LOGIN_REQ',
        LOGIN_RESP: 'LOGIN_RESP',
        PRIVATE_CHAT: 'PRIVATE_CHAT',
        GROUP_CHAT: 'GROUP_CHAT',
        STATUS_NOTIFY: 'STATUS_NOTIFY',
        HEARTBEAT: 'HEARTBEAT',
        HEARTBEAT_RESP: 'HEARTBEAT_RESP',
        LOGOUT_REQ: 'LOGOUT_REQ',
        LOGOUT_RESP: 'LOGOUT_RESP',
        CHAT_HISTORY_REQ: 'CHAT_HISTORY_REQ',
        CHAT_HISTORY_RESP: 'CHAT_HISTORY_RESP',
        MSG_READ_REQ: 'MSG_READ_REQ',
        MSG_READ_RESP: 'MSG_READ_RESP',
        MSG_ACK: 'MSG_ACK',
        CONVERSATION_LIST_REQ: 'CONVERSATION_LIST_REQ',
        CONVERSATION_LIST_RESP: 'CONVERSATION_LIST_RESP',
        CONV_UPDATE_REQ: 'CONV_UPDATE_REQ',
        CONV_UPDATE_RESP: 'CONV_UPDATE_RESP',
        USER_SEARCH_REQ: 'USER_SEARCH_REQ',
        USER_SEARCH_RESP: 'USER_SEARCH_RESP',
        PROFILE_UPDATE_REQ: 'PROFILE_UPDATE_REQ',
        PROFILE_UPDATE_RESP: 'PROFILE_UPDATE_RESP',
        FRIEND_ADD_REQ: 'FRIEND_ADD_REQ',
        FRIEND_ADD_RESP: 'FRIEND_ADD_RESP',
        FRIEND_REMOVE_REQ: 'FRIEND_REMOVE_REQ',
        FRIEND_REMOVE_RESP: 'FRIEND_REMOVE_RESP',
        FRIEND_LIST_REQ: 'FRIEND_LIST_REQ',
        FRIEND_LIST_RESP: 'FRIEND_LIST_RESP',
        FRIEND_UPDATE: 'FRIEND_UPDATE',
        FRIEND_REQ_CREATE: 'FRIEND_REQ_CREATE',
        FRIEND_REQ_CREATE_RESP: 'FRIEND_REQ_CREATE_RESP',
        FRIEND_REQ_LIST: 'FRIEND_REQ_LIST',
        FRIEND_REQ_LIST_RESP: 'FRIEND_REQ_LIST_RESP',
        FRIEND_REQ_HANDLE: 'FRIEND_REQ_HANDLE',
        FRIEND_REQ_HANDLE_RESP: 'FRIEND_REQ_HANDLE_RESP',
        FRIEND_REQ_NOTIFY: 'FRIEND_REQ_NOTIFY',
        GROUP_CREATE_REQ: 'GROUP_CREATE_REQ',
        GROUP_CREATE_RESP: 'GROUP_CREATE_RESP',
        GROUP_LIST_REQ: 'GROUP_LIST_REQ',
        GROUP_LIST_RESP: 'GROUP_LIST_RESP',
        ERROR: 'ERROR'
    };

    /* ======================== 应用状态 ======================== */

    var state = {
        ws: null,                 // WebSocket 实例
        connected: false,         // 连接是否就绪
        loggedIn: false,          // 是否已完成认证
        me: null,                 // { qqId, nickname, signature, avatarUrl }
        heartbeatTimer: null,
        heartbeatInterval: 25,    // 秒，登录后由服务端下发
        reconnectDelay: 1000,     // 指数退避起点
        reconnectTimer: null,
        manualClose: false,

        view: 'chat',             // chat | friends | requests | groups | search
        conversations: [],        // 会话列表（服务端聚合结果）
        friends: [],              // 好友列表
        requests: { received: [], sent: [], pendingCount: 0 },
        groups: [],               // 我加入的群
        searchResults: [],        // 最近一次搜索结果
        onlineMap: {},            // qqId -> 是否在线

        activePeer: null,         // 当前打开的会话 { peerId, peerName, group, pinned }
        messages: {},             // peerId -> [message]
        pending: {},              // clientMsgId -> DOM 节点
        seq: 0                    // clientMsgId 自增序号
    };

    /* ======================== DOM 快捷访问 ======================== */

    function $(id) {
        return document.getElementById(id);
    }

    function el(tag, className, text) {
        var node = document.createElement(tag);
        if (className) {
            node.className = className;
        }
        if (text !== undefined && text !== null) {
            node.textContent = text;
        }
        return node;
    }

    /* ======================== 通用工具 ======================== */

    /**
     * 生成客户端消息 ID：`用户-时间戳-序号`。
     * 服务端据此建立唯一索引，重复发送不会产生重复记录。
     */
    function newClientMsgId() {
        state.seq += 1;
        var user = state.me ? state.me.qqId : 'anon';
        return user + '-' + Date.now() + '-' + state.seq;
    }

    /** 头像文字：取昵称首字符。 */
    function avatarText(name, fallback) {
        var source = (name && name.trim()) || fallback || '?';
        return source.trim().charAt(0).toUpperCase();
    }

    /** 时间戳 → "HH:MM" 或 "M/D HH:MM"。 */
    function formatTime(ts) {
        if (!ts) {
            return '';
        }
        var d = new Date(ts);
        if (isNaN(d.getTime())) {
            return '';
        }
        var now = new Date();
        var hh = String(d.getHours()).padStart(2, '0');
        var mm = String(d.getMinutes()).padStart(2, '0');
        if (d.toDateString() === now.toDateString()) {
            return hh + ':' + mm;
        }
        return (d.getMonth() + 1) + '/' + d.getDate() + ' ' + hh + ':' + mm;
    }

    /** Toast 轻提示。 */
    var toastTimer = null;
    function toast(message, isError) {
        var node = $('toast');
        node.textContent = message;
        node.classList.remove('hidden');
        node.classList.toggle('toast-error', !!isError);
        if (toastTimer) {
            clearTimeout(toastTimer);
        }
        toastTimer = setTimeout(function () {
            node.classList.add('hidden');
        }, 2600);
    }

    /** 在指定元素里显示一行提示（用于弹窗内的错误/成功文案）。 */
    function setMessage(id, text, isError) {
        var node = $(id);
        if (!node) {
            return;
        }
        node.textContent = text || '';
        node.style.color = isError ? '' : '#10b981';
    }

    /** 列表区域的 loading / empty / error 状态提示。 */
    function setListStatus(text) {
        var node = $('list-status');
        if (!text) {
            node.classList.add('hidden');
            node.textContent = '';
            return;
        }
        node.textContent = text;
        node.classList.remove('hidden');
    }

    /* ======================== 连接层（WebSocket + 重连 + 心跳） ======================== */

    /**
     * 计算 WebSocket 地址。
     * 默认与服务端 chat.server.ws.port 一致（18089）；
     * 若前端由其它端口/域名托管，可用 `?ws=端口` 指定。
     */
    function wsUrl() {
        var params = new URLSearchParams(window.location.search);
        var override = params.get('ws');
        var host = window.location.hostname || '127.0.0.1';
        var port = override || '18089';
        var scheme = window.location.protocol === 'https:' ? 'wss://' : 'ws://';
        return scheme + host + ':' + port;
    }

    function setConnState(text, cls) {
        var box = $('conn');
        box.classList.remove('on', 'off');
        if (cls) {
            box.classList.add(cls);
        }
        $('conn-text').textContent = text;
    }

    /** 建立连接（幂等：重复调用会先关闭旧连接）。 */
    function connect() {
        if (state.ws && (state.ws.readyState === WebSocket.OPEN || state.ws.readyState === WebSocket.CONNECTING)) {
            return;
        }
        state.manualClose = false;
        setConnState('连接中…', null);

        var socket;
        try {
            socket = new WebSocket(wsUrl());
        } catch (e) {
            setConnState('连接失败', 'off');
            scheduleReconnect();
            return;
        }
        state.ws = socket;

        socket.onopen = function () {
            state.connected = true;
            state.reconnectDelay = 1000;
            setConnState('已连接', 'on');
            startHeartbeat();
            // 有令牌则尝试免密登录；否则回落到登录界面
            var token = localStorage.getItem('chat.token');
            if (token && !state.loggedIn) {
                send(T.LOGIN_REQ, { token: token });
            }
        };

        socket.onmessage = function (event) {
            var frame;
            try {
                frame = JSON.parse(event.data);
            } catch (e) {
                return;
            }
            handleFrame(frame);
        };

        socket.onclose = function () {
            state.connected = false;
            state.loggedIn = false;
            stopHeartbeat();
            setConnState('已断开', 'off');
            if (!state.manualClose) {
                scheduleReconnect();
            }
        };

        socket.onerror = function () {
            setConnState('连接异常', 'off');
        };
    }

    /** 指数退避重连（上限 15 秒），避免服务端故障时被客户端打爆。 */
    function scheduleReconnect() {
        if (state.reconnectTimer) {
            return;
        }
        var delay = state.reconnectDelay;
        state.reconnectDelay = Math.min(state.reconnectDelay * 2, 15000);
        state.reconnectTimer = setTimeout(function () {
            state.reconnectTimer = null;
            connect();
        }, delay);
    }

    function startHeartbeat() {
        stopHeartbeat();
        var interval = Math.max(5, state.heartbeatInterval) * 1000;
        state.heartbeatTimer = setInterval(function () {
            if (state.connected) {
                send(T.HEARTBEAT, { t: Date.now() });
            }
        }, interval);
    }

    function stopHeartbeat() {
        if (state.heartbeatTimer) {
            clearInterval(state.heartbeatTimer);
            state.heartbeatTimer = null;
        }
    }

    /**
     * 发送一帧消息。
     *
     * @param {string} type 消息类型（T 中的常量）
     * @param {object} fields 业务字段；会与 type 一起组成 ChatMessage JSON
     * @returns {boolean} 是否成功写出
     */
    function send(type, fields) {
        if (!state.ws || state.ws.readyState !== WebSocket.OPEN) {
            toast('尚未连接到服务器', true);
            return false;
        }
        var frame = {
            type: type,
            senderId: state.me ? state.me.qqId : null,
            receiverId: fields && fields.receiverId ? fields.receiverId : null,
            timestamp: Date.now(),
            status: 0,
            msgId: fields && fields.msgId ? fields.msgId : null,
            clientMsgId: fields && fields.clientMsgId ? fields.clientMsgId : null,
            content: null
        };
        var payload = {};
        Object.keys(fields || {}).forEach(function (key) {
            if (['receiverId', 'msgId', 'clientMsgId'].indexOf(key) === -1) {
                payload[key] = fields[key];
            }
        });
        frame.content = JSON.stringify(payload);
        state.ws.send(JSON.stringify(frame));
        return true;
    }

    /* ======================== 帧分发 ======================== */

    /** 解析 content（可能是 JSON 字符串，也可能是普通文本）。 */
    function parsePayload(frame) {
        if (!frame || frame.content === null || frame.content === undefined) {
            return {};
        }
        if (typeof frame.content === 'object') {
            return frame.content;
        }
        try {
            var parsed = JSON.parse(frame.content);
            return (parsed && typeof parsed === 'object') ? parsed : { text: String(frame.content) };
        } catch (e) {
            return { text: String(frame.content) };
        }
    }

    /**
     * 服务端帧入口：按 type 分派。
     *
     * @param {object} frame 反序列化后的 ChatMessage
     */
    function handleFrame(frame) {
        var type = frame.type;
        var payload = parsePayload(frame);

        switch (type) {
            case T.LOGIN_RESP:
                onLoginResp(payload);
                break;
            case T.REGISTER_RESP:
                onRegisterResp(payload);
                break;
            case T.HEARTBEAT_RESP:
                // 心跳只用于维持链路，无需界面反馈
                break;
            case T.LOGOUT_RESP:
                onLogoutResp(payload);
                break;
            case T.CONVERSATION_LIST_RESP:
                onConversationList(payload);
                break;
            case T.FRIEND_LIST_RESP:
                onFriendList(payload);
                break;
            case T.FRIEND_REQ_LIST_RESP:
                onRequestList(payload);
                break;
            case T.FRIEND_ADD_RESP:
                setMessage('modal-msg', payload.message || (payload.success ? '好友申请已发送' : '操作失败'), !payload.success);
                if (payload.success) {
                    toast('好友申请已发送');
                }
                break;
            case T.FRIEND_REQ_NOTIFY:
                onFriendRequestNotify(payload);
                break;
            case T.FRIEND_REQ_HANDLE_RESP:
                onRequestHandled(payload);
                break;
            case T.FRIEND_UPDATE:
                onFriendUpdate(payload);
                break;
            case T.CHAT_HISTORY_RESP:
                onHistory(payload);
                break;
            case T.MSG_ACK:
                onMsgAck(payload);
                break;
            case T.MSG_READ_RESP:
                onReadResp(payload);
                break;
            case T.PRIVATE_CHAT:
                onIncomingMessage(frame, payload, false);
                break;
            case T.GROUP_CHAT:
                onIncomingMessage(frame, payload, true);
                break;
            case T.STATUS_NOTIFY:
                onStatusNotify(payload);
                break;
            case T.USER_SEARCH_RESP:
                onSearchResp(payload);
                break;
            case T.PROFILE_UPDATE_RESP:
                onProfileResp(payload);
                break;
            case T.GROUP_CREATE_RESP:
                onGroupCreateResp(payload);
                break;
            case T.GROUP_LIST_RESP:
                onGroupList(payload);
                break;
            case T.CONV_UPDATE_RESP:
                if (!payload.success) {
                    toast(payload.message || '操作失败', true);
                } else {
                    refreshConversations();
                }
                break;
            case T.ERROR:
                onServerError(payload);
                break;
            default:
                // 未知类型不静默：便于发现协议不一致
                console.warn('未处理的服务端消息类型:', type, payload);
        }
    }

    /** 服务端错误帧：统一提示；未认证则回到登录界面。 */
    function onServerError(payload) {
        var code = payload.code || 'ERROR';
        var text = payload.message || '服务器返回错误';
        if (code === 'UNAUTHENTICATED') {
            clearSession();
            showAuth('登录状态已失效，请重新登录');
            return;
        }
        if (code === 'RATE_LIMITED') {
            toast('操作过于频繁，请稍后再试', true);
            return;
        }
        toast(text, true);
    }

    /* ======================== 认证流程 ======================== */

    var authMode = 'login';

    function showAuth(message) {
        $('app').classList.add('hidden');
        $('auth-screen').classList.remove('hidden');
        if (message) {
            setMessage('auth-msg', message, true);
        }
    }

    function showApp() {
        $('auth-screen').classList.add('hidden');
        $('app').classList.remove('hidden');
    }

    /** 清空本地会话状态（登出或令牌失效）。 */
    function clearSession() {
        state.loggedIn = false;
        state.me = null;
        state.conversations = [];
        state.friends = [];
        state.groups = [];
        state.requests = { received: [], sent: [], pendingCount: 0 };
        state.messages = {};
        state.pending = {};
        state.activePeer = null;
        state.onlineMap = {};
        localStorage.removeItem('chat.token');
        $('messages').innerHTML = '';
        $('list').innerHTML = '';
        renderChatHeader(null);
    }

    function switchAuthMode(mode) {
        authMode = mode;
        var isLogin = mode === 'login';
        $('tab-login').classList.toggle('active', isLogin);
        $('tab-register').classList.toggle('active', !isLogin);
        $('field-nickname').classList.toggle('hidden', isLogin);
        $('btn-submit').textContent = isLogin ? '登 录' : '注 册';
        setMessage('auth-msg', '');
    }

    /** 登录/注册表单提交。 */
    function submitAuth(event) {
        event.preventDefault();
        var qq = $('in-qq').value.trim();
        var password = $('in-password').value;
        var nickname = $('in-nickname').value.trim();
        if (!qq || !password) {
            setMessage('auth-msg', '请输入账号与密码', true);
            return;
        }
        if (authMode === 'register') {
            if (!nickname) {
                setMessage('auth-msg', '请填写昵称', true);
                return;
            }
            send(T.REGISTER_REQ, { qqId: qq, password: password, nickname: nickname });
        } else {
            send(T.LOGIN_REQ, { username: qq, password: password });
        }
    }

    function onRegisterResp(payload) {
        if (payload.success) {
            setMessage('auth-msg', '注册成功，正在自动登录…');
            send(T.LOGIN_REQ, { username: $('in-qq').value.trim(), password: $('in-password').value });
        } else {
            setMessage('auth-msg', payload.message || '注册失败', true);
        }
    }

    function onLoginResp(payload) {
        if (!payload.success) {
            setMessage('auth-msg', payload.message || '登录失败', true);
            return;
        }
        state.loggedIn = true;
        state.me = {
            qqId: payload.qqId,
            nickname: payload.nickname || payload.qqId,
            signature: payload.signature || '',
            avatarUrl: payload.avatarUrl || ''
        };
        if (payload.heartbeatIntervalSeconds) {
            state.heartbeatInterval = payload.heartbeatIntervalSeconds;
            startHeartbeat();
        }
        // 令牌只在用户勾选「记住我」时持久化，减少本地凭据暴露面
        if ($('in-remember').checked && payload.token) {
            localStorage.setItem('chat.token', payload.token);
        } else {
            localStorage.removeItem('chat.token');
        }
        localStorage.setItem('chat.lastUser', state.me.qqId);

        setMessage('auth-msg', '');
        showApp();
        renderMe();
        // 登录后依次拉取真实数据（全部来自服务端）
        refreshConversations();
        refreshFriends();
        refreshRequests();
        refreshGroups();
        toast('欢迎回来，' + state.me.nickname);
    }

    function renderMe() {
        if (!state.me) {
            return;
        }
        $('me-avatar').textContent = avatarText(state.me.nickname, state.me.qqId);
        $('me-name').textContent = state.me.nickname;
        $('me-qq').textContent = state.me.qqId;
    }

    /** 主动登出：先通知服务端作废令牌与会话，再清理本地状态。 */
    function logout() {
        if (state.loggedIn) {
            send(T.LOGOUT_REQ, {});
        } else {
            clearSession();
            showAuth();
        }
    }

    function onLogoutResp(payload) {
        clearSession();
        showAuth(payload.success ? '已安全退出' : null);
        state.manualClose = true;
        if (state.ws) {
            state.ws.close();
        }
        setTimeout(connect, 300);
    }

    /* ======================== 数据拉取 ======================== */

    function refreshConversations() {
        setListStatus('加载会话…');
        send(T.CONVERSATION_LIST_REQ, {});
    }

    function refreshFriends() {
        send(T.FRIEND_LIST_REQ, {});
    }

    function refreshRequests() {
        send(T.FRIEND_REQ_LIST, {});
    }

    function refreshGroups() {
        send(T.GROUP_LIST_REQ, {});
    }

    function doSearch(keyword) {
        if (!keyword) {
            state.searchResults = [];
            state.view = 'chat';
            renderList();
            return;
        }
        state.view = 'search';
        setListStatus('搜索中…');
        send(T.USER_SEARCH_REQ, { keyword: keyword, limit: 30 });
    }

    /* ======================== 服务端数据回调 ======================== */

    function onConversationList(payload) {
        state.conversations = payload.conversations || [];
        // 用会话里的在线标记初始化在线表，随后由 STATUS_NOTIFY 增量更新
        state.conversations.forEach(function (c) {
            if (!c.group) {
                state.onlineMap[c.peerId] = !!c.online;
            }
        });
        setListStatus('');
        if (state.view === 'chat') {
            renderList();
        }
        renderChatHeader(state.activePeer);
    }

    function onFriendList(payload) {
        state.friends = payload.friends || [];
        state.friends.forEach(function (f) {
            state.onlineMap[f.qqId] = !!f.online;
        });
        updateRequestBadge(payload.pendingRequestCount || 0);
        if (state.view === 'friends') {
            renderList();
        }
        renderChatHeader(state.activePeer);
    }

    function onRequestList(payload) {
        state.requests = {
            received: payload.received || [],
            sent: payload.sent || [],
            pendingCount: payload.pendingCount || 0
        };
        updateRequestBadge(state.requests.pendingCount);
        if (state.view === 'requests') {
            renderList();
        }
    }

    function onGroupList(payload) {
        state.groups = payload.groups || [];
        if (state.view === 'groups') {
            renderList();
        }
    }

    function onGroupCreateResp(payload) {
        if (payload.success) {
            setMessage('group-msg', '创建成功');
            toast('群「' + (payload.name || '') + '」创建成功');
            refreshGroups();
            refreshConversations();
            setTimeout(hideModals, 600);
        } else {
            setMessage('group-msg', payload.message || '创建失败', true);
        }
    }

    function onSearchResp(payload) {
        state.searchResults = payload.users || [];
        setListStatus('');
        renderList();
    }

    function onProfileResp(payload) {
        if (payload.success) {
            state.me.nickname = payload.nickname || state.me.nickname;
            state.me.signature = payload.signature || '';
            state.me.avatarUrl = payload.avatarUrl || '';
            renderMe();
            setMessage('profile-msg', '已保存');
            toast('资料已更新');
            setTimeout(hideModals, 600);
        } else {
            setMessage('profile-msg', payload.message || '保存失败', true);
        }
    }

    function onRequestHandled(payload) {
        if (payload.success) {
            toast(payload.accepted ? '已同意好友申请' : '已拒绝好友申请');
            refreshRequests();
            refreshFriends();
            refreshConversations();
        } else {
            toast(payload.message || '操作失败', true);
        }
    }

    function onFriendRequestNotify(payload) {
        var who = payload.fromNickname || payload.fromId || '有人';
        toast(who + ' 请求添加你为好友');
        refreshRequests();
    }

    function onFriendUpdate(payload) {
        // 好友关系或群关系发生变化：重新拉取真实数据
        refreshFriends();
        refreshConversations();
        refreshRequests();
        refreshGroups();
        if (payload && payload.action === 'group-created') {
            toast('你被加入新群：' + (payload.name || ''));
        }
    }

    function onStatusNotify(payload) {
        if (!payload.qqId) {
            return;
        }
        state.onlineMap[payload.qqId] = !!payload.online;
        state.friends.forEach(function (f) {
            if (f.qqId === payload.qqId) {
                f.online = !!payload.online;
            }
        });
        state.conversations.forEach(function (c) {
            if (c.peerId === payload.qqId) {
                c.online = !!payload.online;
            }
        });
        if (state.view === 'chat' || state.view === 'friends') {
            renderList();
        }
        renderChatHeader(state.activePeer);
    }

    function updateRequestBadge(count) {
        var badge = $('nav-requests-badge');
        if (count > 0) {
            badge.textContent = count > 99 ? '99+' : String(count);
            badge.classList.remove('hidden');
        } else {
            badge.classList.add('hidden');
        }
    }

    /* ======================== 列表渲染 ======================== */

    /** 根据当前视图渲染左侧列表（含空态提示）。 */
    function renderList() {
        var list = $('list');
        list.innerHTML = '';
        if (state.view === 'chat') {
            renderConversations(list);
        } else if (state.view === 'friends') {
            renderFriends(list);
        } else if (state.view === 'requests') {
            renderRequests(list);
        } else if (state.view === 'groups') {
            renderGroups(list);
        } else if (state.view === 'search') {
            renderSearch(list);
        }
    }

    /** 空态提示行。 */
    function emptyRow(text) {
        var li = el('li', 'empty');
        li.textContent = text;
        return li;
    }

    function renderConversations(list) {
        updateChatBadge();
        if (!state.conversations.length) {
            list.appendChild(emptyRow('还没有任何会话\n用「＋」发起会话，或等好友先来消息'));
            return;
        }
        state.conversations.forEach(function (conv) {
            var li = el('li', 'item' + (isActive(conv.peerId) ? ' active' : ''));
            li.appendChild(el('div', 'avatar', avatarText(conv.peerName, conv.peerId)));

            var body = el('div', 'item-body');
            var top = el('div', 'item-top');
            top.appendChild(el('div', 'item-name', (conv.pinned ? '📌 ' : '') + (conv.peerName || conv.peerId)));
            top.appendChild(el('div', 'item-time', formatTime(conv.timestamp)));
            body.appendChild(top);

            var bottom = el('div', 'item-bottom');
            var preview = conv.lastContent || '';
            if (conv.group) {
                preview = (conv.lastFromMe ? '我: ' : '') + preview;
            }
            bottom.appendChild(el('div', 'item-sub', preview));
            if (conv.unread > 0) {
                bottom.appendChild(el('span', 'badge', conv.unread > 99 ? '99+' : String(conv.unread)));
            } else if (!conv.group) {
                bottom.appendChild(el('span', 'online-dot' + (conv.online ? ' on' : '')));
            }
            body.appendChild(bottom);
            li.appendChild(body);

            li.addEventListener('click', function () {
                openConversation({
                    peerId: conv.peerId,
                    peerName: conv.peerName || conv.peerId,
                    group: !!conv.group,
                    pinned: !!conv.pinned
                });
            });
            list.appendChild(li);
        });
    }

    function renderFriends(list) {
        if (!state.friends.length) {
            list.appendChild(emptyRow('还没有好友\n「＋」可以按 QQ 号发起好友申请'));
            return;
        }
        state.friends.forEach(function (friend) {
            var li = el('li', 'item' + (isActive(friend.qqId) ? ' active' : ''));
            li.appendChild(el('div', 'avatar', avatarText(friend.nickname, friend.qqId)));

            var body = el('div', 'item-body');
            var top = el('div', 'item-top');
            top.appendChild(el('div', 'item-name', friend.nickname || friend.qqId));
            top.appendChild(el('div', 'item-time', friend.qqId));
            body.appendChild(top);

            var bottom = el('div', 'item-bottom');
            bottom.appendChild(el('div', 'item-sub', friend.signature || ''));
            if (friend.unread > 0) {
                bottom.appendChild(el('span', 'badge', String(friend.unread)));
            }
            bottom.appendChild(el('span', 'online-dot' + (friend.online ? ' on' : '')));
            body.appendChild(bottom);
            li.appendChild(body);

            var del = el('button', 'item-del', '✕');
            del.title = '删除好友';
            del.addEventListener('click', function (ev) {
                ev.stopPropagation();
                removeFriend(friend.qqId);
            });
            li.appendChild(del);

            li.addEventListener('click', function () {
                openConversation({
                    peerId: friend.qqId,
                    peerName: friend.nickname || friend.qqId,
                    group: false,
                    pinned: false
                });
            });
            list.appendChild(li);
        });
    }

    function renderRequests(list) {
        var received = state.requests.received || [];
        var pending = received.filter(function (r) {
            return r.status === 0;
        });
        if (!received.length) {
            list.appendChild(emptyRow('没有收到任何好友申请'));
            return;
        }
        if (!pending.length) {
            list.appendChild(emptyRow('暂无待处理的申请'));
        }
        received.forEach(function (req) {
            var li = el('li', 'item request-item');
            li.appendChild(el('div', 'avatar', avatarText(req.peerNickname, req.peerId)));

            var body = el('div', 'item-body');
            var top = el('div', 'item-top');
            top.appendChild(el('div', 'item-name', req.peerNickname || req.peerId));
            top.appendChild(el('div', 'item-time',
                formatTime(req.createdAt ? Date.parse(req.createdAt) : null)));
            body.appendChild(top);

            var bottom = el('div', 'item-bottom');
            bottom.appendChild(el('div', 'item-sub', req.peerId));
            body.appendChild(bottom);
            li.appendChild(body);

            if (req.status === 0) {
                var actions = el('div', 'req-actions');
                var ok = el('button', 'req-btn req-ok', '同意');
                ok.addEventListener('click', function (ev) {
                    ev.stopPropagation();
                    send(T.FRIEND_REQ_HANDLE, { requestId: req.id, accept: true });
                });
                var no = el('button', 'req-btn req-no', '拒绝');
                no.addEventListener('click', function (ev) {
                    ev.stopPropagation();
                    send(T.FRIEND_REQ_HANDLE, { requestId: req.id, accept: false });
                });
                actions.appendChild(ok);
                actions.appendChild(no);
                li.appendChild(actions);
            } else {
                li.appendChild(el('div', 'req-status', req.statusText || ''));
            }
            list.appendChild(li);
        });
    }

    function renderGroups(list) {
        // 顶部提供「创建群聊」入口（群视图本身没有独立工具栏）
        var createRow = el('li', 'item create-item');
        createRow.appendChild(el('div', 'avatar', '＋'));
        var createBody = el('div', 'item-body');
        createBody.appendChild(el('div', 'item-name', '创建群聊'));
        createBody.appendChild(el('div', 'item-sub', '邀请好友一起聊'));
        createRow.appendChild(createBody);
        createRow.addEventListener('click', function () {
            $('g-name').value = '';
            $('g-members').value = '';
            showModal('modal-group');
        });
        list.appendChild(createRow);

        if (!state.groups.length) {
            list.appendChild(emptyRow('还没有加入任何群'));
            return;
        }
        state.groups.forEach(function (group) {
            var li = el('li', 'item' + (isActive(String(group.groupId)) ? ' active' : ''));
            li.appendChild(el('div', 'avatar', avatarText(group.name, String(group.groupId))));

            var body = el('div', 'item-body');
            var top = el('div', 'item-top');
            top.appendChild(el('div', 'item-name', group.name));
            top.appendChild(el('div', 'item-time', group.isOwner ? '群主' : '成员'));
            body.appendChild(top);
            body.appendChild(el('div', 'item-sub', group.memberCount + ' 位成员 · ' + group.groupId));
            li.appendChild(body);

            li.addEventListener('click', function () {
                openConversation({
                    peerId: String(group.groupId),
                    peerName: group.name,
                    group: true,
                    pinned: false
                });
            });
            list.appendChild(li);
        });
    }

    function renderSearch(list) {
        if (!state.searchResults.length) {
            list.appendChild(emptyRow('没有找到匹配的用户'));
            return;
        }
        state.searchResults.forEach(function (user) {
            var li = el('li', 'item');
            li.appendChild(el('div', 'avatar', avatarText(user.nickname, user.qqId)));

            var body = el('div', 'item-body');
            var top = el('div', 'item-top');
            top.appendChild(el('div', 'item-name', user.nickname || user.qqId));
            top.appendChild(el('div', 'item-time', user.qqId));
            body.appendChild(top);
            var bottom = el('div', 'item-bottom');
            bottom.appendChild(el('div', 'item-sub', user.signature || ''));
            bottom.appendChild(el('span', 'online-dot' + (user.online ? ' on' : '')));
            body.appendChild(bottom);
            li.appendChild(body);

            if (!user.isSelf) {
                var action = el('button', 'req-btn', user.isFriend ? '发消息' : '加好友');
                action.addEventListener('click', function (ev) {
                    ev.stopPropagation();
                    if (user.isFriend) {
                        openConversation({
                            peerId: user.qqId,
                            peerName: user.nickname || user.qqId,
                            group: false,
                            pinned: false
                        });
                    } else {
                        send(T.FRIEND_ADD_REQ, { qqId: user.qqId, message: '你好，我想加你为好友' });
                    }
                });
                li.appendChild(action);
            }
            list.appendChild(li);
        });
    }

    function isActive(peerId) {
        return !!state.activePeer && state.activePeer.peerId === peerId;
    }

    /** 左侧导航「会话」角标 = 各会话未读数之和。 */
    function updateChatBadge() {
        var total = state.conversations.reduce(function (sum, c) {
            return sum + (c.unread || 0);
        }, 0);
        var badge = $('nav-chat-badge');
        if (total > 0) {
            badge.textContent = total > 99 ? '99+' : String(total);
            badge.classList.remove('hidden');
        } else {
            badge.classList.add('hidden');
        }
    }

    /* ======================== 会话与消息 ======================== */

    /**
     * 打开一个会话：切换标题、拉取历史、上报已读。
     * 历史从服务端按游标分页获取，因此刷新页面后内容依然完整。
     */
    function openConversation(peer) {
        var peerId = String(peer.peerId);
        state.activePeer = {
            peerId: peerId,
            peerName: peer.peerName || peerId,
            group: !!peer.group,
            pinned: !!peer.pinned
        };
        // 会话切换后清除该会话的未读角标（等待服务端确认后再刷新列表）
        state.conversations.forEach(function (c) {
            if (c.peerId === peerId) {
                c.unread = 0;
            }
        });
        renderList();
        renderChatHeader(state.activePeer);
        loadHistory(peerId, null);
    }

    function renderChatHeader(peer) {
        var pinBtn = $('btn-pin');
        var clearBtn = $('btn-clear-chat');
        if (!peer) {
            $('peer-avatar').textContent = '?';
            $('peer-name').textContent = '选择一个会话';
            $('peer-sub').textContent = '';
            pinBtn.classList.add('hidden');
            clearBtn.classList.add('hidden');
            return;
        }
        $('peer-avatar').textContent = avatarText(peer.peerName, peer.peerId);
        $('peer-name').textContent = peer.peerName;
        var online = state.onlineMap[peer.peerId];
        $('peer-sub').textContent = peer.group
            ? ('群聊 · ' + peer.peerId)
            : (online === true ? '在线' : (online === false ? '离线' : ''));
        pinBtn.classList.remove('hidden');
        pinBtn.textContent = peer.pinned ? '📍' : '📌';
        clearBtn.classList.remove('hidden');
    }

    /**
     * 拉取历史消息。
     *
     * @param {string} peerId 对端 / 群号
     * @param {number|null} beforeMsgId 游标；null 表示最新一页
     */
    function loadHistory(peerId, beforeMsgId) {
        if (beforeMsgId === null || beforeMsgId === undefined) {
            setListStatus('');
            $('messages').innerHTML = '<div class="empty-tip">加载聊天记录…</div>';
        }
        send(T.CHAT_HISTORY_REQ, {
            peerId: peerId,
            beforeMsgId: beforeMsgId,
            limit: 30,
            group: !!(state.activePeer && state.activePeer.group)
        });
    }

    function onHistory(payload) {
        var peerId = String(payload.peerId);
        var incoming = payload.messages || [];
        var isActivePeer = state.activePeer && state.activePeer.peerId === peerId;

        var existing = state.messages[peerId] || [];
        var seen = {};
        existing.forEach(function (m) {
            seen[m.msgId] = true;
        });
        var merged = incoming.filter(function (m) {
            return !seen[m.msgId];
        }).concat(existing);
        merged.sort(function (a, b) {
            return (a.msgId || 0) - (b.msgId || 0);
        });
        state.messages[peerId] = merged;

        if (!isActivePeer) {
            return;
        }
        renderMessages(peerId);
        // 打开会话即视为已读：上报位点，让服务端更新未读状态
        var last = merged.length ? merged[merged.length - 1].msgId : null;
        if (last) {
            send(T.MSG_READ_REQ, { peerId: peerId, lastMsgId: last });
        }
        refreshConversations();
    }

    /** 整体重绘消息区（保证顺序与"加载更早"按钮一致）。 */
    function renderMessages(peerId) {
        var box = $('messages');
        box.innerHTML = '';
        var list = state.messages[peerId] || [];
        if (!list.length) {
            var tip = el('div', 'empty-tip');
            tip.textContent = '还没有聊天记录，打个招呼吧 👋';
            box.appendChild(tip);
            return;
        }
        var more = el('button', 'load-more', '↑ 加载更早的消息');
        more.addEventListener('click', function () {
            var first = list[0];
            if (first) {
                loadHistory(peerId, first.msgId);
            }
        });
        box.appendChild(more);

        list.forEach(function (msg) {
            box.appendChild(buildMessageNode(peerId, msg));
        });
        scrollToBottom();
    }

    /**
     * 构造一条消息气泡。
     *
     * @param {string} peerId 会话对象
     * @param {object} msg 消息（含 pending / failed 等本地态）
     * @returns {HTMLElement}
     */
    function buildMessageNode(peerId, msg) {
        var mine = state.me && msg.fromId === state.me.qqId;
        var wrap = el('div', 'msg ' + (mine ? 'msg-mine' : 'msg-theirs'));
        wrap.dataset.clientMsgId = msg.clientMsgId || '';
        wrap.dataset.msgId = msg.msgId || '';

        wrap.appendChild(el('div', 'bubble', msg.content));

        var meta = el('div', 'msg-meta');
        if (msg.pending) {
            meta.textContent = '发送中…';
        } else if (msg.failed) {
            meta.textContent = '⚠ 发送失败';
            wrap.classList.add('msg-failed');
            var retry = el('button', 'retry-btn', '重试');
            retry.addEventListener('click', function () {
                resendMessage(peerId, msg);
            });
            wrap.appendChild(retry);
        } else {
            meta.textContent = formatTime(msg.timestamp);
        }
        wrap.appendChild(meta);
        return wrap;
    }

    function scrollToBottom() {
        var box = $('messages');
        box.scrollTop = box.scrollHeight;
    }

    /** 发送当前输入框中的消息（乐观渲染 → 等待 MSG_ACK 确认）。 */
    function sendCurrentMessage() {
        var input = $('input');
        var text = (input.value || '').trim();
        if (!text) {
            return;
        }
        if (!state.activePeer) {
            toast('请先选择一个会话', true);
            return;
        }
        if (text.length > 4000) {
            toast('消息过长（最多 4000 字）', true);
            return;
        }
        var peer = state.activePeer;
        var clientMsgId = newClientMsgId();
        var optimistic = {
            msgId: null,
            fromId: state.me.qqId,
            toId: peer.peerId,
            content: text,
            timestamp: Date.now(),
            clientMsgId: clientMsgId,
            pending: true,
            group: peer.group
        };
        var bucket = state.messages[peer.peerId] || [];
        bucket.push(optimistic);
        state.messages[peer.peerId] = bucket;
        renderMessages(peer.peerId);

        var sent = peer.group
            ? send(T.GROUP_CHAT, { receiverId: peer.peerId, content: text, clientMsgId: clientMsgId })
            : send(T.PRIVATE_CHAT, { receiverId: peer.peerId, content: text, clientMsgId: clientMsgId });

        if (!sent) {
            optimistic.pending = false;
            optimistic.failed = true;
            renderMessages(peer.peerId);
            return;
        }
        input.value = '';
        autoGrow(input);
        updateSendButton();
    }

    /** 重发失败消息（沿用原 clientMsgId，服务端幂等去重不会产生重复记录）。 */
    function resendMessage(peerId, msg) {
        msg.failed = false;
        msg.pending = true;
        renderMessages(peerId);
        var peer = state.activePeer;
        var sent = peer && peer.group
            ? send(T.GROUP_CHAT, { receiverId: peerId, content: msg.content, clientMsgId: msg.clientMsgId })
            : send(T.PRIVATE_CHAT, { receiverId: peerId, content: msg.content, clientMsgId: msg.clientMsgId });
        if (!sent) {
            msg.pending = false;
            msg.failed = true;
            renderMessages(peerId);
        }
    }

    /** 发送回执：把乐观气泡替换为服务端确认过的消息。 */
    function onMsgAck(payload) {
        var clientMsgId = payload.clientMsgId;
        if (!clientMsgId) {
            return;
        }
        var peerIds = Object.keys(state.messages);
        for (var p = 0; p < peerIds.length; p++) {
            var peerId = peerIds[p];
            var list = state.messages[peerId];
            for (var i = 0; i < list.length; i++) {
                if (list[i].clientMsgId === clientMsgId) {
                    list[i].msgId = payload.msgId;
                    list[i].timestamp = payload.timestamp || list[i].timestamp;
                    list[i].pending = false;
                    list[i].failed = false;
                    if (state.activePeer && state.activePeer.peerId === peerId) {
                        renderMessages(peerId);
                    }
                    return;
                }
            }
        }
    }

    /** 收到别人发来的消息（私聊或群聊）。 */
    function onIncomingMessage(frame, payload, isGroup) {
        var peerId = isGroup ? String(frame.receiverId) : String(frame.senderId);
        // 聊天正文在 content 里；服务端对纯文本会原样透传（非 JSON）
        var text = (typeof frame.content === 'string' && frame.content) ? frame.content : (payload.text || '');
        var msg = {
            msgId: frame.msgId || null,
            fromId: frame.senderId,
            toId: frame.receiverId,
            content: text,
            timestamp: frame.timestamp || Date.now(),
            clientMsgId: frame.clientMsgId || null,
            group: !!isGroup
        };
        var bucket = state.messages[peerId] || [];
        var duplicated = msg.msgId && bucket.some(function (m) {
            return m.msgId === msg.msgId;
        });
        if (duplicated) {
            // 历史拉取已包含该条，避免重复渲染
            return;
        }
        bucket.push(msg);
        bucket.sort(function (a, b) {
            return (a.msgId || Number.MAX_SAFE_INTEGER) - (b.msgId || Number.MAX_SAFE_INTEGER);
        });
        state.messages[peerId] = bucket;

        if (state.activePeer && state.activePeer.peerId === peerId) {
            renderMessages(peerId);
            if (msg.msgId) {
                send(T.MSG_READ_REQ, { peerId: peerId, lastMsgId: msg.msgId });
            }
        } else {
            toast('新消息：' + text.substring(0, 24));
        }
        refreshConversations();
    }

    /** 已读位点确认后归零本地未读角标。 */
    function onReadResp(payload) {
        if (!payload.success) {
            return;
        }
        state.conversations.forEach(function (c) {
            if (c.peerId === payload.peerId) {
                c.unread = 0;
            }
        });
        updateChatBadge();
    }

    /* ======================== 好友与群操作 ======================== */

    function removeFriend(qqId) {
        if (!window.confirm('确定删除好友 ' + qqId + ' 吗？')) {
            return;
        }
        send(T.FRIEND_REMOVE_REQ, { qqId: qqId });
    }

    function applyConversationAction(action) {
        if (!state.activePeer) {
            return;
        }
        send(T.CONV_UPDATE_REQ, { peerId: state.activePeer.peerId, action: action });
        if (action === 'hide') {
            state.activePeer = null;
            $('messages').innerHTML = '';
            renderChatHeader(null);
        }
    }

    /* ======================== 弹窗与视图切换 ======================== */

    var modalAction = 'add';

    function showModal(id) {
        hideModals();
        $(id).classList.remove('hidden');
    }

    function hideModals() {
        ['modal', 'modal-profile', 'modal-group'].forEach(function (id) {
            $(id).classList.add('hidden');
        });
        setMessage('modal-msg', '');
        setMessage('profile-msg', '');
        setMessage('group-msg', '');
    }

    function submitModal() {
        var qqId = $('modal-input').value.trim();
        if (!qqId) {
            setMessage('modal-msg', '请输入对方 QQ 号', true);
            return;
        }
        if (modalAction === 'add') {
            send(T.FRIEND_ADD_REQ, { qqId: qqId, message: '你好，我想加你为好友' });
        } else {
            // 发起会话：直接打开会话并拉取历史（不要求先成为好友）
            hideModals();
            openConversation({ peerId: qqId, peerName: qqId, group: false, pinned: false });
        }
    }

    function switchView(view) {
        state.view = view;
        ['nav-chat', 'nav-friends', 'nav-requests', 'nav-groups'].forEach(function (id) {
            $(id).classList.remove('active');
        });
        if (view === 'chat') {
            $('nav-chat').classList.add('active');
            refreshConversations();
        } else if (view === 'friends') {
            $('nav-friends').classList.add('active');
            refreshFriends();
        } else if (view === 'requests') {
            $('nav-requests').classList.add('active');
            refreshRequests();
        } else if (view === 'groups') {
            $('nav-groups').classList.add('active');
            refreshGroups();
        }
        renderList();
    }

    function autoGrow(textarea) {
        textarea.style.height = 'auto';
        textarea.style.height = Math.min(textarea.scrollHeight, 140) + 'px';
    }

    function updateSendButton() {
        var text = ($('input').value || '').trim();
        $('btn-send').disabled = !text || !state.activePeer;
    }

    /* ======================== 事件绑定 ======================== */

    function bindEvents() {
        $('tab-login').addEventListener('click', function () {
            switchAuthMode('login');
        });
        $('tab-register').addEventListener('click', function () {
            switchAuthMode('register');
        });
        $('auth-form').addEventListener('submit', submitAuth);

        $('btn-logout').addEventListener('click', logout);

        $('btn-profile').addEventListener('click', function () {
            if (!state.me) {
                return;
            }
            $('p-nickname').value = state.me.nickname || '';
            $('p-signature').value = state.me.signature || '';
            $('p-avatar').value = state.me.avatarUrl || '';
            showModal('modal-profile');
        });
        $('p-close').addEventListener('click', hideModals);
        $('profile-form').addEventListener('submit', function (event) {
            event.preventDefault();
            var nickname = $('p-nickname').value.trim();
            var signature = $('p-signature').value;
            var avatar = $('p-avatar').value.trim();
            if (!nickname) {
                setMessage('profile-msg', '昵称不能为空', true);
                return;
            }
            send(T.PROFILE_UPDATE_REQ, {
                nickname: nickname,
                signature: signature,
                avatarUrl: avatar
            });
        });

        $('btn-add').addEventListener('click', function () {
            modalAction = 'add';
            $('m-add').classList.add('active');
            $('m-chat').classList.remove('active');
            $('modal-title').textContent = '添加好友';
            $('modal-input').value = '';
            showModal('modal');
        });
        $('m-add').addEventListener('click', function () {
            modalAction = 'add';
            $('m-add').classList.add('active');
            $('m-chat').classList.remove('active');
            $('modal-title').textContent = '添加好友';
        });
        $('m-chat').addEventListener('click', function () {
            modalAction = 'chat';
            $('m-chat').classList.add('active');
            $('m-add').classList.remove('active');
            $('modal-title').textContent = '发起会话';
        });
        $('modal-close').addEventListener('click', hideModals);
        $('modal-form').addEventListener('submit', function (event) {
            event.preventDefault();
            submitModal();
        });

        $('g-close').addEventListener('click', hideModals);
        $('group-form').addEventListener('submit', function (event) {
            event.preventDefault();
            var name = $('g-name').value.trim();
            if (!name) {
                setMessage('group-msg', '请填写群名称', true);
                return;
            }
            var members = ($('g-members').value || '')
                .split(',')
                .map(function (s) { return s.trim(); })
                .filter(function (s) { return s.length > 0; });
            send(T.GROUP_CREATE_REQ, { name: name, members: members });
        });

        $('nav-chat').addEventListener('click', function () { switchView('chat'); });
        $('nav-friends').addEventListener('click', function () { switchView('friends'); });
        $('nav-requests').addEventListener('click', function () { switchView('requests'); });
        $('nav-groups').addEventListener('click', function () { switchView('groups'); });

        $('search').addEventListener('keydown', function (event) {
            if (event.key === 'Enter') {
                event.preventDefault();
                doSearch($('search').value.trim());
            } else if (event.key === 'Escape') {
                $('search').value = '';
                switchView('chat');
            }
        });

        var input = $('input');
        input.addEventListener('input', function () {
            autoGrow(input);
            updateSendButton();
        });
        input.addEventListener('keydown', function (event) {
            if (event.key === 'Enter' && !event.shiftKey) {
                event.preventDefault();
                sendCurrentMessage();
            }
        });
        $('btn-send').addEventListener('click', sendCurrentMessage);

        $('btn-pin').addEventListener('click', function () {
            if (!state.activePeer) {
                return;
            }
            var next = !state.activePeer.pinned;
            applyConversationAction(next ? 'pin' : 'unpin');
            state.activePeer.pinned = next;
            renderChatHeader(state.activePeer);
        });
        $('btn-clear-chat').addEventListener('click', function () {
            if (!state.activePeer) {
                return;
            }
            if (!window.confirm('删除该会话？仅从你的列表中移除，不影响对方的聊天记录。')) {
                return;
            }
            applyConversationAction('hide');
        });

        // 弹窗遮罩点击与 Esc 关闭
        ['modal', 'modal-profile', 'modal-group'].forEach(function (id) {
            $(id).addEventListener('click', function (event) {
                if (event.target === $(id)) {
                    hideModals();
                }
            });
        });
        document.addEventListener('keydown', function (event) {
            if (event.key === 'Escape') {
                hideModals();
            }
        });
    }

    /* ======================== 启动 ======================== */

    function init() {
        bindEvents();
        hideModals();
        renderChatHeader(null);
        updateSendButton();

        var lastUser = localStorage.getItem('chat.lastUser');
        if (lastUser) {
            $('in-qq').value = lastUser;
        }
        // 有令牌时连接成功后会自动免密登录；没有则停在登录界面
        connect();
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
