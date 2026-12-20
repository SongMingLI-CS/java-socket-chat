export const keyFor = (id, group = false) => (group ? 'g:' : 'p:') + id;
export const unique = () => crypto.randomUUID();
const requestKey = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i;

// This tab keeps only opaque send IDs. The server always scopes lookups to the authenticated user.
export function pendingKeys(raw) {
  try {
    const items = JSON.parse(raw);
    if (Array.isArray(items)) return new Set(items.filter(v=>typeof v==='string' && requestKey.test(v)).slice(-100));
  } catch { /* Ignore a broken storage entry. */ }
  return new Set();
}
export function confirmedReceipt(reply, key, user) {
  const row = reply?.message;
  return reply?.found === true && reply.clientMsgId === key && row?.clientMsgId === key &&
    row.fromId === user && Number.isSafeInteger(row.msgId) && row.msgId > 0;
}
export const sameRoom = (m, room, me) => room.group
  ? m.msgType === 'GROUP_CHAT' && String(m.toId) === room.id
  : m.msgType === 'PRIVATE_CHAT' && (m.fromId === me && m.toId === room.id || m.toId === me && m.fromId === room.id);
export function normalize(text) {
  const cleaned = text.replace(/^[\u0000-\u0020]+|[\u0000-\u0020]+$/g,'');
  if (cleaned.length > 4000) throw Error('消息最多 4000 个字符');
  const value = cleaned.replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f-\u009f]/g,'')
    .replace(/^[\u0000-\u0020]+|[\u0000-\u0020]+$/g,'');
  if (/[\uD800-\uDFFF]/u.test(value)) throw Error('消息含有无效字符');
  if (!value || !value.trim()) throw Error('消息不能为空');
  return value;
}

// Keep one bounded history window. Older and newer pages remain available on the server.
export const WINDOW_SIZE = 240;
const MAX_FORWARD_PAGES = 4;

// Only server history pages can advance a contiguous read position. Live pushes can arrive in any order.
export class Timeline {
  constructor(id, group, me) {
    this.id = String(id);
    this.group = !!group;
    this.key = keyFor(id, group);
    this.me = me;
    this.membershipId = '0';
    this.floor = 0;
    this.saved = new Map();
    this.outgoing = new Map();
    this.draft = '';
    this.quote = '';
    this.members = new Map();
    this.through = 0;
    this.read = 0;
    this.older = false;
    this.newer = false;
    this.started = false;
    this.syncing = false;
    this.dirty = false;
    this.gap = true;
    this.separator = 0;
    this.aborted = false;
    this.syncTimer = 0;
    this.readTimer = 0;
  }
  belongsTo(team) {
    return this.group && team && String(team.groupId) === this.id &&
      (team.membershipId ?? '0') === this.membershipId && (team.visibleAfterMsgId ?? 0) === this.floor;
  }
  submit(content) {
    const record = {fromId:this.me, toId:this.id, clientMsgId:unique(), content:normalize(content),
      timestamp:Date.now(), attempts:0, msgType:this.group?'GROUP_CHAT':'PRIVATE_CHAT', state:'sending'};
    this.outgoing.set(record.clientMsgId,record);
    return record;
  }
  merge(message, history = false) {
    if (!message || !sameRoom(message,this,this.me) || !Number.isSafeInteger(message.msgId) || message.msgId <= this.floor)
      throw Error('消息与当前会话不一致，请重新同步');
    const stored = this.saved.get(message.msgId);
    if (stored && (stored.content !== message.content || stored.fromId !== message.fromId ||
        stored.toId !== message.toId || stored.clientMsgId !== message.clientMsgId)) {
      throw Error('历史记录与已保存内容不一致，请重新同步');
    }
    const pending = message.fromId === this.me && this.outgoing.get(message.clientMsgId);
    if (pending && pending.content === message.content) this.outgoing.delete(message.clientMsgId);
    if (stored) return;
    // Keep a paged-out tail out of the DOM, even when an ACK or a late push arrives.
    if (!history && (this.newer || (this.older && this.oldest && message.msgId < this.oldest))) return;
    this.saved.set(message.msgId, {...message, state:'saved'});
    if (!history && this.saved.size > WINDOW_SIZE) this.trim(false);
  }
  trim(keepHead) {
    const excess = this.saved.size - WINDOW_SIZE;
    if (excess <= 0) return;
    const ids = [...this.saved.keys()].sort((a,b)=>a-b);
    for (const id of keepHead ? ids.slice(WINDOW_SIZE) : ids.slice(0,excess)) this.saved.delete(id);
    if (keepHead) {
      this.through = Math.min(this.through,ids[WINDOW_SIZE-1]);
      this.newer = this.gap = true;
    } else this.older = true;
  }
  acknowledge(ack) {
    const record = this.outgoing.get(ack.clientMsgId);
    if (!record || ack.group !== this.group || String(ack.peerId) !== this.id ||
        !Number.isSafeInteger(ack.msgId) || ack.msgId <= 0 || !Number.isFinite(ack.timestamp)) return false;
    this.merge({...record, msgId:ack.msgId, timestamp:ack.timestamp});
    return true;
  }
  fail(tag, state, reason) {
    const record = this.outgoing.get(tag);
    if (record) Object.assign(record, {state,reason});
  }
  get entries() {
    return [...this.saved.values()].sort((a,b)=>a.msgId-b.msgId).concat([...this.outgoing.values()]);
  }
  get oldest() {
    let first = Infinity;
    for (const id of this.saved.keys()) first = Math.min(first,id);
    return first === Infinity ? null : first;
  }
  ingest(page, mode) {
    if (String(page.peerId) !== this.id || page.group !== this.group || !Array.isArray(page.messages))
      throw Error('历史记录响应不匹配');
    let prior = mode === 'forward' ? this.through : 0;
    for (const m of page.messages) {
      if (m.msgId <= Math.max(prior,this.floor) || !sameRoom(m,this,this.me) || !Number.isSafeInteger(m.msgId))
        throw Error('历史记录顺序错误，请重新同步');
      prior = m.msgId;
    }
    if (mode === 'older' && this.oldest && prior >= this.oldest)
      throw Error('历史记录位置不匹配，请重新同步');
    for (const m of page.messages) this.merge(m,true);
    if (mode !== 'forward') this.older = page.hasMore;
    this.trim(mode === 'older');
    if (mode !== 'older') {
      for (const m of page.messages) this.through = Math.max(this.through,m.msgId);
      this.started = true;
    }
  }
  async sync(fetchPage, firstUnread = 0, show = () => {}, action = 'auto') {
    if (this.aborted || (this.newer && action === 'auto' && !this.syncing)) return;
    this.dirty = true;
    this.gap = true;
    if (this.syncing || this.loading) return;
    this.syncing = true;
    let budget = MAX_FORWARD_PAGES;
    try {
      do {
        this.dirty = false;
        if (!this.started || action === 'latest') {
          const latest = await fetchPage({});
          if (this.aborted) return;
          // A jump is an explicit user choice. Never discard a page before its replacement arrives.
          const jumping = action === 'latest';
          if (jumping) {
            this.saved.clear();
            this.through = 0;
            this.newer = false;
            action = 'auto';
          }
          this.ingest(latest,'latest');
          const anchor = jumping ? 0 : latest.firstUnreadId || firstUnread;
          this.separator = anchor;
          if (anchor && this.older && anchor < this.oldest) {
            // Do not display the latest page across an unfilled gap.
            this.through = anchor - 1;
            this.saved.clear();
            this.newer = true;
          } else show();
        }
        do {
          const cursor = this.through;
          const page = await fetchPage({afterMsgId:cursor});
          if (this.aborted) return;
          this.ingest(page,'forward');
          if (page.hasMore && cursor >= this.through) throw Error('同步位置没有前进，请重试');
          this.newer = !!page.hasMore;
          if (page.messages.length) show();
          if (--budget === 0 && (this.newer || this.dirty)) {
            this.newer = true;
            return;
          }
        } while (this.newer);
      } while (this.dirty);
      this.gap = false;
    } finally { this.syncing = false; }
  }
  get readCandidate() {
    if (this.gap || this.newer || this.loading || this.dirty || this.syncing || this.aborted || this.through <= this.read) return 0;
    return this.through;
  }
}

export function frameFor(type, payload, tag, receiverId) {
  const text = type === 'PRIVATE_CHAT' || type === 'GROUP_CHAT';
  if (text && typeof payload !== 'string') throw Error('正文必须是纯文本');
  return {type, receiverId, clientMsgId:tag, content:text ? payload : JSON.stringify(payload), timestamp:Date.now()};
}

export class RequestError extends Error {
  constructor(message, code = 'UNKNOWN') { super(message); this.code = code; }
}

export class Wire {
  constructor(push, disconnected) {
    this.push = push;
    this.disconnected = disconnected;
    this.requests = new Map();
    this.generation = 0;
  }
  get online() { return this.socket?.readyState === WebSocket.OPEN; }
  async connect() {
    if (this.online) return;
    if (this.opening) return this.opening;
    const epoch = ++this.generation;
    const host = location.hostname;
    const url = location.protocol === 'https:' ? 'wss://' + location.host + '/ws' :
      ['localhost','127.0.0.1'].includes(host) ? 'ws://' + host + ':' + (globalThis.CHAT_WS_PORT || 18089) : '';
    if (!url) throw new RequestError('请使用本机地址或已配置的 HTTPS 入口','ADDRESS');
    const socket = this.socket = new WebSocket(url);
    this.opening = new Promise((resolve,reject) => {
      const timeout = setTimeout(() => { socket.close(); reject(new RequestError('连接超时')); },8000);
      socket.onopen = () => {
        clearTimeout(timeout);
        if (epoch !== this.generation) { socket.close(); reject(new RequestError('连接已更新')); return; }
        this.opening = null;
        resolve();
      };
      socket.onmessage = event => {
        if (epoch !== this.generation) return;
        try { this.process(JSON.parse(event.data)); }
        catch { socket.close(4002,'sync needed'); }
      };
      socket.onclose = event => {
        clearTimeout(timeout);
        reject(new RequestError('暂时连不上服务器'));
        if (epoch !== this.generation) return;
        this.reset();
        this.disconnected(event.code);
      };
    });
    return this.opening;
  }
  process(frame) {
    if (frame.type === 'PRIVATE_CHAT' || frame.type === 'GROUP_CHAT') {
      this.push(frame.type, {msgId:frame.msgId, fromId:frame.senderId, toId:frame.receiverId,
        msgType:frame.type, timestamp:frame.timestamp, content:frame.content, clientMsgId:frame.clientMsgId});
      return;
    }
    const body = JSON.parse(frame.content || '{}');
    const item = this.requests.get(frame.clientMsgId);
    if (item && (item.response === frame.type || frame.type === 'ERROR')) {
      clearTimeout(item.timer);
      this.requests.delete(frame.clientMsgId);
      if (frame.type === 'ERROR' || body.success === false)
        item.reject(new RequestError(body.message || '未能完成操作', body.code || 'UNKNOWN'));
      else item.resolve(body);
      return;
    }
    if (['FRIEND_UPDATE','FRIEND_REQ_NOTIFY','STATUS_NOTIFY','MSG_ACK','GROUP_CHANGED'].includes(frame.type)) this.push(frame.type, body);
  }
  request(type, body = {}, tag = unique(), peer) {
    if (!this.online) return Promise.reject(new RequestError('连接已断开'));
    if (this.requests.has(tag) || this.requests.size >= 120 || this.socket.bufferedAmount > 524288)
      return Promise.reject(new RequestError('请求较多，请稍后重试','BUSY'));
    const response = type.endsWith('_CHAT') ? 'MSG_ACK' : type.replace(/_REQ$/,'') + '_RESP';
    return new Promise((resolve,reject) => {
      const timer = setTimeout(() => {
        this.requests.delete(tag);
        reject(new RequestError('未收到确认，请核实结果'));
      },12000);
      this.requests.set(tag, {timer, resolve, reject, response});
      try { this.socket.send(JSON.stringify(frameFor(type,body,tag,peer))); }
      catch {
        this.requests.delete(tag);
        clearTimeout(timer);
        reject(new RequestError('发送中断'));
      }
    });
  }
  reset() {
    this.generation++;
    this.socket = this.opening = null;
    for (const item of this.requests.values()) {
      clearTimeout(item.timer);
      item.reject(new RequestError('连接已中断，结果待核实'));
    }
    this.requests.clear();
  }
  close() {
    const old = this.socket;
    this.reset();
    old?.close(1000);
  }
}
