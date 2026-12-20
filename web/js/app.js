import { Wire, Timeline, WINDOW_SIZE, keyFor, pendingKeys, confirmedReceipt, sameRoom } from './model.js';
import { el, button, icon, iconButton, avatar, time } from './view.js';
import { installPanels } from './panels.js';

const $ = id => document.getElementById(id);
const saved = {
  get(key) { try { return localStorage.getItem('qingyu.' + key); } catch { return null; } },
  set(key, value) {
    try {
      if (value == null) localStorage.removeItem('qingyu.' + key);
      else localStorage.setItem('qingyu.' + key, value);
      return true;
    } catch { return false; }
  }
};
for (const b of document.querySelectorAll('[data-icon]')) {
  b.prepend(icon(b.dataset.icon));
  if (b.title) b.setAttribute('aria-label',b.title);
}
let toastTimer;
function toast(message) {
  $('toast').textContent = message;
  $('toast').hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { $('toast').hidden = true; },3400);
}
function theme(dark) {
  document.documentElement.dataset.theme = dark ? 'dark' : 'light';
  $('mode').replaceChildren(icon(dark ? 'sun' : 'moon'));
  $('mode').title = dark ? '浅色模式' : '深色模式';
  $('mode').setAttribute('aria-label',$('mode').title);
}
theme(saved.get('theme') === 'dark');
$('mode').onclick = () => {
  const dark = document.documentElement.dataset.theme !== 'dark';
  saved.set('theme',dark ? 'dark':'light');
  theme(dark);
};

const fresh = () => ({
  me:null, friends:[], friendsOnly:true, friendsLoaded:false, change:null, groups:[], conversations:[], hidden:[], received:[], sent:[],
  rooms:new Map(), room:null, panel:'chats', unreadOnly:false, ready:false, requests:0,
  unverified:new Set(), restrictedReceipts:new Set(), checking:false, creation:null, pendingRefresh:new Set(), failed:new Set(), busy:false, refreshTimer:0, mutation:0, membership:0, selection:0,
  enter:saved.get('send') !== 'ctrl', offscreen:0, loaded:false
});
let state = fresh();
let composing = false;
let registering = false, loggingOut = false, heartbeat, retry, attempts = 0, authEpoch = 0;
const wire = new Wire(pushed, disconnected);
const panels = installPanels({$, state:()=>state, api, toast, openRoom, renderList, refresh,
  logout, changePreference, updateComposer, memberChanged, rememberChange, verifyChange, checkReceipts, saveReceiptKeys, verifyGroup, rememberGroup, saved, loadOlder, renderThread, markRead, reconnect, nearBottom, bottom, roomError});
function api(...args) {
  if (!state.ready) return Promise.reject(Error('请先恢复连接'));
  return wire.request(...args);
}
function block(error) { return ['UNKNOWN','SERVICE_UNAVAILABLE','INTERNAL_ERROR'].includes(error.code); }
function clearAccount() {
  clearInterval(heartbeat);
  clearTimeout(retry);
  clearTimeout(state.refreshTimer);
  for (const room of state.rooms.values()) {
    room.aborted = true;
    clearTimeout(room.syncTimer);
    clearTimeout(room.readTimer);
  }
  panels.close();
  state = fresh();
  composing = false;
  $('log').scrollTop = 0;
  for (const id of ['messages','self','list','title','quoteBar']) $(id).replaceChildren();
  $('gateText').textContent = '';
  $('friendGate').hidden = true;
  $('editor').value = $('filter').value = $('password').value = '';
  $('app').classList.remove('inRoom');
  $('toast').hidden = true;
  $('toast').textContent = '';
  $('pendingNotice').hidden = $('jump').hidden = $('unseen').hidden = $('refreshWarning').hidden = true;
  $('app').hidden = $('room').hidden = true;
  $('welcome').hidden = $('idle').hidden = false;
  document.title = '轻语 · 聊天';
}
function authMode(create) {
  registering = create;
  $('authTitle').textContent = create ? '创建账号' : '欢迎回来';
  $('authIntro').textContent = create ? '用一个新账号，和朋友保持联系' : '登录轻语，继续上次的对话';
  $('nickField').hidden = !create;
  $('nickname').required = create;
  $('rememberRow').hidden = create;
  $('password').autocomplete = create ? 'new-password' : 'current-password';
  $('enter').textContent = create ? '注册' : '登录';
  $('signup').textContent = create ? '已有账号，去登录' : '注册新账号';
  $('password').type = 'password';
  $('eye').replaceChildren(icon('eye'));
  $('eye').title = '显示密码';
  $('eye').setAttribute('aria-label','显示密码');
  $('authNotice').textContent = '';
}
$('signup').onclick = () => authMode(!registering);
$('eye').onclick = () => {
  const reveal = $('password').type === 'password';
  $('password').type = reveal ? 'text' : 'password';
  $('eye').replaceChildren(icon(reveal ? 'hide' : 'eye'));
  $('eye').title = reveal ? '隐藏密码' : '显示密码';
  $('eye').setAttribute('aria-label',$('eye').title);
};
$('auth').onsubmit = event => {
  event.preventDefault();
  const account = $('account').value.trim();
  const password = $('password').value;
  authenticate(registering ? {qqId:account,password,nickname:$('nickname').value.trim()} :
    {username:account,password,rememberRequested:$('remember').checked});
};
async function authenticate(request) {
  clearTimeout(retry);
  const epoch = ++authEpoch;
  const resume = !!request.token;
  if (resume && state.ready) return;
  $('enter').disabled = $('signup').disabled = true;
  $('authNotice').textContent = resume ? '正在恢复登录…' : '';
  try {
    await wire.connect();
    if (authEpoch !== epoch) return;
    if (request.qqId) {
      await wire.request('REGISTER_REQ',request);
      if (epoch !== authEpoch) return;
      authMode(false);
      $('password').value = '';
      $('authNotice').textContent = '注册成功，请输入密码登录';
      $('password').focus();
      return;
    }
    const user = await wire.request('LOGIN_REQ',request);
    if (epoch !== authEpoch) return;
    if (state.me && state.me.qqId !== user.qqId) clearAccount();
    const {qqId,nickname,signature,avatarUrl} = user;
    state.me = {qqId,nickname,signature,avatarUrl};
    restoreReceiptKeys();
    state.ready = true;
    state.friendsLoaded = false;
    attempts = 0;
    saved.set('last',qqId);
    state.credential = user.resumeAvailable ? user.token : null;
    const stored = saved.set('resume',state.credential);
    if ((user.rememberRequested && !user.resumeAvailable) || !stored) toast('已登录，本次无法保留登录状态');
    $('password').value = $('authNotice').textContent = '';
    $('welcome').hidden = true;
    $('app').hidden = false;
    $('self').replaceChildren(avatar(state.me,'me'));
    network();
    renderList();
    clearInterval(heartbeat);
    heartbeat = setInterval(async () => {
      if (!state.ready || epoch !== authEpoch) return;
      try {
        const pong = await api('HEARTBEAT');
        if (epoch === authEpoch && !pong.online) throw Error();
        if (epoch === authEpoch) refresh('conversations','groups',...state.failed);
      } catch {
        if (epoch === authEpoch) { wire.close(); disconnected(1006); }
      }
    }, Math.max(5,user.heartbeatIntervalSeconds || 25)*1000);
    await refreshNow(['friends','groups','conversations','requests']);
    if (epoch !== authEpoch || !state.ready) return;
    checkReceipts();
    if (state.room) openRoom(state.room.id,state.room.group);
  } catch (error) {
    if (epoch !== authEpoch) return;
    wire.close();
    if (resume && (block(error) || error.code === 'RATE_LIMITED')) {
      $('authNotice').textContent = '暂时无法恢复，稍后重试或输入密码登录';
      schedule();
    } else {
      if (resume) {
        if (saved.get('resume') === request.token) saved.set('resume',null);
        clearAccount();
      }
      $('authNotice').textContent = error.message;
    }
  } finally {
    if (epoch === authEpoch) $('enter').disabled = $('signup').disabled = false;
  }
}
function network(message = '') {
  for (const id of ['network','connection']) {
    $(id).hidden = !message;
    $(id).textContent = message;
  }
  updateComposer();
}
function schedule() {
  clearTimeout(retry);
  if (++attempts <= 6) retry = setTimeout(reconnect,Math.min(30000,1000*2**(attempts-1))+Math.random()*300);
  else network('未能恢复连接，点击重试');
}
function reconnect() {
  if (state.ready || loggingOut) return;
  const token = saved.get('resume');
  if (state.me && state.credential !== token) {
    clearAccount();
    $('authNotice').textContent = '此账号已在其他页面更新登录状态，请重新登录';
    return;
  }
  if (token) authenticate({token});
  else { clearAccount(); $('authNotice').textContent = '连接已断开，请重新登录'; }
}
function disconnected(code) {
  if (loggingOut || !state.me || !state.ready) return;
  state.ready = false;
  state.selection++;
  state.membership++;
  clearInterval(heartbeat);
  panels.close();
  for (const room of state.rooms.values()) {
    room.gap = true;
    clearTimeout(room.syncTimer);
    clearTimeout(room.readTimer);
    room.syncTimer = room.readTimer = 0;
    if (room.group) {
      room.aborted = true;
      room.saved.clear();
      room.members.clear();
    }
  }
  if (code === 4001 || !saved.get('resume')) {
    if (code === 4001 && saved.get('resume') === state.credential) saved.set('resume',null);
    clearAccount();
    $('authNotice').textContent = code === 4001 ? '账号已在另一处登录' : '连接已断开，请重新登录';
    return;
  }
  if (state.room?.group) {
    $('messages').replaceChildren();
    $('title').replaceChildren();
    $('later').hidden = $('earlier').hidden = $('unseen').hidden = $('jump').hidden = true;
    $('editor').value = '';
    $('quoteBar').replaceChildren();
    state.room.quote = '';
  }
  state.groups = [];
  state.hidden = state.hidden.filter(v => !v.group);
  state.conversations = state.conversations.filter(v => !v.group);
  renderList();
  network('连接已断开，正在恢复…');
  schedule();
}
async function logout() {
  if (loggingOut) return;
  loggingOut = true;
  ++authEpoch;
  const connected = state.ready && wire.online;
  const account = state.me?.qqId;
  if (saved.get('resume') === state.credential) saved.set('resume',null);
  saved.set('logout',JSON.stringify({account,at:Date.now()}));
  clearAccount();
  $('enter').disabled = $('signup').disabled = true;
  $('authNotice').textContent = '本机已退出，正在确认其他登录状态…';
  try {
    const result = connected ? await wire.request('LOGOUT_REQ') : null;
    if (result?.revocation !== 'complete') throw Error();
    $('authNotice').textContent = '已退出登录';
  } catch { $('authNotice').textContent = '本机已退出，其他登录的撤销结果未确认'; }
  finally {
    wire.close();
    loggingOut = false;
    $('enter').disabled = $('signup').disabled = false;
  }
}
window.addEventListener('storage',event => {
  if (event.key !== 'qingyu.logout' || !event.newValue || !state.me) return;
  try { if (JSON.parse(event.newValue)?.account !== state.me.qqId) return; }
  catch { return; }
  ++authEpoch;
  wire.close();
  clearAccount();
  $('authNotice').textContent = '已从另一个页面退出';
});
$('network').onclick = $('connection').onclick = reconnect;
window.addEventListener('online',reconnect);

const endpoints = {friends:'FRIEND_LIST_REQ',groups:'GROUP_LIST_REQ',
  conversations:'CONVERSATION_LIST_REQ',requests:'FRIEND_REQ_LIST'};
function refresh(...parts) {
  if (!state.ready) return;
  for (const key of parts) state.pendingRefresh.add(key);
  if (state.busy || state.refreshTimer) return;
  state.refreshTimer = setTimeout(()=>refreshNow([]),300);
}
async function refreshNow(keys) {
  const account = state;
  if (!account.ready) return;
  clearTimeout(account.refreshTimer);
  account.refreshTimer = 0;
  keys.forEach(k=>account.pendingRefresh.add(k));
  if (account.busy) return;
  account.busy = true;
  const todo = [...account.pendingRefresh];
  account.pendingRefresh.clear();
  // Membership and visibility changes invalidate the snapshot. Reads only
  // affect one row. Discarding the whole reply can starve every other chat.
  const version = account.mutation, membership = account.membership;
  const reads = account.readsDuringRefresh = new Map();
  // Keep the two replies independent in transit but publish group previews only
  // after checking the current membership list. A late reply cannot restore a removed group.
  let pendingConversations = null;
  await Promise.all(todo.map(async key => {
    try {
      const data = await api(endpoints[key]);
      if (account !== state || !state.ready) return;
      if (key === 'groups' && membership !== account.membership) { refresh(key); return; }
      if (key === 'conversations') { pendingConversations = data; return; }
      account.failed.delete(key);
      if (key === 'requests') {
        account.requests = data.pendingCount;
        account.received = data.received;
        account.sent = data.sent;
      } else if (key === 'groups') {
        account.groups = data.groups;
        keepAllowedGroups();
      } else {
        account.friends = data.friends;
        account.friendsOnly = data.friendsOnly !== false;
        account.friendsLoaded = true;
      }
    } catch (error) {
      if (account === state && account.ready) {
        account.failed.add(key);
        if (key === 'groups' || key === 'conversations') {
          // Private history remains usable while membership cannot be verified.
          if (key === 'groups') account.groups = [];
          keepAllowedGroups(true);
          renderList();
        }
      }
    }
  }));
  account.busy = false;
  account.readsDuringRefresh = null;
  if (account !== state || !account.ready) return;
  if (pendingConversations) {
    if (version !== account.mutation || membership !== account.membership) refresh('conversations');
    else {
      account.failed.delete('conversations');
      account.conversations = pendingConversations.conversations.map(v=>{
        const key = keyFor(v.peerId,v.group);
        const confirmed = reads.get(key);
        if (!confirmed || !v.unread || v.firstUnreadId > confirmed) return v;
        if (v.lastMsgId <= confirmed) return {...v, unread:0, firstUnreadId:0};
        // A stale aggregate straddles our cursor. Keep this row until the next
        // authoritative snapshot, already scheduled by confirmRead. Never
        // estimate a partial badge from a bounded or out-of-order timeline.
        return summary(key);
      }).filter(Boolean);
      account.hidden = pendingConversations.hidden;
      account.loaded = true;
      keepAllowedGroups();
      const room = account.room;
      const item = room && summary(room.key);
      if (room && item?.lastMsgId > room.through && !room.syncing && !room.aborted) scheduleSync(room);
      if (room && item?.unread && !room.gap && !room.syncing) markRead();
    }
  }
  renderList();
  if (account.room) { renderTitle(); updateComposer(); }
  if (account.pendingRefresh.size) refresh();
}
function keepAllowedGroups(unavailable = false) {
  const allowed = new Map(state.groups.map(g=>[String(g.groupId),g]));
  const permits = id => !unavailable && !state.failed.has('groups') && allowed.has(String(id));
  const visible = v => {
    if (!v.group) return true;
    if (!permits(v.peerId)) return false;
    const team = allowed.get(String(v.peerId));
    return (v.membershipId ?? '0') === (team.membershipId ?? '0') &&
      (v.lastMsgId == null || v.lastMsgId > (team.visibleAfterMsgId ?? 0));
  };
  const removedHidden = state.hidden.some(v => !visible(v));
  state.conversations = state.conversations.filter(visible);
  state.hidden = state.hidden.filter(visible);
  if (removedHidden) panels.close();
  for (const r of state.rooms.values()) if (r.group && (!permits(r.id) || !r.belongsTo(allowed.get(r.id)))) discard(r);
}
$('refreshWarning').onclick = () => refreshNow(Object.keys(endpoints));
function summary(key) { return state.conversations.find(v => keyFor(v.peerId,v.group) === key); }
function label(id,group) {
  const item = summary(keyFor(id,group));
  const user = state.friends.find(f=>f.qqId===id);
  const team = state.groups.find(g=>String(g.groupId)===String(id));
  if (group) return {peerName:team?.name || item?.peerName || '群聊 '+id, peerId:id, group:true, ...team};
  return {...item, ...user,peerName:user?.nickname || item?.peerName || id,peerId:id};
}
function discard(room) {
  // Keep a way to check an in-flight send even if the room was hidden while waiting.
  for (const id of room.outgoing.keys()) state.unverified.add(id);
  room.aborted = true;
  if (room.group) {
    room.saved.clear();
    room.outgoing.clear();
    room.members.clear();
    room.draft = room.quote = '';
  }
  clearTimeout(room.syncTimer);
  clearTimeout(room.readTimer);
  state.rooms.delete(room.key);
  saveReceiptKeys();
  if (state.room === room) {
    composing = false;
    $('unseen').hidden = $('jump').hidden = true;
    $('quoteBar').replaceChildren();
    panels.close();
    state.room = null;
    $('messages').replaceChildren();
    $('editor').value = '';
    $('title').replaceChildren();
    $('idle').hidden = false;
    $('room').hidden = true;
    $('app').classList.remove('inRoom');
  }
}
function pushed(type, body) {
  if (!state.ready || !state.me) return;
  if (type === 'GROUP_CHANGED') {
    memberChanged(String(body.groupId),body.membershipChanged);
    return;
  }
  if (type === 'STATUS_NOTIFY') {
    const person = state.friends.find(u=>u.qqId === body.qqId);
    if (person) {
      person.online = body.online;
      if (body.nickname) person.nickname = body.nickname;
      for (const field of ['avatarUrl','signature']) if (field in body) person[field] = body[field];
    }
    const item = summary(keyFor(body.qqId));
    if (item) {
      item.online = body.online;
      if (body.nickname) item.peerName = body.nickname;
      if ('avatarUrl' in body) item.avatarUrl = body.avatarUrl;
    }
    for (const r of state.rooms.values()) {
      const member = r.members.get(body.qqId);
      if (member) Object.assign(member,body);
    }
    renderList();
    if (state.room) {
      renderTitle();
      if ('avatarUrl' in body) renderThread(nearBottom());
    }
    return;
  }
  if (type === 'FRIEND_REQ_NOTIFY' || type === 'FRIEND_UPDATE') {
    refresh('requests','friends','groups','conversations');
    if (type === 'FRIEND_REQ_NOTIFY') toast('收到新的好友申请');
    return;
  }
  if (type === 'MSG_ACK') {
    const room = state.rooms.get(keyFor(body.peerId,body.group));
    if (room?.acknowledge(body)) { saveReceiptKeys(); updated(room); }
    return;
  }
  const group = type === 'GROUP_CHAT';
  const key = keyFor(group ? body.toId : body.fromId, group);
  const room = state.rooms.get(key);
  if (room && !room.aborted) {
    if (group && body.msgId <= room.floor) return;
    const wasNear = nearBottom();
    const freshMessage = !room.saved.has(body.msgId);
    if (state.room === room && !wasNear && room.saved.size >= WINDOW_SIZE && body.msgId > room.through)
      room.newer = room.gap = true;
    room.merge(body);
    if (state.room === room) {
      if (!wasNear && freshMessage) state.offscreen++;
      renderThread(wasNear);
      scheduleSync(room);
    }
  }
  // Snapshot requests are serialized. Publish the in-flight snapshot even if
  // another message arrived, then fetch the pending one. Invalidating each
  // reply on an active stream would starve the sidebar indefinitely.
  refresh('conversations');
}

function nav(name) {
  panels.close();
  state.panel = name;
  state.unreadOnly = false;
  $('filter').value = '';
  $('app').classList.remove('inRoom');
  renderList();
}
$('chats').onclick = ()=>nav('chats');
$('contacts').onclick = ()=>nav('contacts');
$('scope').onclick = () => {
  if (state.panel === 'contacts') panels.search();
  else { state.unreadOnly = !state.unreadOnly; renderList(); }
};
$('filter').oninput = renderList;
$('filter').onkeydown = e => {
  if (e.isComposing) return;
  if (e.key === 'Enter') $('list').querySelector('.row')?.click();
  if (e.key === 'ArrowDown') { e.preventDefault(); $('list').querySelector('.row')?.focus(); }
};
$('list').onkeydown = e => {
  if (!['ArrowUp','ArrowDown'].includes(e.key)) return;
  const rows = [...$('list').querySelectorAll('.row')], i = rows.indexOf(document.activeElement);
  if (i<0) return;
  e.preventDefault();
  const target = e.key==='ArrowDown' ? rows[i+1] : (rows[i-1] || $('filter'));
  target?.focus();
};
function badge(count, target) {
  const n = $(target).querySelector('i');
  n.hidden = !count;
  n.textContent = count > 99 ? '99+' : count;
}
function renderList() {
  if (!state.me) return;
  const chat = state.panel === 'chats';
  const q = $('filter').value.trim().toLowerCase();
  const hits = (...parts) => !q || parts.some(v=>String(v ?? '').toLowerCase().includes(q));
  $('chats').classList.toggle('selected',chat);
  $('contacts').classList.toggle('selected',!chat);
  $('panelTitle').textContent = q ? '搜索结果' : chat ? '消息' : '联系人';
  $('scope').textContent = chat ? state.unreadOnly ? '全部消息' : '只看未读' : '添加好友';
  $('refreshWarning').hidden = !state.failed.size || !state.ready;
  const count = state.conversations.reduce((n,v)=>n+(v.muted ? 0 : v.unread),0);
  badge(count,'chats');
  badge(state.requests,'contacts');
  document.title = (count ? '('+count+') ' : '') + '轻语 · 聊天';
  const out = document.createDocumentFragment();
  const displayed = new Set();
  const add = (person, group, preview, v) => {
    const id = String(group ? person.groupId ?? person.peerId : person.qqId ?? person.peerId);
    const name = person.nickname || person.name || person.peerName || id;
    const key = keyFor(id,group);
    if (displayed.has(key) || !hits(name,id,preview)) return;
    displayed.add(key);
    const active = key === state.room?.key &&
      (!matchMedia('(max-width:760px)').matches || $('app').classList.contains('inRoom'));
    const row = button('',()=>openRoom(id,group), null, 'row'+(active?' active':'')+(v?.pinned?' pinned':''));
    row.dataset.key = key;
    row.title = name;
    if (v) row.oncontextmenu = event => {
      event.preventDefault();
      panels.menu(v, event);
    };
    const face = avatar(person,'',group);
    if (!group && person.online) face.append(el('span','presence'));
    const info = el('span','rowInfo');
    const heading = el('span','rowHeading');
    heading.append(el('strong','cut',name));
    if (v?.pinned) heading.append(icon('pin'));
    if (v) heading.append(el('time','',time(v.timestamp)));
    const under = el('span','rowSub');
    const room = state.rooms.get(key);
    const draft = !active && room && (room.draft || room.quote);
    const text = el('span','cut');
    if (!active && room && [...room.outgoing.values()].some(m=>m.state !== 'sending'))
      text.append(el('em','','[待核实] '),document.createTextNode(preview));
    else if (draft) text.append(el('em','','[草稿] '),document.createTextNode(draft));
    else text.textContent = preview;
    under.append(text);
    if (v?.muted) under.append(icon('mute'));
    if (v?.unread) under.append(el('i',v.muted?'quiet':'',v.unread>99?'99+':v.unread));
    info.append(heading,under);
    row.append(face,info);
    out.append(row);
  };
  if (chat) {
    for (const v of state.conversations) {
      if (state.unreadOnly && !v.unread && !q) continue;
      const from = v.group && !v.lastFromMe ? (v.lastAuthor || '群成员')+'：' : '';
      add({...v,...label(v.peerId,v.group)},v.group,from + v.lastContent,v);
    }
    if (!state.unreadOnly && state.loaded && !state.failed.has('groups') && !state.failed.has('conversations')) {
      // A just-joined group may have no visible history. Give it an entry without
      // fabricating a message, a timestamp or an unread badge.
      for (const team of state.groups) {
        const id = String(team.groupId);
        if (!summary(keyFor(id,true)) && !state.hidden.some(v=>v.group && String(v.peerId)===id))
          add(team,true,team.isOwner?'我创建的群聊':'你已加入群聊');
      }
    }
    for (const room of state.rooms.values()) {
      if (!room.aborted && !state.unreadOnly && (room.draft || room.outgoing.size || state.room === room) &&
          !state.hidden.some(v=>keyFor(v.peerId,v.group)===room.key))
        add(label(room.id,room.group),room.group,room.outgoing.size ? '等待确认' : '开始对话');
    }
  }
  if (!chat || q) {
    if (!q) {
      const incoming = button('新的朋友',panels.requests,'add','newContacts');
      if (state.requests) incoming.append(el('i','',state.requests));
      incoming.append(icon('next'));
      out.append(incoming);
    }
    const people = state.friends.filter(v => hits(v.nickname,v.qqId));
    const teams = state.groups.filter(v=>hits(v.name,v.groupId));
    if (people.length || !q) out.append(el('h3','category','我的好友  '+people.filter(v=>v.online).length+'/'+people.length));
    for (const user of people.sort((a,b)=>Number(b.online)-Number(a.online) || a.nickname.localeCompare(b.nickname,'zh')))
      add(user,false,(user.online?'在线':'离线')+(user.signature?' · '+user.signature:''));
    if (teams.length || !q) out.append(el('h3','category','群聊  '+teams.length));
    for (const g of teams) add(g,true,g.memberCount+' 人'+(g.isOwner?' · 我创建的':''));
  }
  if (!displayed.size) {
    const blank = el('div','blank');
    const status = q ? '没有匹配的会话或联系人' : state.failed.size ? '未能获取列表' :
      !state.loaded ? '正在同步…' : !chat ? '还没有联系人' : state.unreadOnly ? '没有未读消息' : '还没有会话';
    blank.append(el('p','',status));
    if (!state.failed.size && !state.unreadOnly && state.loaded) blank.append(button(q?'查找新朋友':'添加好友',()=>panels.search(q),'add','link'));
    out.append(blank);
  }
  if (state.hidden.length && !q) out.append(button('已隐藏的会话  '+state.hidden.length,panels.hidden,'hide','hiddenChats'));
  const activeRow = document.activeElement?.dataset.key;
  $('list').replaceChildren(out);
  if (activeRow) [...$('list').querySelectorAll('.row')].find(n=>n.dataset.key===activeRow)?.focus({preventScroll:true});
}

function renderTitle() {
  const r = state.room;
  if (!r) return;
  const v = label(r.id,r.group);
  const status = el('span','subhead');
  if (r.group) status.append((v.memberCount || r.members.size || '—')+' 位成员');
  else {
    status.append(el('span','dot'+(v.online?' on':'')),document.createTextNode(v.online?'在线':'离线'));
    if (v.signature) status.append(el('span','cut',' · '+v.signature));
  }
  $('title').replaceChildren(el('strong','cut',v.peerName),status);
  $('people').hidden = !r.group;
}
async function changePreference(item,action) {
  const {peerId,group} = item;
  const account = state;
  try { await api('CONV_UPDATE_REQ',{peerId:String(peerId),group:!!group,action}); }
  catch (e) {
    if (group && account === state && (e.code === 'FORBIDDEN' || block(e))) {
      const room = state.rooms.get(keyFor(peerId,true));
      if (room) roomError(room,e);
      else invalidateGroup(String(peerId),e);
    }
    throw e;
  }
  if (account !== state) return;
  const key = keyFor(peerId,group);
  if (action === 'hide' && state.room?.key === key) discard(state.room);
  state.mutation++;
  await refreshNow(['conversations']);
}
async function openRoom(id,group=false) {
  if (!state.ready) return toast('连接恢复后再打开会话');
  id = String(id);
  const key = keyFor(id,group);
  const account = state;
  panels.close();
  const selection = ++state.selection;
  const hidden = state.hidden.find(v=>keyFor(v.peerId,v.group)===key);
  if (group && !state.groups.some(item=>String(item.groupId)===id)) {
    refresh('groups','conversations');
    return toast('请先刷新群聊列表');
  }
  if (hidden) {
    try { await changePreference(hidden,'unhide'); }
    catch (e) { toast(e.message); return; }
    if (account !== state || selection !== state.selection || !state.ready) return;
  }
  let r = state.rooms.get(key);
  if (!r || r.aborted) {
    const previous = r;
    r = new Timeline(id,group,state.me.qqId);
    const team = group && state.groups.find(v=>String(v.groupId)===id);
    if (group && !team) return toast('请重新核对群聊列表');
    r.membershipId = team?.membershipId ?? '0';
    r.floor = team?.visibleAfterMsgId ?? 0;
    if (previous && previous.me === state.me.qqId && (!group || previous.belongsTo(team))) {
      r.draft = previous.draft;
      r.quote = previous.quote;
      r.outgoing = previous.outgoing;
    }
    state.rooms.set(key,r);
  }
  if (state.room !== r) {
    r.separator = summary(key)?.firstUnreadId || 0;
    $('messages').replaceChildren();
  }
  composing = false;
  state.room = r;
  // Keep at most eight rooms with cached pages. Preserve drafts and unresolved sends.
  state.rooms.delete(key);
  state.rooms.set(key,r);
  for (const older of [...state.rooms.values()].slice(0,-8)) {
    if (older.syncing || older.loading || older.aborted) continue;
    clearTimeout(older.readTimer);
    clearTimeout(older.syncTimer);
    older.saved.clear();
    older.members.clear();
    older.syncTimer = older.readTimer = older.through = 0;
    older.older = older.newer = older.started = older.dirty = false;
    older.gap = true;
    older.error = '';
    if (!older.draft && !older.quote && !older.outgoing.size) {
      older.aborted = true;
      state.rooms.delete(older.key);
    }
  }
  state.offscreen = 0;
  $('app').classList.add('inRoom');
  $('idle').hidden = true;
  $('room').hidden = false;
  $('editor').value = r.draft;
  $('filter').value = '';
  $('composer').classList.remove('expanded');
  restoreComposerSize();
  renderTitle();
  renderList();
  renderThread(true);
  updateComposer();
  if (matchMedia('(min-width: 761px)').matches) $('editor').focus();
  if (group) {
    refreshMembers(r);
  }
  await synchronize(r);
}
function refreshMembers(r) {
  const generation = r.rosterQuery = (r.rosterQuery || 0)+1;
  api('GROUP_MEMBERS_REQ',{groupId:r.id}).then(data=>{
    if (r.aborted || r.rosterQuery!==generation) return;
    if (data.membershipId!==r.membershipId) return memberChanged(r.id,true);
    r.members = new Map(data.members.map(v=>[v.qqId,v]));
    if (state.room === r) { renderTitle(); renderThread(nearBottom()); }
  }).catch(e=>{ if (r.rosterQuery===generation) roomError(r,e); });
}
function memberChanged(id,ownMembership) {
  state.membership++;
  state.mutation++;
  const room = state.rooms.get(keyFor(id,true));
  if (ownMembership) {
    state.groups = state.groups.filter(v=>String(v.groupId)!==id);
    keepAllowedGroups();
    renderList();
  } else if (room && !room.aborted) {
    room.members.clear();
    if (state.room === room) {
      panels.reloadMembers();
      refreshMembers(room);
    }
  }
  refresh('groups','conversations');
}
function invalidateGroup(id,error) {
  state.membership++;
  state.mutation++;
  state.groups = state.groups.filter(v=>String(v.groupId)!==id);
  keepAllowedGroups();
  if (error.code === 'FORBIDDEN') {
    toast('当前没有该群的访问权限');
    refresh('groups','conversations');
  } else {
    state.failed.add('conversations');
    toast('暂时无法确认群聊权限，请刷新列表后重试');
    refresh('groups','conversations');
  }
  renderList();
}
function roomError(r,error) {
  if (r.aborted || r.me !== state.me?.qqId) return;
  if (r.group) {
    // Abort all concurrent page loads, including member and history requests.
    // Stale promises still hold the old timeline reference, never the new one.
    invalidateGroup(r.id,error);
    return;
  }
  r.error = error.message;
  if (state.room === r) renderThread(false);
}
function page(r,cursor) {
  return api('CHAT_HISTORY_REQ',{peerId:r.id,group:r.group,limit:40,...cursor});
}
function scheduleSync(r) {
  r.gap = true;
  if (r.newer && !r.syncing) return;
  if (r.syncTimer || r.aborted) return;
  r.syncTimer = setTimeout(() => {
    r.syncTimer = 0;
    if (state.room === r) synchronize(r);
  },380);
}
async function synchronize(r,action='auto') {
  clearTimeout(r.syncTimer);
  r.syncTimer = 0;
  if (r.aborted || !state.ready || (r.newer && action==='auto' && !r.error)) return;
  if (r.loading) { r.dirty = true; return; }
  if (r.syncing) { r.dirty = true; return; }
  r.error = '';
  const show = () => { saveReceiptKeys(); };
  const first = !r.started, anchor = action==='next' ? windowAnchor('last') : null;
  const follow = first || action==='latest';
  try {
    await r.sync(cursor=>page(r,cursor),summary(r.key)?.firstUnreadId || r.separator || 0,show,action);
    if (state.room === r && !r.aborted) {
      renderThread(!r.newer && (follow || nearBottom()) && !anchor);
      if (anchor) restoreAnchor(anchor);
      else if (r.newer && first) $('log').scrollTop = 0;
      markRead();
    }
  } catch (error) { roomError(r,error); }
}
function windowAnchor(edge) {
  const nodes = $('messages').querySelectorAll('.message[data-id]');
  const node = edge==='first' ? nodes[0] : nodes[nodes.length-1];
  return node && {id:node.dataset.id,top:node.getBoundingClientRect().top};
}
function restoreAnchor(anchor) {
  const row = anchor && $('messages').querySelector('[data-id="'+anchor.id+'"]');
  if (row) $('log').scrollTop += row.getBoundingClientRect().top - anchor.top;
}
async function loadOlder() {
  const r = state.room;
  if (!r || r.loading || r.syncing || !r.older || !r.oldest || r.aborted) return;
  r.loading = true;
  $('earlier').disabled = true;
  try {
    const data = await page(r,{beforeMsgId:r.oldest});
    if (r.aborted) return;
    r.ingest(data,'older');
    if (state.room !== r) return;
    const anchor = windowAnchor('first');
    renderThread(false);
    restoreAnchor(anchor);
  } catch (e) {
    if (r.group || e.code === 'FORBIDDEN') roomError(r,e);
    else toast('历史记录加载失败，请重试');
  } finally {
    r.loading = false;
    if (state.room === r) {
      $('earlier').disabled = $('later').disabled = false;
      if (r.dirty && !r.newer) scheduleSync(r);
    }
  }
}
function nearBottom() {
  const log = $('log');
  return log.scrollHeight - log.scrollTop - log.clientHeight < 48;
}
function bottom() {
  $('log').scrollTop = $('log').scrollHeight;
  $('jump').hidden = !state.room?.newer;
  if (state.room?.newer) $('jump').textContent = '回到最新 ↓';
  state.offscreen = 0;
  markRead();
}
function messageRow(r,msg,author,mine) {
  const row = el('div','message'+(mine?' mine':''));
  if (msg.msgId) row.dataset.id = String(msg.msgId);
  if (msg.clientMsgId) row.dataset.client = msg.clientMsgId;
  const info = el('div','bubbleBox');
  if (!mine && r.group) info.append(el('small','author',author.nickname || msg.fromId));
  const bubble = el('div','bubble',msg.content);
  bubble.title = time(msg.timestamp,true) + (mine && msg.state==='saved' ? ' · 已保存' : '');
  const options = iconButton('消息操作',e=>panels.messageMenu(msg,e), 'more');
  bubble.oncontextmenu = e => {
    if (getSelection()?.toString()) return;
    e.preventDefault();
    panels.messageMenu(msg,e);
  };
  info.append(bubble);
  let marker;
  if (mine && msg.state !== 'saved') {
    if (msg.state === 'sending') marker = el('small','waiting','发送中');
    else {
      marker = msg.state === 'conflict' ? button('冲突',()=>toast(msg.reason),null,'resend') :
        button(msg.state==='unknown'?'待核实':'重试',()=>verifyOrRetry(r,msg,true),null,'resend');
      marker.title = msg.reason || '查询后重试';
    }
  }
  const user = button('',()=>panels.card(author,msg.fromId),null,'faceButton');
  user.title = mine ? '个人资料' : '查看'+(author.nickname || author.peerName || msg.fromId)+'的资料';
  user.append(avatar(author,'tiny'));
  row.append(user, info);
  if (marker) row.append(marker);
  row.append(options);
  return row;
}

// Retain stable bubble nodes when a live push is followed by a history page.
// This preserves selections and keyboard focus and avoids rebuilding every avatar.
const rendered = new WeakMap();
function renderThread(scroll) {
  const r = state.room;
  if (!r || r.aborted) return;
  const log = $('log'), host = $('messages'), old = log.scrollTop;
  const entries = r.entries, rows = [];
  $('earlier').hidden = !r.older || !!r.error;
  $('later').hidden = !r.newer || !!r.error;
  $('earlier').disabled = $('later').disabled = !!r.loading || r.syncing;
  if (r.error) rows.push(button('同步失败，点击重试',()=>synchronize(r,'next'),null,'retryHistory'));
  else if (!entries.length) rows.push(el('p','begin',r.started?'还没有消息，来打个招呼吧':'正在载入聊天记录…'));
  const authors = new Map();
  let last = 0;
  for (const msg of entries) {
    const mine = msg.fromId === state.me.qqId;
    if (!authors.has(msg.fromId)) authors.set(msg.fromId,
      mine ? state.me : r.members.get(msg.fromId) || state.friends.find(f=>f.qqId===msg.fromId) ||
      summary(keyFor(msg.fromId)) || {qqId:msg.fromId});
    const author = authors.get(msg.fromId);
    if (Math.abs(msg.timestamp-last) > 300000) rows.push(el('time','stamp',time(msg.timestamp,true)));
    last = msg.timestamp;
    if (r.separator && r.separator === msg.msgId && !mine) rows.push(el('div','unreadLine','以下是新消息'));
    const prior = rendered.get(msg);
    const name = author.nickname || author.peerName;
    if (prior && prior.state===msg.state && prior.name===name && prior.avatar===author.avatarUrl &&
        prior.reason===msg.reason && prior.author===author) rows.push(prior.row);
    else {
      const row = messageRow(r,msg,author,mine);
      rendered.set(msg,{row,state:msg.state,name,avatar:author.avatarUrl,reason:msg.reason,author});
      rows.push(row);
    }
  }
  const keep = new Set(rows);
  for (const n of Array.from(host.children)) if (!keep.has(n)) n.remove();
  let cursor = host.firstChild;
  for (const n of rows) {
    if (cursor === n) cursor = cursor.nextSibling;
    else host.insertBefore(n,cursor);
  }
  if (scroll) bottom();
  else {
    log.scrollTop = old;
    $('jump').hidden = nearBottom() && !r.newer;
    $('jump').textContent = state.offscreen ? state.offscreen + ' 条新消息 ↓' : '回到最新 ↓';
  }
  updateUnseen();
}
function updateUnseen() {
  const line = $('messages').querySelector('.unreadLine');
  const compact = $('log').clientHeight < 220 && $('messages').childElementCount <= 6;
  $('unseen').hidden = !line || compact || line.getBoundingClientRect().bottom >= $('log').getBoundingClientRect().top;
}
$('unseen').onclick = () => {
  $('messages').querySelector('.unreadLine')?.scrollIntoView({block:'start'});
  updateUnseen();
};
function markRead() {
  const r = state.room;
  if (!r || !state.ready || r.readTimer || !r.readCandidate) return;
  r.readTimer = setTimeout(() => {
    r.readTimer = 0;
    if (r === state.room) confirmRead(r);
  },200);
}
async function confirmRead(r) {
  if (!r || !state.ready || r.reading || document.hidden || !nearBottom() || !r.readCandidate ||
      (matchMedia('(max-width:760px)').matches && !$('app').classList.contains('inRoom'))) return;
  const lastMsgId = r.readCandidate;
  r.reading = true;
  let done = false;
  try {
    const data = await api('MSG_READ_REQ',{peerId:r.id,group:r.group,lastMsgId});
    if (r.aborted || r.me !== state.me?.qqId || data.peerId !== r.id || data.group !== r.group ||
        data.lastMsgId !== lastMsgId) return;
    r.read = Math.max(r.read,lastMsgId);
    state.readsDuringRefresh?.set(r.key,r.read);
    refresh('conversations');
    done = true;
  } catch (e) {
    if (r.group && (e.code === 'FORBIDDEN' || block(e))) roomError(r,e);
    else if (state.room === r && state.ready) {
      toast('已读状态尚未同步');
      r.readTimer = setTimeout(()=>{ r.readTimer = 0; if (r === state.room) markRead(); },10000);
    }
  } finally {
    r.reading = false;
    if (done && state.room===r && r.readCandidate) markRead();
  }
}
$('log').onscroll = () => {
  updateUnseen();
  if (nearBottom() && !state.room?.newer) {
    state.offscreen = 0;
    $('jump').hidden = true;
    markRead();
  } else {
    $('jump').hidden = false;
    $('jump').textContent = state.offscreen ? state.offscreen+' 条新消息 ↓' : '回到最新 ↓';
  }
};
document.addEventListener('visibilitychange',()=>{
  if (!document.hidden && state.ready) {
    refresh('conversations','groups','requests','friends');
    if (state.room) synchronize(state.room);
  }
});
$('earlier').onclick = loadOlder;
$('later').onclick = () => {
  const r = state.room;
  if (r?.newer && !r.loading && !r.syncing) synchronize(r,'next');
};
$('jump').onclick = () => {
  const r = state.room;
  if (!r?.newer) return bottom();
  if (!r.loading && !r.syncing) panels.jumpLatest(r,()=>synchronize(r,'latest'));
};
$('back').onclick = () => {
  panels.close();
  $('app').classList.remove('inRoom');
  renderList();
};

function updated(r) {
  if (r.aborted) return;
  if (state.room === r) { renderThread(nearBottom()); scheduleSync(r); }
  refresh('conversations');
}
// Only opaque request IDs survive reload. No drafts or message bodies go into web storage.
function allPending() {
  const keys = new Set(state.unverified);
  for (const r of state.rooms.values()) for (const key of r.outgoing.keys()) keys.add(key);
  return keys;
}
function restoreReceiptKeys() {
  try {
    const live = allPending();
    for (const key of pendingKeys(sessionStorage.getItem('qingyu.pending.'+state.me.qqId)))
      if (!live.has(key)) state.unverified.add(key);
    const change = pendingKeys(sessionStorage.getItem('qingyu.change.'+state.me.qqId));
    if (!state.change && change.size===1) state.change = {key:[...change][0]};
    const group = pendingKeys(sessionStorage.getItem('qingyu.create.'+state.me.qqId));
    if (!state.creation && group.size === 1) state.creation = {key:[...group][0]};
  } catch { /* In-memory delivery still works when storage is disabled. */ }
  pendingNotice();
}
function pendingNotice() {
  const labels = [];
  if (state.unverified.size) labels.push(state.unverified.size+' 条发送');
  if (state.change && !state.change.sending) labels.push('1 次成员操作');
  if (state.creation && !state.creation.sending) labels.push('1 次建群');
  $('pendingNotice').hidden = labels.length === 0;
  $('pendingNotice').textContent = labels.length ? labels.join('、')+' 待核实 ›' : '';
}
function rememberChange(change) {
  state.change = change;
  try {
    const name = 'qingyu.change.'+state.me.qqId;
    if (change) sessionStorage.setItem(name,JSON.stringify([change.key]));
    else sessionStorage.removeItem(name);
  } catch { /* In-memory status remains available. */ }
  pendingNotice();
}
async function verifyChange() {
  const account = state, change = state.change;
  if (!change || change.sending) return;
  const response = await api('GROUP_CHANGE_REQ',{action:'status',requestKey:change.key});
  if (account!==state || change!==account.change) return;
  if (!response.found) throw Error('暂未查到操作记录，请先检查群列表和最新成员。');
  rememberChange(null);
  state.membership++;
  panels.close();
  refresh('groups','conversations');
  toast('该操作已保存，请以最新成员名单为准');
}
function rememberGroup(creation) {
  state.creation = creation;
  try {
    const name = 'qingyu.create.'+state.me.qqId;
    if (creation) sessionStorage.setItem(name,JSON.stringify([creation.key]));
    else sessionStorage.removeItem(name);
  } catch { /* In-memory replay is still possible. */ }
  pendingNotice();
}
async function verifyGroup() {
  const account = state, creation = state.creation;
  if (!creation || creation.sending) return;
  const result = await api('GROUP_LIST_REQ',{creationKey:creation.key});
  if (account !== state || state.creation !== creation) return;
  const match = result.groups.find(g=>g.isOwner && g.groupId === result.createdGroupId);
  if (!match) throw Error('暂未查到创建记录。可使用原名单和群名再次提交，将沿用原编号。');
  rememberGroup(null);
  state.membership++;
  state.groups = result.groups;
  state.failed.delete('groups');
  keepAllowedGroups();
  refresh('conversations');
  openRoom(match.groupId,true);
  toast('已核实群聊创建成功');
}
function saveReceiptKeys() {
  if (!state.me) return;
  pendingNotice();
  try {
    const name = 'qingyu.pending.'+state.me.qqId;
    const keys = allPending();
    if (keys.size) sessionStorage.setItem(name,JSON.stringify([...keys]));
    else sessionStorage.removeItem(name);
  } catch { /* Keep the in-memory queue. */ }
}
async function checkReceipts() {
  const account = state;
  if (account.checking || !account.ready) return;
  account.checking = true;
  let confirmed = 0;
  try {
    for (const key of allPending()) {
      if (account !== state || !account.ready) return;
      const r = [...account.rooms.values()].find(r=>r.outgoing.has(key) && !r.aborted);
      if (r) { await verifyOrRetry(r,r.outgoing.get(key),false); continue; }
      if (!account.unverified.has(key)) continue;
      let reply;
      try { reply = await api('MSG_STATUS_REQ',{clientMsgId:key}); }
      catch (e) {
        if (e.code!=='FORBIDDEN') throw e;
        // A group no longer shared cannot block verification of unrelated messages.
        if (account === state && account.unverified.has(key)) account.restrictedReceipts.add(key);
        continue;
      }
      if (account !== state) return;
      account.restrictedReceipts.delete(key);
      if (confirmedReceipt(reply,key,account.me.qqId)) {
        account.unverified.delete(key);
        confirmed++;
        refresh('conversations');
      }
    }
    if (account === state && confirmed) toast('已核实 '+confirmed+' 条消息已保存');
  } catch {
    if (state === account && account.ready) toast('发送记录暂时无法核实，请稍后重试');
  } finally {
    account.checking = false;
    if (account === state) saveReceiptKeys();
  }
}
async function verifyOrRetry(r,msg,retryNow) {
  if (!msg || msg.checking || msg.state === 'sending' || !state.ready) return;
  msg.checking = true;
  try {
    const result = await api('MSG_STATUS_REQ',{clientMsgId:msg.clientMsgId});
    if (r.aborted || !r.outgoing.has(msg.clientMsgId)) return;
    if (result.found) {
      if (!confirmedReceipt(result,msg.clientMsgId,r.me) || !sameRoom(result.message,r,r.me) ||
          result.message.content !== msg.content) {
        r.fail(msg.clientMsgId,'conflict','编号对应内容不同，请先核对记录');
        throw Error('编号对应内容不同，停止重试');
      }
      r.merge(result.message);
      updated(r);
    } else if (retryNow) await deliver(r,msg);
    else r.fail(msg.clientMsgId,'failed','未查到记录，点击重试');
  } catch (e) {
    if (r.group && e.code === 'FORBIDDEN') roomError(r,e);
    else if (state.room === r) toast(e.message);
  } finally {
    msg.checking = false;
    if (state.room === r) renderThread(nearBottom());
    if (!r.aborted) saveReceiptKeys();
  }
}
async function deliver(r,msg) {
  msg.attempts++;
  msg.lastAttempt = Date.now();
  msg.state = 'sending';
  saveReceiptKeys();
  if (state.room === r) renderThread(true);
  try {
    const ack = await api(msg.msgType,msg.content,msg.clientMsgId,r.id);
    if (r.aborted) return;
    if (r.acknowledge(ack)) {
      updated(r);
      if (r.newer && state.room === r) toast('已保存，回到最新可查看这条消息');
    }
    else r.fail(msg.clientMsgId,'unknown','请核对原消息');
  } catch (e) {
    r.fail(msg.clientMsgId,e.code==='CONFLICT'?'conflict':block(e)?'unknown':'failed',e.message);
    if (e.code === 'FORBIDDEN') roomError(r,e);
    else if (!r.aborted && r.me===state.me?.qqId && e.code==='FRIEND_REQUIRED') {
      state.friends = state.friends.filter(v=>v.qqId!==r.id);
      refresh('friends');
      updateComposer();
      toast(e.message);
    } else if (state.room === r && state.ready) toast(e.message);
  } finally {
    if (!r.aborted) { saveReceiptKeys(); renderList(); }
    if (state.room === r) renderThread(nearBottom());
  }
}
function send() {
  const r = state.room;
  if (composing || !state.ready || !r || r.aborted || !r.draft.trim() || $('send').disabled) return;
  if (r.outgoing.size >= 50 || allPending().size >= 100) return toast('请先核实待确认的消息');
  try {
    const msg = r.submit(r.quote+r.draft);
    r.quote = r.draft = $('editor').value = '';
    $('editor').focus();
    updateComposer();
    panels.closeFloat();
    deliver(r,msg);
  } catch (e) { toast(e.message); }
}
function updateComposer() {
  const r = state.room;
  const n = (r?.draft.length||0)+(r?.quote.length||0);
  $('counter').textContent = n >= 3500 ? n+' / 4000' : '';
  $('counter').classList.toggle('tooLong',n>4000);
  const restricted = r && !r.group && state.friendsOnly &&
    (!state.friendsLoaded || !state.friends.some(v=>v.qqId===r.id));
  $('composer').hidden = !!restricted;
  $('friendGate').hidden = !restricted;
  if (restricted) {
    const waiting = state.sent.some(v=>v.toId===r.id && v.status===0);
    $('gateText').textContent = !state.friendsLoaded ? '正在核对好友关系' :
      waiting ? '好友申请已发出，等待对方通过' : '成为好友后就能继续聊天';
    $('gateAction').textContent = state.friendsLoaded ? '添加好友' : '重新同步';
    $('gateAction').disabled = !state.ready || waiting;
  }
  $('editor').disabled = !state.ready || !!restricted;
  $('send').disabled = !state.ready || composing || !!restricted || !r?.draft.trim() || n>4000;
  $('shortcut').textContent = state.enter ? 'Enter 发送，Shift + Enter 换行' : 'Ctrl + Enter 发送';
  $('quoteBar').hidden = !r?.quote;
  if (r?.quote) $('quoteBar').replaceChildren(el('span','cut',r.quote),iconButton('取消引用',()=>{
    r.quote = ''; updateComposer();
  },'close'));
}
$('gateAction').onclick = () => {
  const r = state.room;
  if (!state.friendsLoaded) return refresh('friends');
  if (r && !r.group) panels.apply({qqId:r.id,nickname:label(r.id,false).peerName});
};
// Composition events must use the event listener API. Some engines accept an
// oncompositionstart property assignment without ever calling the function.
$('editor').addEventListener('compositionstart',() => { composing = true; updateComposer(); });
$('editor').addEventListener('compositionend',() => { composing = false; $('editor').oninput(); });
$('editor').oninput = () => {
  if (state.room) state.room.draft = $('editor').value;
  updateComposer();
};
$('editor').onkeydown = e => {
  if (composing || e.isComposing || e.keyCode===229) return;
  if (e.key === 'Enter' && !e.repeat && !e.shiftKey && (state.enter ? !e.ctrlKey && !e.metaKey : e.ctrlKey || e.metaKey)) {
    e.preventDefault();
    send();
  }
};
$('send').onclick = send;
const divider = $('divider'), composer = $('composer');
let drag = null;
function sizeComposer(requested, pin) {
  const min = 132, max = Math.max(min,Math.floor($('room').clientHeight*.53));
  const px = Math.round(Math.min(max, Math.max(min,requested)));
  composer.style.flexBasis = px+'px';
  divider.setAttribute('aria-valuemin',min);
  divider.setAttribute('aria-valuemax',max);
  divider.setAttribute('aria-valuenow',px);
  if (pin) bottom();
  updateUnseen();
}
function restoreComposerSize() {
  composer.style.flexBasis = '';
  if (matchMedia('(max-width:760px)').matches || !state.room || $('room').hidden) return;
  const preferred = Number(saved.get('composer'));
  if (!composer.classList.contains('expanded') && preferred > 0) sizeComposer(preferred,false);
  else divider.setAttribute('aria-valuenow',composer.offsetHeight);
}
divider.onpointerdown = e => {
  if (e.button !== 0) return;
  drag = {id:e.pointerId,start:e.clientY,height:composer.offsetHeight,pin:nearBottom()};
  divider.setPointerCapture(e.pointerId);
  e.preventDefault();
};
divider.onpointermove = e => {
  if (drag?.id !== e.pointerId) return;
  composer.classList.remove('expanded');
  sizeComposer(drag.height+drag.start-e.clientY,drag.pin);
};
divider.onlostpointercapture = () => {
  if (drag) saved.set('composer',String(composer.offsetHeight));
  drag = null;
};
divider.ondblclick = () => {
  const pin = nearBottom();
  saved.set('composer',null);
  composer.classList.remove('expanded');
  restoreComposerSize();
  if (pin) bottom();
};
divider.onkeydown = e => {
  if (!['ArrowUp','ArrowDown'].includes(e.key)) return;
  e.preventDefault();
  sizeComposer(composer.offsetHeight+(e.key==='ArrowUp'?16:-16),nearBottom());
  saved.set('composer',String(composer.offsetHeight));
};
window.addEventListener('resize',restoreComposerSize);
$('expand').onclick = () => {
  const near = nearBottom();
  $('composer').classList.toggle('expanded');
  restoreComposerSize();
  if (near) bottom();
  $('editor').focus();
};
$('quote').onclick = () => {
  const m = state.room?.entries.at(-1);
  if (m) panels.quote(m);
  else toast('会话中还没有可引用的消息');
};
document.addEventListener('keydown',e=>{
  if (!state.me || $('modal').open || e.isComposing) return;
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase()==='f' && state.room && $('room').offsetWidth) {
    e.preventDefault();
    $('find').click();
    return;
  }
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase()==='k' && state.ready && !$('modal').open) {
    e.preventDefault();
    $('app').classList.remove('inRoom');
    $('filter').focus();
    $('filter').select();
  }
});
$('account').value = saved.get('last') || '';
$('remember').checked = !!saved.get('resume');
if (saved.get('resume')) reconnect();

// Keep the editor above keyboards which resize only the visual viewport.
// Do not override the user's pinch-zoom scale or scroll a reader away from older messages.
function fitViewport() {
  const vp = window.visualViewport;
  const active = vp && vp.scale === 1 && matchMedia('(max-width:760px), (pointer:coarse)').matches;
  const root = document.documentElement;
  const follow = state.room && !$('room').hidden && nearBottom();
  root.style.setProperty('--viewport',active ? Math.round(vp.height)+'px' : '100dvh');
  root.style.setProperty('--viewport-top',active ? Math.round(vp.offsetTop)+'px' : '0px');
  root.classList.toggle('compactHeight',!!active && vp.height<460);
  if (follow) bottom();
  updateUnseen();
}
window.visualViewport?.addEventListener('resize',fitViewport);
window.visualViewport?.addEventListener('scroll',fitViewport);
window.addEventListener('pageshow',event=>{
  fitViewport();
  if (!event.persisted || !state.me) return;
  if (!wire.online) {
    if (state.ready) disconnected(1006);
    else reconnect();
  } else refresh('groups','friends','requests','conversations');
});
fitViewport();
